package ani.rss.service;

import ani.rss.commons.FileUtils;
import ani.rss.entity.Ani;
import ani.rss.entity.Item;
import ani.rss.entity.StandbyRss;
import ani.rss.enums.StringEnum;
import ani.rss.state.DownloadJournal;
import ani.rss.state.TorrentIdentity;
import ani.rss.state.StateStore;
import ani.rss.state.EpisodeSnapshot;
import ani.rss.state.SubscriptionRules;
import ani.rss.util.other.*;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.StrUtil;

import java.io.File;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

import static ani.rss.state.SubscriptionRules.stable;

public final class PreviewService {
    private PreviewService() {}

    // Bound blocking RSS work independently of scheduled checks and the common pool.
    private static final Executor RSS = new ThreadPoolExecutor(6, 6, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(48), task -> {
                Thread worker = new Thread(task, "rss-preview");
                worker.setDaemon(true);
                return worker;
            }, new ThreadPoolExecutor.CallerRunsPolicy());

    public record Source(String sourceId, boolean master, String label, boolean autoDownload,
                         String status, int count, String error, List<Item> items) {}

    public static Map<String, Object> preview(Ani draft, String only, DownloadService downloads) {
        Ani ani = ObjectUtil.clone(draft);
        if (ani.getOva() == null) ani.setOva(false);
        String subscriptionId = ani.getId();
        List<StandbyRss> backups = Optional.ofNullable(ani.getStandbyRssList()).orElse(List.of());
        // Validate each backup separately so an incomplete entry cannot block the main feed.
        ani.setStandbyRssList(List.of());
        SubscriptionRules.initializePreview(ani);
        String path = downloads.getDownloadPath(ani, ConfigUtil.CONFIG, true);
        boolean standbyAuto = Boolean.TRUE.equals(ConfigUtil.CONFIG.getStandbyRss());
        Map<String, StandbyRss> feeds = new LinkedHashMap<>();
        feeds.put(ani.getSourceId(), null);
        for (StandbyRss entry : backups) {
            StandbyRss rss = entry == null ? new StandbyRss() : entry;
            String url = StrUtil.nullToEmpty(rss.getUrl()).trim();
            String id = StrUtil.blankToDefault(rss.getSourceId(), stable(ani.getId(), "standby", url));
            if (feeds.containsKey(id)) id = stable(id, url, rss.getLabel(), String.valueOf(rss.getOffset()), rss.getRssDownloadRuleName());
            while (feeds.containsKey(id)) id = stable(id, "duplicate");
            if (rss.getOffset() == null) rss.setOffset(0);
            feeds.put(id, rss.setSourceId(id).setUrl(url));
        }
        var requests = feeds.entrySet().stream()
                .filter(entry -> only == null || only.equals(entry.getKey()))
                .map(entry -> CompletableFuture.supplyAsync(() -> read(ani, entry.getValue(), standbyAuto), RSS))
                .toList();
        List<Source> sources = requests.stream().map(CompletableFuture::join).toList();
        // Stable sort preserves configured source order for each logical episode.
        List<Item> items = sources.stream()
                .flatMap(source -> source.items().stream().sorted(Comparator.comparing(Item::getRowId)))
                .sorted(Comparator.comparingDouble(Item::getLogicalEpisode))
                .toList();

        Ani current;
        synchronized (AniUtil.class) {
            current = AniUtil.ANI_LIST.stream().filter(a -> a.getId().equals(subscriptionId))
                    .findFirst().map(ObjectUtil::clone).orElse(null);
        }
        Ani saved = current != null && Objects.equals(current.getSeason(), ani.getSeason())
                && Objects.equals(current.getOva(), ani.getOva()) ? current : null;
        Ani rules = current == null ? ani : current;
        if (saved != null && items.stream().anyMatch(item -> item.getInfoHash() == null)) {
            try {
                Map<String, String> known = DownloadJournal.store().knownAliases(saved.getId());
                for (Item item : items) {
                    if (item.getInfoHash() == null)
                        item.setInfoHash(TorrentIdentity.knownHash(TorrentIdentity.aliases(item), known));
                }
            } catch (SQLException ignored) {
                // Keep the provisional identity and require verification at download time.
            }
        }
        for (Item item : items) {
            item.setEpisodeBanned(item.getEpisodeType() == null && SubscriptionRules.episodeBanned(rules, item))
                    .setTorrentBanned(TorrentIdentity.banned(rules.getTorrentBans(), item));
            if (DownloadJournal.reason(rules, item) == DownloadJournal.Reason.IDENTITY_UNKNOWN)
                item.setSkipReason("种子身份待核对");
            if (item.getEpisodeType() != null) item.setSkipReason("特殊集或合集，需核对文件归属");
            if (item.getEpisodeBanned() && !rules.getNotDownload().isEmpty() && rules.getLegacyOffsets().size() > 1)
                item.setSkipReason("旧命名号对应多个逻辑集，请核对");
        }
        Set<String> cache = new HashSet<>();
        if (saved != null) {
            File dir = TorrentUtil.torrentDirectory(ConfigUtil.getConfigDir(), saved);
            for (File file : FileUtils.listFiles(dir)) if (file.isFile()) cache.add(file.getName());
        }
        File[] media = FileUtils.listFiles(path);
        EpisodeSnapshot snapshot = null;
        if (saved != null) {
            try {
                snapshot = EpisodeSnapshot.read(DownloadJournal.store(), saved.getId(), saved.getSeason(),
                        saved.getOva() ? "OVA" : "TV");
            } catch (SQLException ignored) {
                // An unavailable journal must not be reported as an empty one.
            }
        }
        evidence(ani, saved != null, media, cache, items, snapshot == null ? null : snapshot.evidence());
        List<Integer> missing = List.of();
        if (snapshot != null && Boolean.TRUE.equals(ConfigUtil.CONFIG.getOmit()) && Boolean.TRUE.equals(saved.getOmit())) {
            cache.addAll(snapshot.cache());
            var tracking = EpisodePlan.state(saved);
            EpisodePlan.remember(saved, tracking, items);
            saved.setTracking(tracking);
            missing = List.copyOf(new EpisodePlan(saved, new EpisodePlan.Local(snapshot, cache, path, media), null, System.currentTimeMillis()).gaps);
        }
        Map<String, Object> result = new HashMap<>(Map.of("downloadPath", path, "items", items,
                "sources", sources, "omitList", missing));
        if (current != null) result.put("rules", Map.of("ruleRevision", rules.getRuleRevision(),
                "notDownload", rules.getNotDownload(), "legacyOffsets", rules.getLegacyOffsets(),
                "episodeBans", rules.getEpisodeBans(), "torrentBans", rules.getTorrentBans()));
        return result;
    }

    private static Source read(Ani ani, StandbyRss rss, boolean standbyAuto) {
        boolean main = rss == null;
        String id = main ? ani.getSourceId() : rss.getSourceId();
        String label = main ? StrUtil.blankToDefault(ani.getSubgroup(), "主源") : StrUtil.blankToDefault(rss.getLabel(), "备源");
        boolean auto = main || standbyAuto;
        try {
            if (StrUtil.isBlank(main ? ani.getUrl() : rss.getUrl())) throw new IllegalArgumentException();
            ItemsUtil.Feed feed = main ? ItemsUtil.getItems(ani, true) : ItemsUtil.getStandbyItems(ani, rss, true);
            Map<String, Item> rows = new LinkedHashMap<>();
            for (Item item : feed.items()) {
                double raw = item.getSourceEpisode(), logical = raw + item.getOffsetSnapshot();
                String hash = item.getInfoHash();
                String identity = validHash(hash) ? hash : item.getTorrent();
                if (item.getEpisodeType() != null) identity = item.getEpisodeType() + "/" + identity;
                String row = id + ":" + stable(identity, String.valueOf(raw), String.valueOf(logical));
                item.setRowId(row).setLogicalEpisode(logical).setAutoDownload(auto)
                        .setMarkerEpisode(Ani.OFFSET_SCOPE_RENAME.equals(item.getScopeSnapshot()) ? raw : logical);
                rows.putIfAbsent(row, item);
            }
            String status = feed.status();
            return new Source(id, main, label, auto, status, rows.size(), "", List.copyOf(rows.values()));
        } catch (RuntimeException error) {
            // Never return exception text containing URLs, cookies, or feed contents.
            String message = "请求或解析失败";
            if (error instanceof ItemsUtil.FeedFailure) {
                if ("TIMEOUT".equals(error.getMessage())) message = "请求超时";
                if (error.getMessage().startsWith("HTTP ")) message = error.getMessage();
            }
            return new Source(id, main, label, auto, "ERROR", 0, message, List.of());
        }
    }

    private static boolean validHash(String hash) {
        return TorrentIdentity.hash(hash) != null;
    }

    private static final Pattern EPISODE = Pattern.compile(StringEnum.SEASON_REG + "(?![0-9]|[.][0-9])");

    private static void evidence(Ani ani, boolean saved, File[] files, Set<String> cache, List<Item> items,
                                 Map<StateStore.PreviewKey, StateStore.Evidence> journal) {
        Set<Double> media = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (File file : files) {
            if (!file.isFile() || !FileUtils.isVideoFormat(file.getName())) continue;
            String name = file.getName().replaceFirst("[.][^.]+$", "");
            names.add(name);
            var token = EPISODE.matcher(name);
            if (token.find() && Double.parseDouble(token.group(1)) == ani.getSeason())
                media.add(Double.valueOf(token.group(2)));
        }
        Map<String, String> submitted = new HashMap<>();
        if (journal != null) journal.forEach((key, state) -> {
            if (Set.of("ACCEPTED", "SUCCEEDED", "UNKNOWN", "INTENT").contains(state.download()))
                submitted.put(key.hash(), state.download());
        });
        Set<String> banned = new HashSet<>();
        for (Item item : items) {
            if (item.getTorrentBanned() && validHash(item.getInfoHash())) banned.add(item.getInfoHash());
        }
        for (Item item : items) {
            String hash = item.getInfoHash();
            if (banned.contains(hash)) item.setTorrentBanned(true);
            boolean disk = names.contains(item.getReName()) || (!ani.getOva() && media.contains(item.getEpisode()));
            boolean marker = cache.contains(item.getEpisodeMarkerToken() + ".episode");
            boolean cached = cache.contains(hash + ".torrent") || cache.contains(hash + ".txt");
            item.setDiskFile(disk).setLocal(disk || marker || cached);
            if (saved) item.setCached(cached).setHistoryMarker(marker);
            if (journal != null) {
                var state = journal.get(new StateStore.PreviewKey(item.getLogicalEpisode(), hash));
                item.setQbStatus(submitted.getOrDefault(hash, state == null ? "NONE" : state.download()))
                        .setUploadStatus(state == null ? "NONE" : state.upload());
            }
        }
    }
}
