package ani.rss.service;

import ani.rss.commons.FileUtils;
import ani.rss.entity.Ani;
import ani.rss.entity.Item;
import ani.rss.entity.StandbyRss;
import ani.rss.enums.StringEnum;
import ani.rss.state.DownloadJournal;
import ani.rss.state.StateStore;
import ani.rss.state.SubscriptionRules;
import ani.rss.util.other.*;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.StrUtil;

import java.io.File;
import java.net.SocketTimeoutException;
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

        Ani saved = AniUtil.ANI_LIST.stream().filter(a -> a.getId().equals(subscriptionId)
                && Objects.equals(a.getSeason(), ani.getSeason()) && Objects.equals(a.getOva(), ani.getOva()))
                .findFirst().map(ObjectUtil::clone).orElse(null);
        Set<String> cache = new HashSet<>();
        if (saved != null) {
            File dir = TorrentUtil.torrentDirectory(ConfigUtil.getConfigDir(), saved);
            for (File file : FileUtils.listFiles(dir)) if (file.isFile()) cache.add(file.getName());
        }
        evidence(ani, saved != null, path, cache, items);
        List<Integer> missing = ItemsUtil.omitList(ani, cache);
        return Map.of("downloadPath", path, "items", items, "sources", sources, "omitList", missing);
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
                String row = id + ":" + stable(identity, String.valueOf(raw), String.valueOf(logical));
                item.setRowId(row).setLogicalEpisode(logical).setAutoDownload(auto)
                        .setMarkerEpisode(Ani.OFFSET_SCOPE_RENAME.equals(item.getScopeSnapshot()) ? raw : logical)
                        .setEpisodeBanned(ani.getNotDownload().contains(item.getEpisode()))
                        .setTorrentBanned(ani.getTorrentBans().stream().anyMatch(ban ->
                                hash.equalsIgnoreCase(ban.infoHash()) || ban.aliases().contains(item.getTorrent())));
                rows.putIfAbsent(row, item);
            }
            String status = !rows.isEmpty() ? "SUCCESS" : feed.rawCount() == 0 ? "EMPTY" : "FILTERED";
            return new Source(id, main, label, auto, status, rows.size(), "", List.copyOf(rows.values()));
        } catch (RuntimeException error) {
            // Never return exception text containing URLs, cookies, or feed contents.
            String message = "请求或解析失败";
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof SocketTimeoutException) message = "请求超时";
                if (cause instanceof IllegalStateException && String.valueOf(cause.getMessage()).matches("HTTP [0-9]{3}"))
                    message = cause.getMessage();
            }
            return new Source(id, main, label, auto, "ERROR", 0, message, List.of());
        }
    }

    private static boolean validHash(String hash) {
        return hash != null && hash.matches("[a-f0-9]{40}|[a-f0-9]{64}");
    }

    private static final Pattern EPISODE = Pattern.compile(StringEnum.SEASON_REG + "(?![0-9]|[.][0-9])");

    private static void evidence(Ani ani, boolean saved, String path, Set<String> cache, List<Item> items) {
        Set<Double> media = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (File file : FileUtils.listFiles(path)) {
            if (!file.isFile() || !FileUtils.isVideoFormat(file.getName())) continue;
            String name = file.getName().replaceFirst("[.][^.]+$", "");
            names.add(name);
            var token = EPISODE.matcher(name);
            if (token.find() && Double.parseDouble(token.group(1)) == ani.getSeason())
                media.add(Double.valueOf(token.group(2)));
        }
        Map<StateStore.PreviewKey, StateStore.Evidence> journal = null;
        if (saved) {
            try {
                journal = DownloadJournal.store().preview(ani.getId(), ani.getSeason(), ani.getOva() ? "OVA" : "TV");
            } catch (SQLException ignored) {
                // An unavailable journal must not be reported as an empty one.
            }
        }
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
                item.setQbStatus(state == null ? "NONE" : state.download())
                        .setUploadStatus(state == null ? "NONE" : state.upload());
            }
        }
    }
}
