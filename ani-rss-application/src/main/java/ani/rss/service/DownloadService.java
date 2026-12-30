package ani.rss.service;

import ani.rss.state.Activity;
import ani.rss.state.DownloadJournal;
import ani.rss.state.DeliveryJournal;
import ani.rss.commons.ExceptionUtils;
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
import cn.hutool.core.thread.ExecutorBuilder;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import lombok.Synchronized;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import wushuo.tmdb.api.entity.Tmdb;

import java.io.File;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 下载的主要逻辑
 */
@Slf4j
@Service
public class DownloadService {
    private static final Object LOCK = new Object();
    private static final Set<String> COMPLETED_NOTIFICATION_HASHES = Collections.synchronizedSet(new LinkedHashSet<>());
    private static final ExecutorService COMPLETED_TORRENT_EXECUTOR = ExecutorBuilder.create()
            .setCorePoolSize(2)
            .setMaxPoolSize(4)
            .setWorkQueue(new LinkedBlockingQueue<>(256))
            .build();
    public record DownloadAniResult(int itemCount, int addedCount) {
    }

    /**
     * 下载动漫
     *
     * @param ani
     */
    @Synchronized("LOCK")
    public DownloadAniResult downloadAni(Ani ani) {
        Config config = ConfigUtil.CONFIG;
        if (!"qBittorrent".equals(config.getDownloadToolType())) return new DownloadAniResult(0, 0);

        String title = ani.getTitle();
        List<TorrentsInfo> torrentsInfos = TorrentUtil.getTorrentsInfos();

        DownloadJournal.reconcile(ani, torrentsInfos);
        long count = torrentsInfos
                .stream()
                .filter(it -> {
                    TorrentsInfo.State state = it.getState();
                    if (Objects.isNull(state)) {
                        return true;
                    }
                    // 未下载完成
                    return !List.of(
                            TorrentsInfo.State.queuedUP.name(),
                            TorrentsInfo.State.uploading.name(),
                            TorrentsInfo.State.stalledUP.name(),
                            TorrentsInfo.State.pausedUP.name(),
                            TorrentsInfo.State.stoppedUP.name()
                    ).contains(state.name());
                })
                .count();

        String savePath = getDownloadPath(ani);

        List<Item> mainItems;
        try {
            mainItems = ItemsUtil.getItems(ani);
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            log.error("{} 主RSS检查失败 {}", title, message);
            log.error(message, e);
            mainItems = new ArrayList<>();
        }
        boolean subgroupChanged = refreshAniSubgroup(ani, mainItems);
        log.debug("{} 主RSS共 {} 个", title, mainItems.size());

        List<Item> checkedItems = new ArrayList<>(mainItems);
        SourceDownloadResult sourceResult = downloadSource(ani, mainItems, torrentsInfos, count, savePath);
        count = sourceResult.count();

        boolean sync = sourceResult.sync();
        int addedCount = sourceResult.addedCount();

        if (addedCount == 0 && config.getStandbyRss()) {
            List<StandbyRss> standbyRssList = ani.getStandbyRssList();
            if (Objects.nonNull(standbyRssList)) {
                for (StandbyRss standbyRss : standbyRssList) {
                    ThreadUtil.sleep(1000);
                    try {
                        List<Item> standbyItems = ItemsUtil.getStandbyItems(ani, standbyRss);
                        checkedItems.addAll(standbyItems);
                        log.debug("{} 备用RSS {} 共 {} 个", title, StrUtil.blankToDefault(standbyRss.getLabel(), "未知字幕组"), standbyItems.size());
                        sourceResult = downloadSource(ani, standbyItems, torrentsInfos, count, savePath);
                        count = sourceResult.count();
                        sync = sync || sourceResult.sync();
                        addedCount += sourceResult.addedCount();
                        subgroupChanged = refreshAniSubgroup(ani, standbyItems) || subgroupChanged;
                        if (sourceResult.addedCount() > 0) {
                            break;
                        }
                    } catch (Exception e) {
                        String message = ExceptionUtils.getMessage(e);
                        log.error("{} 备用RSS检查失败 {}", title, message);
                        log.error(message, e);
                    }
                }
            }
        }

        if (sync) {
            int size = ItemsUtil.currentEpisodeNumber(ani);
            // 更新当前集数
            ani.setCurrentEpisodeNumber(size);
            // 更新下载时间
            ani.setLastDownloadTime(System.currentTimeMillis());
            AniUtil.sync();
        } else if (subgroupChanged) {
            AniUtil.sync();
        }

        ItemsUtil.omit(ani, checkedItems);
        // Legacy markers are evidence only. Completion requires per-episode verification.
        return new DownloadAniResult(checkedItems.size(), addedCount);
    }

    private record SourceDownloadResult(long count, int addedCount, boolean sync) {
    }

    private SourceDownloadResult downloadSource(Ani ani,
                                                List<Item> items,
                                                List<TorrentsInfo> torrentsInfos,
                                                long count,
                                                String savePath) {
        Config config = ConfigUtil.CONFIG;
        Integer downloadCount = config.getDownloadCount();
        Integer delayedDownload = config.getDelayedDownload();
        Boolean downloadNew = ani.getDownloadNew();

        boolean sync = false;
        int addedCount = 0;

        List<Item> eligible = items.stream().filter(item -> DownloadJournal.permits(ani, item, true)).toList();
        ItemsUtil.procrastinating(ani, eligible);
        for (Item item : ItemsUtil.preferMandarinItems(eligible)) {
            if (TorrentUtil.hasEpisodeMarker(ani, item) || !DownloadJournal.permits(ani, item, true)) continue;
            String reName = item.getReName();
            String hash = item.getInfoHash();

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
                Date now = DateUtil.offset(new Date(), DateField.MINUTE, -delayedDownload);
                if (now.getTime() < pubDate.getTime()) {
                    log.info("延迟下载 {}", reName);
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

            if (downloadCount > 0 && count >= downloadCount) {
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

            if (!AniUtil.ANI_LIST.contains(ani)) {
                return new SourceDownloadResult(count, addedCount, sync);
            }

            if (download(ani, item, savePath, saveTorrent)) {
                sync = true;
                addedCount++;
                count++;
            }
        }

        return new SourceDownloadResult(count, addedCount, sync);
    }

    /**
     * 删除备用rss
     *
     * @param ani
     * @param item
     */
    public void deleteStandbyRss(Ani ani, Item item) {
        Config config = ConfigUtil.CONFIG;
        Boolean standbyRss = config.getStandbyRss();
        Boolean coexist = config.getCoexist();
        Boolean delete = config.getDelete();
        String reName = item.getReName();

        if (!delete) {
            return;
        }

        if (!standbyRss) {
            return;
        }

        if (coexist) {
            // 开启多字幕组共存将不会进行洗版
            return;
        }

        if (!ReUtil.contains(StringEnum.SEASON_REG, reName)) {
            return;
        }
        reName = ReUtil.get(StringEnum.SEASON_REG, reName, 0);

        String downloadPath = getDownloadPath(ani);

        List<TorrentsInfo> torrentsInfos = TorrentUtil.getTorrentsInfos();

        String finalReName = reName;
        TorrentsInfo standbyRSS = torrentsInfos
                .stream()
                .filter(torrentsInfo -> {
                    String downloadDir = torrentsInfo.getDownloadDir();
                    if (!downloadDir.equals(downloadPath)) {
                        return false;
                    }
                    if (!ReUtil.contains(StringEnum.SEASON_REG, torrentsInfo.getName())) {
                        return false;
                    }
                    String s = ReUtil.get(StringEnum.SEASON_REG, torrentsInfo.getName(), 0);
                    return s.equals(finalReName);
                })
                .findFirst()
                .orElse(null);
        if (Objects.nonNull(standbyRSS)) {
            TorrentUtil.delete(standbyRSS, true, true);
        }

        File[] files = FileUtils.listFiles(downloadPath);
        for (File file : files) {
            String fileMainName = FileUtil.mainName(file);
            if (StrUtil.isBlank(fileMainName)) {
                continue;
            }
            if (!ReUtil.contains(StringEnum.SEASON_REG, fileMainName)) {
                continue;
            }
            fileMainName = ReUtil.get(StringEnum.SEASON_REG, fileMainName, 0);
            if (!fileMainName.equals(reName)) {
                continue;
            }
            boolean isDel = false;
            // 文件在删除前先判断其格式
            if (file.isFile()) {
                String extName = FileUtil.extName(file);
                // 没有后缀 跳过
                if (StrUtil.isBlank(extName)) {
                    continue;
                }
                if (FileUtils.isVideoFormat(extName)) {
                    isDel = true;
                }
                if (List.of("nfo", "bif").contains(extName)) {
                    isDel = true;
                }
                if (file.getName().endsWith("-thumb.jpg")) {
                    isDel = true;
                }
            }
            if (file.isDirectory()) {
                isDel = true;
            }
            if (isDel) {
                log.info("已开启备用RSS, 自动删除 {}", FileUtils.getAbsolutePath(file));
                try {
                    FileUtil.del(file);
                    log.info("删除成功 {}", FileUtils.getAbsolutePath(file));
                } catch (Exception e) {
                    log.error("删除失败 {}", FileUtils.getAbsolutePath(file));
                    log.error(e.getMessage(), e);
                }
            }
        }
    }

    private boolean refreshAniSubgroup(Ani ani, List<Item> items) {
        String currentSubgroup = StrUtil.blankToDefault(ani.getSubgroup(), "");
        if (StrUtil.isNotBlank(currentSubgroup) && !"未知字幕组".equals(currentSubgroup)) {
            return false;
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
            return false;
        }

        if (Objects.equals(ani.getSubgroup(), subgroup)) {
            return false;
        }

        ani.setSubgroup(subgroup);
        return true;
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

        log.info("添加下载 {}", name);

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

    /**
     * 下载完成通知
     *
     * @param torrentsInfo
     */
    public void dispatchNotification(TorrentsInfo info) {
        if (!"qBittorrent".equals(ConfigUtil.CONFIG.getDownloadToolType()) || info.getState() == null
                || !EnumSet.of(TorrentsInfo.State.queuedUP, TorrentsInfo.State.uploading, TorrentsInfo.State.stalledUP,
                TorrentsInfo.State.pausedUP, TorrentsInfo.State.stoppedUP).contains(info.getState())) return;
        String hash = info.getHash();
        if (StrUtil.isBlank(hash) || Boolean.TRUE.equals(ConfigUtil.CONFIG.getRename())
                && !info.getTags().contains(TorrentsTags.RENAME.getValue())) return;
        if (info.getTags().contains(TorrentsTags.DOWNLOAD_COMPLETE.getValue())) {
            try {
                DownloadJournal.store().observeTag(hash, TorrentsTags.DOWNLOAD_COMPLETE.getValue());
            } catch (SQLException e) {
                log.warn("旧标签登记失败");
            }
            return;
        }
        if (!COMPLETED_NOTIFICATION_HASHES.add(hash)) return;
        try {
            Activity.submit(COMPLETED_TORRENT_EXECUTOR, () -> {
                try {
                    var completion = new DownloadCompletion(this, new DeliveryJournal(DownloadJournal.store()));
                    if (completion.register(info)) TorrentUtil.addTags(info, TorrentsTags.DOWNLOAD_COMPLETE.getValue());
                } catch (Exception e) {
                    log.warn("下载完成登记或标记失败 {}", e.getClass().getSimpleName());
                } finally {
                    COMPLETED_NOTIFICATION_HASHES.remove(hash);
                }
            });
        } catch (RuntimeException e) {
            COMPLETED_NOTIFICATION_HASHES.remove(hash);
            throw e;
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
