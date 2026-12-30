package ani.rss.service;

import ani.rss.commons.FileUtils;
import ani.rss.commons.GsonStatic;
import ani.rss.entity.*;
import ani.rss.state.*;
import ani.rss.state.EpisodeSnapshot.Attempt;
import ani.rss.util.other.*;
import cn.hutool.core.util.ObjectUtil;

import java.io.File;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;

import static ani.rss.state.SubscriptionRules.stable;
import static ani.rss.util.other.ConfigUtil.CONFIG;

/** One season, one local snapshot. Planning never fetches feeds, contacts qB or submits work. */
public final class EpisodePlan {
    public enum Status { DOWNLOAD, WAIT, SKIP, REVIEW, ACTIVE, LOCAL, UPLOAD, COPYING, UPLOADED, HISTORY, DEFERRED, OUTSIDE }
    public record Row(double number, String type, Status status, String reason, boolean downloaded,
                      boolean uploaded, boolean retry, boolean selectable, boolean confirmable, String source) {}
    public record Range(int start, int aired, Set<Integer> deferred) {}
    public record View(Range range, int high, int total, List<Row> rows, List<String> warnings,
                       boolean review, boolean ended, int excluded, boolean paused, boolean stopped, String revision) {}
    private static final Pattern TOKEN = Pattern.compile("(?i)S(\\d+)E(\\d+(?:\\.\\d+)?)(?![.][0-9])");
    private static final Pattern EARLY = Pattern.compile("(?i)先行|预告|預告|延播|延期|未播|trailer|preview|pre.air");
    private static final Pattern SEASON = Pattern.compile("(?i)(?:\\bS|season\\s*|第)(\\d+)(?:E\\d+|季|\\b)");
    private static final int LIMIT = 10000;
    final Ani ani;
    final EpisodeTracking tracking;
    final Map<Double, List<Item>> choices = new TreeMap<>();
    final Map<Double, Attempt> attempts = new HashMap<>();
    final Set<Double> legacy = new HashSet<>(), disk = new HashSet<>(), conflicts = new HashSet<>();
    final Map<Double, List<Item>> grouped = new TreeMap<>();
    final Set<Double> banned = new HashSet<>(), delayed = new HashSet<>(), tags = new HashSet<>();
    private final Set<Double> inFlight = new HashSet<>();
    final Set<Integer> gaps = new TreeSet<>();
    final List<String> warnings = new ArrayList<>();
    final List<Row> rows = new ArrayList<>();
    final int total;
    final String type;
    final long now;
    final View view;

    static String mapping(Ani a) {
        var offsets = new TreeMap<String,Integer>();
        offsets.put(a.getSourceId(), a.getOffset());
        a.getStandbyRssList().forEach(s -> offsets.put(s.getSourceId(), s.getOffset()));
        return stable(a.getId(), a.getSeason().toString(), a.getOva().toString(), a.getOffsetScope(),
                offsets.toString(), String.valueOf(a.getCustomEpisode()), a.getCustomEpisodeStr(),
                String.valueOf(a.getCustomEpisodeGroupIndex()));
    }

    // Invalidate cached eligibility on any change to the inputs used by ItemsUtil and RenameUtil.
    static String filters(Ani a) {
        return stable(mapping(a), GsonStatic.toJson(Arrays.asList(a.getUrl(), a.getTitle(), a.getSubgroup(),
                a.getStandbyRssList(), a.getMatch(), a.getExclude(), a.getGlobalExclude(), CONFIG.getExclude(),
                a.getRssDownloadRuleName(), CONFIG.getRssDownloadRuleTemplates(), CONFIG.getSkip5(),
                RenameUtil.getRenameTemplate(a), CONFIG.getMaxFileNameLength(), a.getJpTitle(), a.getBgmUrl())));
    }

    static EpisodeTracking state(Ani a) {
        var t = a.getTracking();
        if (t == null || a.getSeason() != t.getSeason() || a.getOva() != t.isOva())
            return new EpisodeTracking().setSeason(a.getSeason()).setOva(a.getOva());
        return ObjectUtil.clone(t);
    }

    static void remember(Ani a, EpisodeTracking t, List<Item> fresh) {
        String key = filters(a);
        Map<String, Item> items = new LinkedHashMap<>();
        List<Item> all = new ArrayList<>(fresh);
        if (key.equals(t.getFilters())) all.addAll(t.getCandidates());
        for (Item i : all) {
            String identity = Objects.requireNonNullElse(i.getInfoHash(), i.getTorrent());
            items.putIfAbsent(stable(i.getSourceId(), identity, i.getEpisodeType(), i.getSourceEpisode().toString()), i);
        }
        t.setFilters(key).setCandidates(items.values().stream().limit(1000).toList());
    }

    record Local(EpisodeSnapshot journal, Set<String> cache, String path, File[] media) {}

    public static EpisodePlan read(Ani a, DownloadService downloads, Range range, long now) {
        return new EpisodePlan(a, snapshot(a, downloads), range, now);
    }

    static Local snapshot(Ani a, DownloadService downloads) {
        try {
            var local = EpisodeSnapshot.read(DownloadJournal.store(), a.getId(), a.getSeason(), a.getOva() ? "OVA" : "TV");
            String path = downloads.getDownloadPath(a, CONFIG, true);
            File folder = TorrentUtil.torrentDirectory(ConfigUtil.getConfigDir(), a);
            Set<String> cache = new HashSet<>(local.cache());
            for (File f : FileUtils.listFiles(folder)) if (f.isFile()) cache.add(f.getName());
            return new Local(local, cache, path, FileUtils.listFiles(path));
        } catch (SQLException e) {
            throw new IllegalStateException("本地任务库无法读取，暂停补集", e);
        }
    }

    EpisodePlan(Ani a, Local snapshot, Range proposed, long now) {
        EpisodeSnapshot local = snapshot.journal;
        Set<String> cache = snapshot.cache;
        ani = a;
        tracking = state(a);
        type = a.getOva() ? "OVA" : "TV";
        this.now = now;
        total = Math.max(0, Objects.requireNonNullElse(a.getTotalEpisodeNumber(), 0));
        if (proposed != null) {
            if (proposed.start < 1 || proposed.start > LIMIT || proposed.aired < 0 || proposed.aired > LIMIT
                    || proposed.deferred == null || proposed.deferred.stream().anyMatch(n -> n == null || n < 1 || n > LIMIT))
                throw new IllegalArgumentException("请核对起点、已播集数和延播集号");
            tracking.setStart(proposed.start).setAired(proposed.aired).setDeferred(Set.copyOf(proposed.deferred));
        }
        for (Attempt d : local.attempts()) {
            Attempt old = attempts.get(d.number());
            if (old == null || !old.uploaded() && (d.uploaded() || !old.downloaded() && !d.state().equals("CANCELLED")))
                attempts.put(d.number(), d);
        }
        var signals = new TreeSet<Integer>();
        var seen = new HashMap<String,Double>();
        for (var d : local.attempts()) if (!d.state().equals("CANCELLED")) seen.put(d.hash(), d.number());
        Map<String, StandbyRss> sources = RssSchedule.activeSources(a, CONFIG);
        if (filters(a).equals(tracking.getFilters())) {
            var ordered = ItemsUtil.preferMandarinItems(tracking.getCandidates());
            for (String source : sources.keySet()) {
                for (Item i : ordered) {
                    if (!source.equals(i.getSourceId())) continue;
                    double n = SubscriptionRules.logical(i);
                    if (i.getEpisodeType() != null) {
                        Row special = new Row(i.getSourceEpisode(), i.getEpisodeType(), Status.REVIEW,
                                "特殊集或合集，需核对文件归属", false, false, false, false, false, "");
                        if (!rows.contains(special)) rows.add(special);
                        continue;
                    }
                    if (early(i)) {
                        delayed.add(n);
                        continue;
                    }
                    String hash = i.getInfoHash();
                    if (hash != null) {
                        Double prior = seen.putIfAbsent(hash, n);
                        if (prior != null && prior != n) {
                            conflicts.add(n);
                            conflicts.add(prior);
                        }
                        if (cache.contains(hash + ".torrent") || cache.contains(hash + ".txt")) legacy.add(n);
                        if (local.tags().contains(hash)) tags.add(n);
                    }
                    grouped.computeIfAbsent(n, ignored -> new ArrayList<>()).add(i);
                }
            }
        }
        delayed.removeAll(grouped.keySet());
        for (String name : cache) if (name.endsWith(".episode")) associate(name, true, legacy);
        for (var task : TorrentUtil.observed()) {
            var target = task.complete() ? tags : inFlight;
            if (snapshot.path.equals(task.directory()) && task.name() != null) associate(task.name(), false, target);
            grouped.forEach((n, options) -> {
                if (options.stream().anyMatch(i -> task.hash() != null && task.hash().equalsIgnoreCase(i.getInfoHash())
                        || snapshot.path.equals(task.directory()) && i.getReName().equals(task.name()))) target.add(n);
            });
        }
        for (File f : snapshot.media) {
            if (!f.isFile() || !FileUtils.isVideoFormat(f.getName())) continue;
            if (ani.getOva()) disk.add(1d);
            else {
                associate(f.getName(), false, disk);
                String stem = f.getName().replaceFirst("[.][^.]+$", "");
                grouped.forEach((n, options) -> {
                    if (options.stream().anyMatch(i -> stem.equalsIgnoreCase(i.getReName()))) disk.add(n);
                });
            }
        }

        var numbers = new TreeSet<Double>();
        numbers.addAll(grouped.keySet());
        numbers.addAll(legacy);
        numbers.addAll(attempts.keySet());
        numbers.addAll(tracking.getHistory());
        numbers.addAll(disk);
        numbers.addAll(inFlight);
        numbers.addAll(tags);
        numbers.addAll(delayed);
        int start = tracking.getStart();
        int cap = total > 0 ? Math.min(total, LIMIT) : LIMIT;
        int high = Math.min(cap, Math.max(tracking.getAired(), tracking.getObserved()));
        for (double n : numbers) {
            if (n < start || n > cap || n != Math.floor(n) || conflicts.contains(n) || delayed.contains(n)) continue;
            signals.add((int)n);
            if (attempts.containsKey(n) || tracking.getHistory().contains(n)) high = Math.max(high, (int)n);
        }
        // An isolated jump cannot establish a release window. Adjacent releases corroborate a rolled feed.
        for (int n : signals) {
            if (n <= Math.max(start, high + 1) || signals.contains(n - 1) || signals.contains(n + 1)
                    || n <= start + 2 && signals.contains(start)) high = Math.max(high, n);
        }
        if (tracking.isFirstFeed() && high <= 1 && legacy.isEmpty() && disk.isEmpty() && attempts.isEmpty()
                && numbers.stream().allMatch(n -> n == 1)) tracking.setMapping(mapping(a));
        for (int n = start; n <= Math.max(high, Math.min(total, LIMIT)); n++) numbers.add((double)n);
        boolean decrease = total > 0 && tracking.getPreviousTotal() > total;
        if (decrease) warnings.add("总集数下调，请核实后确认范围");
        if (tracking.getMapping() == null) warnings.add("首次启用，请先核对起点和历史记录");
        else if (!mapping(a).equals(tracking.getMapping())) warnings.add("季内映射已变化，请核对主备源偏移和标记");
        if (total > LIMIT || total > 0 && start > total) warnings.add("总数与起点或支持范围冲突");
        for (double n : numbers) {
            if (n < start && n > 0) continue;
            Row row = classify(n, high, cap);
            rows.add(row);
            if (n == Math.floor(n) && (row.status == Status.WAIT || row.status == Status.DOWNLOAD)) gaps.add((int)n);
        }
        if (gaps.size() > 5 && !tracking.getApproved().containsAll(gaps)) warnings.add("缺口超过 5 集，请确认本轮范围");
        boolean review = !warnings.isEmpty();
        int excluded = 0, finished = 0;
        for (Row row : rows) {
            if (!type.equals(row.type) || row.number != Math.floor(row.number) || row.number < start || row.number > total) continue;
            if (banned.contains(row.number)) excluded++;
            else if (Set.of(Status.LOCAL, Status.HISTORY, Status.UPLOADED).contains(row.status)) finished++;
        }
        boolean ended = !review && total >= start && total <= LIMIT && excluded + finished == total - start + 1;
        var range = new Range(start, tracking.getAired(), tracking.getDeferred());
        var original = a.getTracking();
        String savedRange = original == null ? "" : GsonStatic.toJson(Arrays.asList(original.getStart(),
                original.getAired(), original.getDeferred(), original.getMapping(), original.getHistory()));
        String revision = stable(savedRange, a.getFormBatch(), filters(a), a.getRuleRevision().toString(), a.getEnable().toString(),
                String.valueOf(a.getUpload()), String.valueOf(total), String.valueOf(high), GsonStatic.toJson(range),
                GsonStatic.toJson(rows), warnings.toString(), GsonStatic.toJson(local.attempts()),
                GsonStatic.toJson(choices.values().stream().flatMap(Collection::stream)
                        .map(i -> Objects.requireNonNullElse(i.getInfoHash(), i.getTorrent())).toList()));
        view = new View(range, high, total, rows, warnings, review, ended, excluded, !a.getEnable(),
                ended && Boolean.TRUE.equals(CONFIG.getAutoDisabled()), revision);
    }

    private boolean early(Item item) {
        var season = SEASON.matcher(item.getTitle());
        return EARLY.matcher(item.getTitle()).find() || season.find() && Integer.parseInt(season.group(1)) != ani.getSeason()
                || item.getPubDate() != null && item.getPubDate().getTime() > now;
    }

    private void associate(String name, boolean marker, Set<Double> target) {
        var token = TOKEN.matcher(name);
        if (!token.find() || Integer.parseInt(token.group(1)) != ani.getSeason()) return;
        double no = Double.parseDouble(token.group(2));
        if (token.find()) return;
        var possible = new TreeSet<Double>();
        for (var d : attempts.values()) if ((marker ? d.marker() : d.filename()) == no) possible.add(d.number());
        if (possible.isEmpty()) {
            boolean raw = (marker ? Ani.OFFSET_SCOPE_RENAME : Ani.OFFSET_SCOPE_EPISODE).equals(ani.getOffsetScope());
            if (raw) {
                for (var group : grouped.entrySet())
                    if (group.getValue().stream().anyMatch(i -> i.getSourceEpisode() == no)) possible.add(group.getKey());
                if (possible.isEmpty()) {
                    possible.add(no + ani.getOffset());
                    for (var backup : ani.getStandbyRssList()) possible.add(no + backup.getOffset());
                }
            } else possible.add(no);
        }
        if (possible.size() != 1) conflicts.addAll(possible);
        target.addAll(possible);
    }

    private Row classify(double n, int high, int cap) {
        var candidates = grouped.getOrDefault(n, List.of());
        var d = attempts.get(n);
        if (n <= 0 || n > LIMIT || Math.floor(n) > cap) return row(n, Status.OUTSIDE, "越界，待核对");
        boolean whole = ani.getEpisodeBans().contains(n) || ani.getNotDownload().stream().anyMatch(old ->
                ani.getLegacyOffsets().stream().anyMatch(offset -> old + offset == n))
                || candidates.stream().anyMatch(i -> SubscriptionRules.episodeBanned(ani, i));
        if (whole) {
            if (!ani.getNotDownload().isEmpty() && ani.getLegacyOffsets().size() > 1 && !ani.getEpisodeBans().contains(n))
                return row(n, Status.REVIEW, "旧禁令有多个可能映射");
            banned.add(n);
            return row(n, Status.SKIP, "整集禁下");
        }
        if (conflicts.contains(n)) return row(n, Status.REVIEW, "同一种子或文件对应多个集号");
        if (tracking.getDeferred().contains((int)n) && n == Math.floor(n))
            return row(n, Status.DEFERRED, "已标记延播");
        if (d != null && d.uploaded()) return row(n, Status.UPLOADED, "全部文件已有回执");
        if (tracking.getHistory().contains(n)) return row(n, Status.HISTORY, "人工确认收录");
        if (d != null && d.downloaded()) {
            if (!ani.getUpload()) return row(n, Status.LOCAL, "已下载，保留本地");
            if (d.files().isEmpty()) return row(n, Status.REVIEW, "完整文件清单待核对");
            if (d.files().stream().anyMatch(f -> "COPY_FAILED".equals(f.error())))
                return row(n, Status.UPLOAD, "复制失败，请核对目标后重试");
            if (d.files().stream().anyMatch(f -> "UNKNOWN".equals(f.status()) || "CANCELLED".equals(f.status())))
                return row(n, Status.REVIEW, "复制暂停或结果待核对");
            if (d.files().stream().anyMatch(f -> f.external() != null && !"SUCCEEDED".equals(f.status())))
                return row(n, Status.COPYING, "继续原复制任务");
            return row(n, Status.UPLOAD, "仅补传");
        }
        if (d != null && !Set.of("CANCELLED","READY").contains(d.state()))
            return row(n, d.state().equals("UNKNOWN") ? Status.REVIEW : Status.ACTIVE, "qB 已登记，继续原任务");
        if (inFlight.contains(n)) return row(n, Status.ACTIVE, "已有 qB 任务");
        if (tags.contains(n)) return row(n, Status.REVIEW, "旧 qB 完成记录，待核对");
        if (disk.contains(n)) return row(n, Status.REVIEW, "存在本地视频，完整性待核对");
        if (delayed.contains(n)) return row(n, Status.DEFERRED, "先行、跨季或未播");
        if (n > high && n == Math.floor(n) && legacy.contains(n) && d == null)
            return row(n, Status.REVIEW, "历史已记录，待确认");
        if (n > high && n == Math.floor(n)) return row(n, Status.DEFERRED, candidates.isEmpty()
                ? "未确认已播" : "孤立集号，请确认已播范围");
        if (!candidates.isEmpty()) {
            var allowed = candidates.stream().filter(i -> {
                var reason = DownloadJournal.reason(ani, i);
                return reason == DownloadJournal.Reason.ALLOW
                        || reason == DownloadJournal.Reason.IDENTITY_UNKNOWN && i.getInfoHash() == null;
            }).toList();
            if (allowed.isEmpty()) return candidates.stream().allMatch(i -> TorrentIdentity.banned(ani.getTorrentBans(), i))
                    ? row(n, Status.SKIP, "全部已知种子禁下") : row(n, Status.REVIEW, "种子身份不明");
            choices.put(n, allowed);
        }
        if (legacy.contains(n) && d == null) return row(n, Status.REVIEW, "历史已记录，待确认");
        return choices.containsKey(n) ? row(n, Status.DOWNLOAD, "会下载") : row(n, Status.WAIT, "等待资源");
    }

    private Row row(double n, Status status, String reason) {
        Attempt d = attempts.get(n);
        boolean retry = d != null && !conflicts.contains(n) && ani.getUpload() && (status == Status.UPLOAD || status == Status.REVIEW)
                && d.files().stream().anyMatch(f -> f.copy() == null || "UNKNOWN".equals(f.status())
                && (f.external() != null || f.error() != null && Arrays.stream(DeliveryJournal.Issue.values())
                .anyMatch(issue -> issue.name().equals(f.error()))));
        boolean selectable = status == Status.REVIEW && legacy.contains(n) && d == null && !tags.contains(n)
                && !disk.contains(n) && !conflicts.contains(n) && choices.containsKey(n) || status == Status.DOWNLOAD;
        String source = "";
        if (grouped.containsKey(n)) {
            Item i = choices.getOrDefault(n, grouped.get(n)).get(0);
            source = (i.getMaster() ? "主源" : "备源") + " " + i.getSourceEpisode() + " → 文件 " + i.getEpisode()
                    + " / 标记 " + i.getMarkerEpisode();
        }
        boolean confirmable = status == Status.WAIT || status == Status.DOWNLOAD ||
                status == Status.REVIEW && d == null && !conflicts.contains(n)
                        && (legacy.contains(n) || disk.contains(n) || tags.contains(n));
        return new Row(n, type, status, reason, d != null && d.downloaded(), d != null && d.uploaded(),
                retry, selectable, confirmable, source);
    }

    public View view() { return view; }

    public String label() {
        if (view.ended) return view.excluded == 0 ? "已齐" : "跳过 " + view.excluded + " 集";
        if (view.review) return "确认范围";
        if (!gaps.isEmpty()) return "缺 " + gaps.size() + " 集";
        return "进度 " + view.high + "/" + (total == 0 ? "*" : total);
    }

    private long count(Status... states) {
        var match = Set.of(states);
        return rows.stream().filter(r -> match.contains(r.status)).count();
    }

    public String summary() {
        return (view.stopped ? "自动停订 · " : "") + "下载完成 " + rows.stream().filter(Row::downloaded).count()
                + " · 上传成功 " + rows.stream().filter(Row::uploaded).count()
                + " · 待传 " + count(Status.UPLOAD, Status.COPYING) + " · 缺集 " + gaps.size()
                + " · 已跳过 " + count(Status.SKIP) + " · 待确认 " + count(Status.REVIEW, Status.OUTSIDE);
    }

    EpisodeTracking confirmed(Set<Double> history) {
        Set<Double> saved = new TreeSet<>(tracking.getHistory());
        for (double n : history) {
            if (rows.stream().noneMatch(r -> type.equals(r.type) && r.number == n
                    && r.confirmable))
                throw new IllegalArgumentException("只能确认范围内未处理的历史集");
            saved.add(n);
        }
        return tracking.setFirstFeed(false).setMapping(mapping(ani)).setHistory(saved).setPreviousTotal(total)
                .setApproved(Set.copyOf(gaps)).setObserved(view.high);
    }
}
