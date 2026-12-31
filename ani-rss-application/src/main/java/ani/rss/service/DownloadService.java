package ani.rss.service;

import ani.rss.state.DeletionGate;

import ani.rss.state.Activity;
import ani.rss.state.DownloadRules;
import ani.rss.state.SubscriptionRules;
import ani.rss.state.DownloadJournal;
import ani.rss.state.DeliveryJournal;
import ani.rss.commons.FileUtils;
import ani.rss.commons.PinyinUtils;
import ani.rss.entity.*;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.enums.StringEnum;
import ani.rss.enums.TorrentsTags;
import ani.rss.util.other.*;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.lang.Opt;
import cn.hutool.core.lang.func.Func1;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import wushuo.tmdb.api.entity.Tmdb;

import java.io.File;
import java.sql.SQLException;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * 下载的主要逻辑
 */
@Slf4j
@Service
public class DownloadService {
    private final Clock clock;
    private final LongSupplier jitter;

    public DownloadService() {
        this(Clock.systemUTC(), () -> ThreadLocalRandom.current().nextLong(5_001));
    }

    public DownloadService(Clock clock, LongSupplier jitter) {
        this.clock = clock;
        this.jitter = jitter;
    }

    public record SourceResult(String sourceId, String alias, Set<RssSchedule.Trigger> triggers,
                               String status, List<Item> items, RssCheck check) {}

    public record DownloadAniResult(List<SourceResult> sources, int addedCount, int notAddedCount,
                                    String deliveryError) {
        public List<Item> candidates() {
            return sources.stream().flatMap(s -> s.items().stream()).toList();
        }

        public String status() {
            if (sources.isEmpty()) return "SKIPPED";
            long failures = sources.stream().filter(s -> s.check().error() != null).count();
            if (failures == 0) return "SUCCESS";
            return failures == sources.size() ? "FAILED" : "PARTIAL";
        }
    }

    private static boolean active(Ani ani) {
        return Boolean.TRUE.equals(ani.getEnable()) && AniUtil.ANI_LIST.stream().anyMatch(a -> a == ani);
    }

    /** The live subscription owns its check lock. Never hold the settings lock for feed I/O. */
    public DownloadAniResult downloadAni(RssSchedule.Request request, BooleanSupplier login) {
        try (var reservation = DeletionGate.enter(request.ani().getId())) {
            if (reservation == null) return new DownloadAniResult(List.of(), 0, 0, null);
            Ani ani = request.ani();
            synchronized (ani) {
                List<RssSchedule.Source> due;
                Ani snapshot;
                synchronized (AniUtil.class) {
                    if (!active(ani)) return new DownloadAniResult(List.of(), 0, 0, null);
                    due = RssSchedule.due(request, ConfigUtil.CONFIG, clock.millis());
                    if (due.isEmpty()) return new DownloadAniResult(List.of(), 0, 0, null);
                    snapshot = ObjectUtil.clone(ani);
                }

                boolean stopEnabled = Boolean.TRUE.equals(ConfigUtil.CONFIG.getAutoDisabled())
                        && Objects.requireNonNullElse(snapshot.getTotalEpisodeNumber(), 0) > 0;
                EpisodePlan.Local local = stopEnabled ? EpisodePlan.snapshot(snapshot, this) : null;
                if (stopEnabled && new EpisodePlan(snapshot, local, null, clock.millis()).view().stopped()) {
                    ani.setCompletionCheck(clock.millis() + RssSchedule.interval(ConfigUtil.CONFIG));
                    return new DownloadAniResult(List.of(), 0, 0, null);
                }
                ani.setCompletionCheck(0);
                List<SourceResult> results = new ArrayList<>();
                for (var source : due) {
                    synchronized (AniUtil.class) {
                        if (!active(ani)) break;
                        if (source.backup() != null && !Boolean.TRUE.equals(ConfigUtil.CONFIG.getStandbyRss())) continue;
                    }
                    results.add(fetch(snapshot, source, clock.millis()));
                }

                Delivery delivery = new Delivery();
                try {
                    if (results.stream().anyMatch(s -> s.check().error() == null) && active(ani)) {
                        if (local == null) local = EpisodePlan.snapshot(snapshot, this);
                        planRound(ani, snapshot, local, results, delivery, login);
                    }
                } catch (RuntimeException failure) {
                    delivery.error = "DELIVERY";
                    log.warn("RSS 投递阶段异常 {}", failure.getClass().getSimpleName());
                } finally {
                    saveChecks(ani, results);
                }
                return report(ani, results, delivery);
            }
        }
    }

    private static DownloadAniResult report(Ani ani, List<SourceResult> results, Delivery delivery) {
        int notAdded = delivery.notAdded.values().stream().mapToInt(Integer::intValue).sum();
        String error = delivery.error;
        if (error == null && notAdded > 0) error = "QB_NOT_ADDED";
        var round = new DownloadAniResult(List.copyOf(results), delivery.added, notAdded, error);
        for (SourceResult source : results) {
            int added = delivery.additions.getOrDefault(source.sourceId(), 0);
            int missed = delivery.notAdded.getOrDefault(source.sourceId(), 0);
            String status = source.status();
            if (source.check().error() != null) status = source.check().error();
            else if (missed > 0) status = "QB_NOT_ADDED";
            else if (!source.items().isEmpty() && added == 0)
                status = delivery.error != null ? delivery.error : "无新集";
            log.info("{} RSS {} 来源={} 结果={} 候选={} 新增={} 下次重试={}",
                    safe(ani.getTitle()), source.triggers(), source.alias(), status, source.items().size(),
                    added, source.check().nextRetryAt());
        }
        log.info("{} RSS {} 新增={} 未添加={} 投递错误={}", safe(ani.getTitle()), round.status(),
                round.addedCount(), notAdded, Objects.requireNonNullElse(error, "无"));
        return round;
    }

    private static String safe(String value) {
        return value == null || value.contains("://") ? "-" : value.replaceAll("[\\r\\n]", "");
    }

    private SourceResult fetch(Ani ani, RssSchedule.Source source, long started) {
        StandbyRss backup = source.backup();
        String alias = backup == null ? "主源" : "备源 " + safe(backup.getLabel());
        ItemsUtil.Feed feed;
        try {
            feed = backup == null ? ItemsUtil.getItems(ani, false) : ItemsUtil.getStandbyItems(ani, backup, false);
        } catch (RuntimeException failure) {
            String error = failure instanceof ItemsUtil.FeedFailure ? failure.getMessage() : "PARSE";
            return new SourceResult(source.id(), alias, source.triggers(), "ERROR", List.of(),
                    RssSchedule.finish(source, started, clock.millis(), error, ConfigUtil.CONFIG, jitter));
        }
        return new SourceResult(source.id(), alias, source.triggers(), feed.status(), List.copyOf(feed.items()),
                RssSchedule.finish(source, started, clock.millis(), null, ConfigUtil.CONFIG, jitter));
    }

    private static void saveChecks(Ani ani, List<SourceResult> results) {
        synchronized (AniUtil.class) {
            if (!active(ani) || results.isEmpty()) return;
            Map<String, RssCheck> checks = new HashMap<>(ani.getRssChecks());
            for (SourceResult result : results) checks.put(result.sourceId(), result.check());
            ani.setRssChecks(Map.copyOf(checks));
            // Legacy fields are summaries only. They never advance a failed source.
            checks.values().stream().mapToLong(RssCheck::lastSuccess).max().ifPresent(ani::setLastRssCheckTime);
            RssSchedule.activeSources(ani, ConfigUtil.CONFIG).keySet().stream()
                    .mapToLong(id -> checks.containsKey(id) ? checks.get(id).completedSlot() : 0)
                    .min().ifPresent(ani::setLastRssScheduleTriggerTime);
            AniUtil.sync();
        }
    }

    private static final class Delivery {
        long count;
        int added;
        final Map<String, Integer> notAdded = new HashMap<>();
        String error;
        final Map<String, Integer> additions = new HashMap<>();
        final Set<String> hashes = new HashSet<>();
    }

    public record Operation(String id, String action, EpisodePlan.Range range, String revision,
                            Set<Double> history, Double number) {}

    public EpisodePlan.View progress(Operation op) throws SQLException {
        try (var reservation = DeletionGate.enter(op.id())) {
            if (reservation == null) throw new IllegalArgumentException("正在删除");
            Ani live = DownloadRules.current(op.id());
            synchronized (live) {
                Ani snapshot;
                synchronized (AniUtil.class) {
                    snapshot = ObjectUtil.clone(live);
                }
                boolean confirm = "CONFIRM".equals(op.action());
                boolean preview = "PREVIEW".equals(op.action());
                var plan = EpisodePlan.read(snapshot, this, confirm || preview ? op.range() : null, clock.millis());
                if (preview) return plan.view();
                if (!plan.view().revision().equals(op.revision())) throw new IllegalArgumentException("记录有变化，请重新预览");
                synchronized (AniUtil.class) {
                    if (DownloadRules.current(op.id()) != live || !sameSettings(snapshot, live))
                        throw new IllegalArgumentException("订阅有变化，请重新预览");
                    if (confirm) {
                        var old = live.getTracking();
                        live.setCompletionCheck(0).setTracking(plan.confirmed(Objects.requireNonNullElse(op.history(), Set.of())));
                        try {
                            AniUtil.sync();
                        } catch (RuntimeException failure) {
                            live.setTracking(old);
                            throw failure;
                        }
                    }
                }
                if (!confirm) {
                    if (!active(live) || plan.view().review()) throw new IllegalArgumentException("订阅暂停或范围未确认");
                    if ("UPLOAD".equals(op.action())) {
                        var row = regular(plan, op.number());
                        if (!row.retry() || upload(plan, row, true) == 0) throw new IllegalArgumentException("没有可安全重试的上传");
                    } else if ("DOWNLOAD".equals(op.action()) || "RUN".equals(op.action())) {
                        Double number = "DOWNLOAD".equals(op.action()) ? op.number() : null;
                        if ("DOWNLOAD".equals(op.action()) && !regular(plan, number).selectable())
                            throw new IllegalArgumentException("该集已跳过或没有可补资源");
                        Delivery delivery = new Delivery();
                        deliver(live, plan, delivery, TorrentUtil::login, number);
                        if (delivery.error != null || !delivery.notAdded.isEmpty())
                            throw new IllegalStateException("下载未确认，请检查下载器及任务记录");
                        if (number != null && delivery.added == 0)
                            throw new IllegalStateException("未新增下载，请检查已有任务、延迟或资源限制");
                        if (delivery.added > 0) synchronized (AniUtil.class) { AniUtil.sync(); }
                    } else throw new IllegalArgumentException("未知操作");
                }
                synchronized (AniUtil.class) {
                    snapshot = ObjectUtil.clone(DownloadRules.current(op.id()));
                }
                return EpisodePlan.read(snapshot, this, null, clock.millis()).view();
            }
        }
    }

    private static EpisodePlan.Row regular(EpisodePlan plan, Double number) {
        return plan.rows.stream().filter(r -> r.type().equals(plan.type) && Objects.equals(r.number(), number))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("未找到指定集"));
    }

    private int upload(EpisodePlan plan, EpisodePlan.Row row, boolean retry) throws SQLException {
        DeliveryJournal journal = new DeliveryJournal(DownloadJournal.store());
        var attempt = plan.attempts.get(row.number());
        int changed = 0;
        if (attempt.files().stream().allMatch(f -> f.copy() == null)) {
            changed = new DownloadCompletion(this, journal).backfill(plan.ani, attempt);
        } else if (retry) {
            for (var file : attempt.files()) {
                if (!"UNKNOWN".equals(file.status())) continue;
                if ("COPY_FAILED".equals(file.error())) changed += journal.retryFailed(file.copy(), file.external());
                else changed += journal.resume(file.external() == null ? "retryUpload" : "continueUpload",
                        attempt.hash(), file.copy(), clock.millis());
            }
        }
        return changed;
    }

    private static boolean sameSettings(Ani snapshot, Ani live) {
        return Objects.equals(snapshot.getFormBatch(), live.getFormBatch())
                && Objects.equals(snapshot.getRuleRevision(), live.getRuleRevision())
                && Objects.equals(snapshot.getTotalEpisodeNumber(), live.getTotalEpisodeNumber())
                && Objects.equals(snapshot.getEnable(), live.getEnable())
                && Objects.equals(snapshot.getUpload(), live.getUpload())
                && Objects.equals(snapshot.getDownloadNew(), live.getDownloadNew())
                && Objects.equals(snapshot.getCustomDownloadPath(), live.getCustomDownloadPath())
                && Objects.equals(snapshot.getDownloadPath(), live.getDownloadPath())
                && EpisodePlan.filters(live).equals(EpisodePlan.filters(snapshot));
    }

    private void planRound(Ani live, Ani snapshot, EpisodePlan.Local local, List<SourceResult> results,
                           Delivery delivery, BooleanSupplier login) {
        List<Item> fresh = results.stream().flatMap(s -> s.items().stream()).toList();
        var tracking = EpisodePlan.state(snapshot);
        EpisodePlan.remember(snapshot, tracking, fresh);
        snapshot.setTracking(tracking);
        EpisodePlan plan = new EpisodePlan(snapshot, local, null, clock.millis());
        synchronized (AniUtil.class) {
            if (!active(live) || !sameSettings(snapshot, live)) return;
            boolean subgroupChanged = false;
            if (RssDownloadRuleUtil.isUnknownSubgroup(live.getSubgroup())) {
                String subgroup = results.stream().filter(result -> result.sourceId().equals(live.getSourceId()))
                        .flatMap(result -> result.items().stream())
                        .map(Item::getSubgroup)
                        .filter(group -> StrUtil.isNotBlank(group) && !"未知字幕组".equals(group))
                        .findFirst().orElse(null);
                subgroupChanged = applyDiscoveredSubgroup(snapshot, live, subgroup);
            }
            if (!plan.view().review()) {
                if (plan.view().high() > 0) tracking.setFirstFeed(false).setMapping(EpisodePlan.mapping(snapshot));
                tracking.setObserved(plan.view().high()).setPreviousTotal(plan.total);
                tracking.setApproved(plan.gaps.stream().filter(tracking.getApproved()::contains)
                        .collect(java.util.stream.Collectors.toSet()));
            }
            live.setTracking(tracking);
            if (subgroupChanged) AniUtil.sync();
        }
        if (plan.view().review()) return;
        ItemsUtil.procrastinating(snapshot, fresh.stream().filter(i -> DownloadJournal.permits(snapshot, i, true)).toList());
        deliver(live, plan, delivery, login, null);
        ItemsUtil.omit(snapshot, plan.rows.stream().filter(r -> r.status() == EpisodePlan.Status.WAIT)
                .map(r -> (int) r.number()).toList());
    }

    static boolean applyDiscoveredSubgroup(Ani snapshot, Ani live, String subgroup) {
        if (RssDownloadRuleUtil.isUnknownSubgroup(subgroup)
                || !RssDownloadRuleUtil.isUnknownSubgroup(live.getSubgroup())) return false;
        // This inferred metadata change is also reflected in the round snapshot so
        // the delivery guard does not mistake it for a concurrent settings edit.
        snapshot.setSubgroup(subgroup);
        live.setSubgroup(subgroup);
        return true;
    }

    // One serial admission point for new releases, automatic repair and manual repair.
    private synchronized void deliver(Ani live, EpisodePlan plan, Delivery delivery, BooleanSupplier login, Double only) {
        Ani ani = plan.ani;
        List<EpisodePlan.Row> selected = new ArrayList<>();
        for (var row : plan.rows) {
            if (!row.type().equals(plan.type)) continue;
            if (only != null) {
                if (only == row.number() && row.selectable()) selected.add(row);
            } else if (row.status() == EpisodePlan.Status.DOWNLOAD || row.status() == EpisodePlan.Status.UPLOAD
                    && plan.attempts.get(row.number()).files().stream().allMatch(f -> f.copy() == null)) selected.add(row);
        }
        // Prefer this week's release before filling older gaps.
        selected.sort(Comparator.comparing(r -> r.number() != plan.view().high()));
        List<TorrentsInfo> torrents = null;
        String path = null;
        int budget = 2;
        for (var row : selected) {
            if (budget == 0 || !active(live) || !sameSettings(ani, live)) break;
            if (row.status() == EpisodePlan.Status.UPLOAD) {
                try {
                    if (upload(plan, row, false) > 0) budget--;
                } catch (SQLException | RuntimeException failure) {
                    log.warn("本地文件补传登记失败，保留原件");
                }
                continue;
            }
            if (delivery.error != null) continue;
            if (torrents == null) {
                if (!"qBittorrent".equals(ConfigUtil.CONFIG.getDownloadToolType()) || !login.getAsBoolean()) {
                    delivery.error = "QB_UNAVAILABLE";
                    continue;
                }
                torrents = TorrentUtil.getTorrentsInfos();
                DownloadJournal.reconcile(ani, torrents);
                delivery.count = torrents.stream().filter(it -> it.getState() == null || !EnumSet.of(
                        TorrentsInfo.State.queuedUP, TorrentsInfo.State.uploading, TorrentsInfo.State.stalledUP,
                        TorrentsInfo.State.pausedUP, TorrentsInfo.State.stoppedUP).contains(it.getState())).count();
                path = getDownloadPath(ani);
            }
            int limit = ConfigUtil.CONFIG.getDownloadCount();
            if (limit > 0 && delivery.count >= limit) continue;
            var options = plan.choices.get(row.number());
            if (occupied(ani, options, torrents, path)) continue;
            for (Item item : options) {
                if (!DownloadJournal.permits(ani, item, true)) continue;
                if (only == null && ani.getDownloadNew() && row.number() >= plan.view().high()
                        && !latest(plan, item)) continue;
                if (item.getPubDate() != null && item.getPubDate().getTime()
                        > clock.millis() - ConfigUtil.CONFIG.getDelayedDownload() * 60_000L) continue;
                File torrent = TorrentUtil.saveTorrent(ani, item);
                if (torrent == null || !torrent.isFile() || !TorrentUtil.singleVideo(torrent)
                        || !delivery.hashes.add(item.getInfoHash())) continue;
                if (!active(live) || !sameSettings(ani, live)) return;
                budget--;
                if (download(ani, item, path, torrent)) {
                    delivery.added++;
                    delivery.count++;
                    delivery.additions.merge(item.getSourceId(), 1, Integer::sum);
                    live.setCurrentEpisodeNumber(Math.max(Objects.requireNonNullElse(live.getCurrentEpisodeNumber(), 0),
                            (int) row.number()));
                    live.setLastDownloadTime(clock.millis());
                } else delivery.notAdded.merge(item.getSourceId(), 1, Integer::sum);
                break;
            }
        }
    }

    private static boolean latest(EpisodePlan plan, Item item) {
        var last = plan.grouped.values().stream().flatMap(Collection::stream)
                .filter(i -> i.getSourceId().equals(item.getSourceId()) && SubscriptionRules.logical(i) <= plan.view().high())
                .max(Comparator.comparingDouble(SubscriptionRules::logical)).orElse(item);
        if (last.getPubDate() == null || item.getPubDate() == null) return last.getEpisode().equals(item.getEpisode());
        return DateUtil.isSameDay(last.getPubDate(), item.getPubDate());
    }

    private boolean occupied(Ani ani, List<Item> options, List<TorrentsInfo> torrents, String path) {
        for (var info : torrents) {
            for (Item i : options) {
                if (info.getHash().equalsIgnoreCase(i.getInfoHash()) || path.equals(info.getDownloadDir())
                        && sameEpisodeName(ani.getOva(), ani.getSeason(), i.getEpisode(), i.getReName(), info.getName()))
                    return true;
            }
        }
        return false;
    }

    /**
     * 下载
     *
     * @param ani
     * @param item
     * @param savePath
     * @param torrentFile
     */
    public synchronized boolean download(Ani ani, Item item, String savePath, File torrentFile) {
        ani = ObjectUtil.clone(ani);

        String name = item.getReName();
        Boolean ova = ani.getOva();
        Boolean master = item.getMaster();
        String subgroup = item.getSubgroup();
        subgroup = StrUtil.blankToDefault(subgroup, "未知字幕组");
        ani.setSubgroup(subgroup);

        log.info("添加下载 {}", safe(name));

        if (!torrentFile.exists()) {
            log.error("种子下载出现问题 {} {}", name, FileUtils.getAbsolutePath(torrentFile));
            return false;
        }
        ThreadUtil.sleep(1000);
        savePath = FileUtils.getAbsolutePath(savePath);

        String text = StrFormatter.format("{} 已更新", name);
        if (!master) {
            text = StrFormatter.format("(备用RSS) {}", text);
        }
        if (!DownloadJournal.permits(ani, item, false)
                || !TorrentUtil.DOWNLOAD.download(ani, item, savePath, torrentFile, ova)) return false;
        TorrentUtil.touchEpisodeMarker(ani, item);
        var message = DownloadCompletion.message(ani, NotificationStatusEnum.DOWNLOAD_START, text);
        if (message != null) {
            try {
                var journal = new DeliveryJournal(DownloadJournal.store());
                var download = journal.download(item.getInfoHash(), savePath);
                if (download.isPresent()) journal.message(download.get(), message);
            } catch (SQLException e) {
                log.warn("开始下载消息登记失败");
            }
        }
        if (Boolean.TRUE.equals(ConfigUtil.CONFIG.getRename())) {
            String owner = ani.getId();
            long epoch = DeletionGate.generation();
            Activity.submit(() -> {
                try (var lease = DeletionGate.enter(owner)) {
                    if (lease != null && epoch == DeletionGate.generation()) eagerStartAddedTorrent(torrentFile, name);
                }
            });
        }
        return true;
    }

    private void eagerStartAddedTorrent(File torrentFile, String name) {
        if (!Boolean.TRUE.equals(ConfigUtil.CONFIG.getRename())) {
            return;
        }

        String hash = FileUtil.mainName(torrentFile);
        for (int i = 0; i < 3; i++) {
            try {
                Optional<TorrentsInfo> torrentsInfoOpt = TorrentUtil.getTorrentsInfos()
                        .stream()
                        .filter(torrentsInfo -> Objects.equals(torrentsInfo.getHash(), hash)
                                || Objects.equals(torrentsInfo.getName(), name))
                        .findFirst();
                if (torrentsInfoOpt.isEmpty()) {
                    continue;
                }
                TorrentUtil.rename(torrentsInfoOpt.get());
                return;
            } catch (Exception e) {
                log.debug("新下载任务定向启动失败 {} attempt={}", name, i + 1);
                log.debug(e.getMessage(), e);
            }
            ThreadUtil.sleep(1000);
        }
    }

    /** Registration is synchronous. Only persisted file jobs reach the upload threads. */
    public void dispatchNotification(TorrentsInfo info) {
        registerCompletion(info, new DeliveryJournal(DownloadJournal.store()));
    }

    public void registerCompletion(TorrentsInfo info, DeliveryJournal journal) {
        if (!"qBittorrent".equals(ConfigUtil.CONFIG.getDownloadToolType()) || info.getState() == null
                || !EnumSet.of(TorrentsInfo.State.queuedUP, TorrentsInfo.State.uploading, TorrentsInfo.State.stalledUP,
                TorrentsInfo.State.pausedUP, TorrentsInfo.State.stoppedUP).contains(info.getState())) return;
        String hash = info.getHash();
        if (StrUtil.isBlank(hash)) return;
        String tag = TorrentsTags.DOWNLOAD_COMPLETE.getValue();
        try {
            if (info.getTags().contains(tag)) {
                journal.store().observeTag(hash, tag);
                // Only a matching, accepted download can supply a new manifest.
                if (journal.download(hash, info.getDownloadDir()).isEmpty()) return;
            }
            if (Boolean.TRUE.equals(ConfigUtil.CONFIG.getRename())
                    && !info.getTags().contains(TorrentsTags.RENAME.getValue())) return;
            if (new DownloadCompletion(this, journal).register(info) && !info.getTags().contains(tag))
                TorrentUtil.addTags(info, tag);
        } catch (Exception e) {
            log.warn("下载完成登记或标记失败 {}", e.getClass().getSimpleName());
        }
    }

    /**
     * 获取下载位置
     *
     * @param ani
     * @return
     */
    public String getDownloadPath(Ani ani) {
        return getDownloadPath(ani, ConfigUtil.CONFIG);
    }

    /**
     * 获取下载位置
     *
     * @param ani
     * @return
     */
    public String getDownloadPath(Ani ani, Config config) {
        return getDownloadPath(ani, config, false);
    }

    public String getDownloadPath(Ani ani, Config config, boolean preview) {
        return FileUtils.getAbsolutePath(renderPath(ani, config, preview));
    }

    String renderPath(Ani ani, Config config, boolean preview) {
        Boolean customDownloadPath = ani.getCustomDownloadPath();
        String aniDownloadPath = ani.getDownloadPath();
        Boolean ova = ani.getOva();

        String downloadPathTemplate = config.getDownloadPathTemplate();
        String ovaDownloadPathTemplate = config.getOvaDownloadPathTemplate();
        if (ova && StrUtil.isNotBlank(ovaDownloadPathTemplate)) {
            // 剧场版位置
            downloadPathTemplate = ovaDownloadPathTemplate;
        }

        if (customDownloadPath && StrUtil.isNotBlank(aniDownloadPath)) {
            // 自定义下载位置
            downloadPathTemplate = StrUtil.split(aniDownloadPath, "\n", true, true)
                    .stream()
                    .map(FileUtils::getAbsolutePath)
                    .findFirst()
                    .orElse(downloadPathTemplate);
        }

        String title = ani.getTitle().trim();

        String pinyin = PinyinUtils.getPinyin(title);
        String letter = pinyin.substring(0, 1).toUpperCase();
        if (ReUtil.isMatch("^\\d$", letter)) {
            letter = "0";
        } else if (!ReUtil.isMatch("^[a-zA-Z]$", letter)) {
            letter = "#";
        }

        downloadPathTemplate = downloadPathTemplate.replace("${letter}", letter);

        Date releaseDate = ani.getReleaseDate();

        int year = DateUtil.year(releaseDate);
        int month = DateUtil.month(releaseDate) + 1;
        String monthFormat = String.format("%02d", month);

        // 季度
        if (
                downloadPathTemplate.contains("${quarter}") ||
                        downloadPathTemplate.contains("${quarterFormat}") ||
                        downloadPathTemplate.contains("${quarterName}")
        ) {
            int quarter;
            String quarterName;
            /*
            https://github.com/wushuo894/ani-rss/pull/451
            优化季度判断规则，避免将月底先行播放的番归类到上个季度
            */
            if (List.of(12, 1, 2).contains(month)) {
                if (month == 12) {
                    // 当使用季度信息, 并且月份等于12时, 年份自动 +1。避免年份与月份不一致
                    year++;
                }
                quarter = 1;
                quarterName = "冬";
            } else if (List.of(3, 4, 5).contains(month)) {
                quarter = 4;
                quarterName = "春";
            } else if (List.of(6, 7, 8).contains(month)) {
                quarter = 7;
                quarterName = "夏";
            } else {
                quarter = 10;
                quarterName = "秋";
            }
            String quarterFormat = String.format("%02d", quarter);
            downloadPathTemplate = downloadPathTemplate.replace("${quarter}", String.valueOf(quarter));
            downloadPathTemplate = downloadPathTemplate.replace("${quarterFormat}", quarterFormat);
            downloadPathTemplate = downloadPathTemplate.replace("${quarterName}", quarterName);
        }

        downloadPathTemplate = downloadPathTemplate.replace("${year}", String.valueOf(year));
        downloadPathTemplate = downloadPathTemplate.replace("${month}", String.valueOf(month));
        downloadPathTemplate = downloadPathTemplate.replace("${monthFormat}", monthFormat);

        int season = ani.getSeason();
        String seasonFormat = String.format("%02d", season);

        downloadPathTemplate = downloadPathTemplate.replace("${season}", String.valueOf(season));
        downloadPathTemplate = downloadPathTemplate.replace("${seasonFormat}", seasonFormat);
        downloadPathTemplate = replaceWeek(downloadPathTemplate, ani);

        if (downloadPathTemplate.contains("${bgmId}")) {
            String bgmId = preview ? RenameUtil.previewSubjectId(ani) : BgmUtil.subjectForTemplate(ani);
            downloadPathTemplate = downloadPathTemplate.replace("${bgmId}", bgmId);
        }

        List<Func1<Ani, Object>> list = List.of(
                Ani::getTitle,
                Ani::getThemoviedbName,
                Ani::getSubgroup
        );

        downloadPathTemplate = RenameUtil.replaceField(downloadPathTemplate, ani, list);

        String tmdbId = Opt.ofNullable(ani.getTmdb())
                .map(Tmdb::getId)
                .filter(StrUtil::isNotBlank)
                .orElse("");

        downloadPathTemplate = downloadPathTemplate.replace("${tmdbid}", tmdbId);

        if (downloadPathTemplate.contains("${jpTitle}")) {
            String jpTitle = preview ? StrUtil.blankToDefault(ani.getJpTitle(), "${jpTitle}") : RenameUtil.getJpTitle(ani);
            downloadPathTemplate = downloadPathTemplate.replace("${jpTitle}", jpTitle);
        }

        return downloadPathTemplate;
    }

    private String replaceWeek(String template, Ani ani) {
        Integer week = ani.getWeek();
        String weekValue = Objects.isNull(week) ? "" : String.valueOf(week);
        String weekName = getWeekName(week);

        template = template.replace("${week}", weekValue);
        template = template.replace("${weekName}", weekName);
        template = template.replace("${weekCn}", weekName);
        return template;
    }

    private String getWeekName(Integer week) {
        if (Objects.isNull(week)) {
            return "未知";
        }
        return switch (week) {
            case 1 -> "星期日";
            case 2 -> "星期一";
            case 3 -> "星期二";
            case 4 -> "星期三";
            case 5 -> "星期四";
            case 6 -> "星期五";
            case 7 -> "星期六";
            default -> "未知";
        };
    }


    private String getSeasonEpisodeToken(String name) {
        if (StrUtil.isBlank(name)) {
            return "";
        }
        String token = ReUtil.get(StringEnum.SEASON_REG, name.toUpperCase(), 0);
        return StrUtil.blankToDefault(token, "");
    }

    private boolean containsSeasonEpisodeToken(String name, String seasonEpisodeToken) {
        if (StrUtil.isBlank(name) || StrUtil.isBlank(seasonEpisodeToken)) {
            return false;
        }
        return java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(seasonEpisodeToken.toUpperCase())
                + "(?![0-9]|[.][0-9])").matcher(name.toUpperCase()).find();
    }

    private boolean sameEpisodeName(Boolean ova, Integer season, Double episode, String reName, String name) {
        if (StrUtil.isBlank(name)) {
            return false;
        }
        if (name.equalsIgnoreCase(reName)) {
            return true;
        }
        String seasonEpisodeToken = getSeasonEpisodeToken(reName);
        if (StrUtil.isNotBlank(seasonEpisodeToken) && containsSeasonEpisodeToken(name, seasonEpisodeToken)) {
            return true;
        }
        if (Boolean.TRUE.equals(ova)) {
            return false;
        }
        String mainName = FileUtil.mainName(name).trim().toUpperCase();
        if (!ReUtil.contains(StringEnum.SEASON_REG, mainName)) {
            return false;
        }
        String seasonStr = ReUtil.get(StringEnum.SEASON_REG, mainName, 1);
        String episodeStr = ReUtil.get(StringEnum.SEASON_REG, mainName, 2);
        if (StrUtil.isBlank(seasonStr) || StrUtil.isBlank(episodeStr)) {
            return false;
        }
        try {
            return Objects.equals(season, Integer.parseInt(seasonStr)) &&
                    Double.compare(episode, Double.parseDouble(episodeStr)) == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 根据任务反查订阅
     *
     * @param torrentsInfo
     * @return
     */
    public Optional<Ani> findAniByDownloadPath(TorrentsInfo torrentsInfo) {
        String downloadDir = torrentsInfo.getDownloadDir();
        return AniUtil.ANI_LIST
                .stream()
                .filter(ani -> {
                    String path = getDownloadPath(ani);
                    return path.equals(downloadDir);
                })
                .map(ObjectUtil::clone)
                .findFirst();
    }

    public Optional<Ani> findAniRefById(String id) {
        return AniUtil.ANI_LIST.stream()
                .filter(ani -> Objects.equals(ani.getId(), id))
                .findFirst();
    }
}
