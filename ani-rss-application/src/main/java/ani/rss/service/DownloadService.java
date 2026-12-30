package ani.rss.service;

import ani.rss.state.Activity;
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
import cn.hutool.core.date.DateField;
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
                if (results.stream().anyMatch(s -> !s.items().isEmpty()) && active(ani)) {
                    deliver(ani, results, delivery, login);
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
        final Set<Double> episodes = new HashSet<>();
        final Set<String> hashes = new HashSet<>();
    }

    // Keep the global download limit consistent across subscriptions while RSS requests run independently.
    private synchronized void deliver(Ani ani, List<SourceResult> results, Delivery delivery, BooleanSupplier login) {
        if (!"qBittorrent".equals(ConfigUtil.CONFIG.getDownloadToolType()) || !login.getAsBoolean()) {
            delivery.error = "QB_UNAVAILABLE";
            return;
        }
        List<TorrentsInfo> torrentsInfos = TorrentUtil.getTorrentsInfos();
        DownloadJournal.reconcile(ani, torrentsInfos);
        delivery.count = torrentsInfos.stream().filter(it -> it.getState() == null || !EnumSet.of(
                TorrentsInfo.State.queuedUP, TorrentsInfo.State.uploading, TorrentsInfo.State.stalledUP,
                TorrentsInfo.State.pausedUP, TorrentsInfo.State.stoppedUP).contains(it.getState())).count();

        String savePath = getDownloadPath(ani);
        List<Item> checked = new ArrayList<>();
        for (SourceResult source : results) {
            if (source.items().isEmpty()) continue;
            checked.addAll(source.items());
            refreshAniSubgroup(ani, source.items());
            downloadSource(ani, source.items(), torrentsInfos, delivery, savePath);
        }
        if (delivery.added > 0) {
            ani.setCurrentEpisodeNumber(ItemsUtil.currentEpisodeNumber(ani));
            ani.setLastDownloadTime(clock.millis());
        }
        ItemsUtil.omit(ani, checked);
    }

    private void downloadSource(Ani ani, List<Item> items, List<TorrentsInfo> torrentsInfos,
                                Delivery delivery, String savePath) {
        Config config = ConfigUtil.CONFIG;
        Integer downloadCount = config.getDownloadCount();
        Integer delayedDownload = config.getDelayedDownload();
        Boolean downloadNew = ani.getDownloadNew();

        List<Item> eligible = items.stream().filter(item -> DownloadJournal.permits(ani, item, true)).toList();
        ItemsUtil.procrastinating(ani, eligible);
        for (Item item : ItemsUtil.preferMandarinItems(eligible)) {
            if (TorrentUtil.hasEpisodeMarker(ani, item) || !DownloadJournal.permits(ani, item, true)) continue;
            String reName = item.getReName();
            String hash = item.getInfoHash();
            double logical = SubscriptionRules.logical(item);
            if (delivery.episodes.contains(logical) || delivery.hashes.contains(hash)) continue;

            if (downloadNew) {
                Item newItem = items.get(items.size() - 1);

                Date pubDate = item.getPubDate();
                Date newPubDate = newItem.getPubDate();
                if (Objects.nonNull(pubDate) && Objects.nonNull(newPubDate)) {
                    String pubDateFormat = DateUtil.format(pubDate, "yyyy-MM-dd");
                    String newPubDateFormat = DateUtil.format(newPubDate, "yyyy-MM-dd");
                    if (!pubDateFormat.equals(newPubDateFormat)) {
                        continue;
                    }
                } else if (!item.getEpisode().equals(newItem.getEpisode())) {
                    continue;
                }
            }

            Date pubDate = item.getPubDate();
            if (Objects.nonNull(pubDate) && delayedDownload > 0) {
                Date now = DateUtil.offset(new Date(clock.millis()), DateField.MINUTE, -delayedDownload);
                if (now.getTime() < pubDate.getTime()) {
                    log.info("延迟下载 {}", safe(reName));
                    continue;
                }
            }

            if (torrentsInfos
                    .stream()
                    .anyMatch(torrentsInfo -> torrentsInfo.getHash().equalsIgnoreCase(hash))) {
                continue;
            }

            if (itemDownloaded(ani, item, true)) {
                continue;
            }

            if (downloadCount > 0 && delivery.count >= downloadCount) {
                log.debug("达到同时下载数量限制 {}", downloadCount);
                continue;
            }

            File saveTorrent = TorrentUtil.saveTorrent(ani, item);

            if (saveTorrent == null || !saveTorrent.isFile()) {
                continue;
            }

            String itemSubgroup = StrUtil.blankToDefault(item.getSubgroup(), "");
            if (StrUtil.isNotBlank(itemSubgroup) && !"未知字幕组".equals(itemSubgroup)) {
                ani.setSubgroup(itemSubgroup);
            }

            if (!active(ani)) return;
            if (!delivery.hashes.add(item.getInfoHash())) continue;
            delivery.episodes.add(logical);
            if (download(ani, item, savePath, saveTorrent)) {
                delivery.added++;
                delivery.count++;
                delivery.additions.merge(item.getSourceId(), 1, Integer::sum);
            } else {
                delivery.notAdded.merge(item.getSourceId(), 1, Integer::sum);
            }
        }
    }

    private void refreshAniSubgroup(Ani ani, List<Item> items) {
        String currentSubgroup = StrUtil.blankToDefault(ani.getSubgroup(), "");
        if (StrUtil.isNotBlank(currentSubgroup) && !"未知字幕组".equals(currentSubgroup)) {
            return;
        }

        String subgroup = items.stream()
                .filter(item -> !Objects.equals(Boolean.FALSE, item.getMaster()))
                .map(Item::getSubgroup)
                .filter(StrUtil::isNotBlank)
                .filter(it -> !"未知字幕组".equals(it))
                .findFirst()
                .orElseGet(() -> items.stream()
                        .map(Item::getSubgroup)
                        .filter(StrUtil::isNotBlank)
                        .filter(it -> !"未知字幕组".equals(it))
                        .findFirst()
                        .orElse(""));

        if (StrUtil.isBlank(subgroup)) {
            return;
        }

        if (Objects.equals(ani.getSubgroup(), subgroup)) {
            return;
        }

        ani.setSubgroup(subgroup);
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
        if (Boolean.TRUE.equals(ConfigUtil.CONFIG.getRename()))
            Activity.submit(() -> eagerStartAddedTorrent(torrentFile, name));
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

        String bgmId = preview ? RenameUtil.previewSubjectId(ani) : BgmUtil.getSubjectId(ani);
        downloadPathTemplate = downloadPathTemplate.replace("${bgmId}", bgmId);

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


    /**
     * 判断是否已经下载过
     *
     * @param ani
     * @param item
     * @param downloadList
     * @return
     */
    public Boolean itemDownloaded(Ani ani, Item item, Boolean downloadList) {
        Config config = ConfigUtil.CONFIG;
        Integer season = ani.getSeason();
        Boolean ova = ani.getOva();
        String reName = item.getReName();
        Double episode = item.getEpisode();

        String downloadPath = getDownloadPath(ani);

        if (downloadList) {
            List<TorrentsInfo> torrentsInfos = TorrentUtil.getTorrentsInfos();
            for (TorrentsInfo torrentsInfo : torrentsInfos) {
                String downloadDir = torrentsInfo.getDownloadDir();
                if (!Objects.equals(downloadDir, downloadPath)) {
                    continue;
                }
                String name = torrentsInfo.getName();
                boolean sameEpisode = sameEpisodeName(ova, season, episode, reName, name);
                if (!sameEpisode) {
                    continue;
                }
                return true;
            }
        }

        Boolean rename = config.getRename();
        if (!rename) {
            return false;
        }

        String downloadPathTemplate = config.getDownloadPathTemplate();

        if (StrUtil.isBlank(downloadPathTemplate)) {
            return false;
        }

        Boolean fileExist = config.getFileExist();
        if (!fileExist) {
            return false;
        }

        List<File> files = FileUtils.listFileList(downloadPath);
        String seasonEpisodeToken = getSeasonEpisodeToken(reName);

        if (files.stream()
                .filter(file -> {
                    if (file.isFile()) {
                        String extName = FileUtil.extName(file);
                        if (StrUtil.isBlank(extName)) {
                            return false;
                        }
                        return FileUtils.isVideoFormat(extName);
                    }
                    return true;
                })
                .anyMatch(file -> {
                    if (ova) {
                        return file.isFile() && FileUtils.isVideoFormat(file.getName());
                    }

                    if (StrUtil.isNotBlank(seasonEpisodeToken) && containsSeasonEpisodeToken(file.getName(), seasonEpisodeToken)) {
                        return true;
                    }

                    String mainName = FileUtil.mainName(file);
                    if (StrUtil.isBlank(mainName)) {
                        return false;
                    }
                    mainName = mainName.trim().toUpperCase();
                    if (!ReUtil.contains(StringEnum.SEASON_REG, mainName)) {
                        return false;
                    }

                    String seasonStr = ReUtil.get(StringEnum.SEASON_REG, mainName, 1);

                    String episodeStr = ReUtil.get(StringEnum.SEASON_REG, mainName, 2);

                    if (StrUtil.isBlank(seasonStr) || StrUtil.isBlank(episodeStr)) {
                        return false;
                    }
                    return season == Integer.parseInt(seasonStr) && episode == Double.parseDouble(episodeStr);
                })) {
            return true;
        }
        return false;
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
