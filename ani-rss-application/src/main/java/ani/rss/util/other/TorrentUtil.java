package ani.rss.util.other;

import ani.rss.state.LocalFiles;
import ani.rss.commons.ExceptionUtils;
import ani.rss.commons.FileUtils;
import ani.rss.commons.PinyinUtils;
import ani.rss.download.BaseDownload;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.Item;
import ani.rss.entity.TorrentsInfo;
import ani.rss.enums.StringEnum;
import ani.rss.enums.TorrentsTags;
import ani.rss.service.ClearService;
import ani.rss.util.basic.HttpReq;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.ClassUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.extra.spring.SpringUtil;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.bittorrent.TorrentFile;

import java.io.File;
import java.util.List;
import java.util.Objects;

/**
 * 管理下载器的调用与种子存取
 */
@Slf4j
public class TorrentUtil {
    public static BaseDownload DOWNLOAD;

    /**
     * 获取任务列表
     *
     * @return
     */
    public static synchronized List<TorrentsInfo> getTorrentsInfos() {
        ThreadUtil.sleep(1000);
        return DOWNLOAD == null ? List.of() : DOWNLOAD.getTorrentsInfos();
    }

    /**
     * 获取种子存放文件夹
     *
     * @param ani
     * @return
     */
    public static File getTorrentDir(Ani ani) {
        return FileUtil.mkdir(torrentDirectory(ConfigUtil.getConfigDir(), ani));
    }

    public static File torrentDirectory(File configDir, Ani ani) {
        String title = ani.getTitle();
        Boolean ova = ani.getOva();
        Integer season = ani.getSeason();


        String pinyin = PinyinUtils.getPinyin(title);
        String s = pinyin.toUpperCase().substring(0, 1);
        if (ReUtil.isMatch("^\\d$", s)) {
            s = "0";
        } else if (!ReUtil.isMatch("^[a-zA-Z]$", s)) {
            s = "#";
        }

        File torrents = new File(StrFormatter.format("{}/torrents/{}/Season {}", configDir, title, season));
        if (!torrents.exists()) {
            torrents = new File(StrFormatter.format("{}/torrents/{}/{}/Season {}", configDir, s, title, season));
        }
        if (ova) {
            torrents = new File(StrFormatter.format("{}/torrents/{}", configDir, title));
            if (!torrents.exists()) {
                torrents = new File(StrFormatter.format("{}/torrents/{}/{}", configDir, s, title));
            }
        }
        return torrents;
    }

    /**
     * 获取种子
     *
     * @param ani
     * @param item
     * @return
     */
    public static File getTorrent(Ani ani, Item item) {
        String infoHash = item.getInfoHash();
        File torrents = getTorrentDir(ani);
        String torrent = item.getTorrent();
        if (ReUtil.contains(StringEnum.MAGNET_REG, torrent)
                || ReUtil.contains(StringEnum.ED2K_REG, torrent)) {
            return new File(torrents + "/" + infoHash + ".txt");
        }
        return new File(torrents + "/" + infoHash + ".torrent");
    }

    public static String getSeasonEpisodeToken(Item item) {
        if (Objects.isNull(item)) {
            return "";
        }
        String episodeMarkerToken = item.getEpisodeMarkerToken();
        if (StrUtil.isNotBlank(episodeMarkerToken)) {
            return episodeMarkerToken;
        }
        String reName = item.getReName();
        if (StrUtil.isBlank(reName)) {
            return "";
        }
        String token = ReUtil.get(StringEnum.SEASON_REG, reName.toUpperCase(), 0);
        return StrUtil.blankToDefault(token, "");
    }

    public static File getEpisodeMarker(Ani ani, Item item) {
        String token = getSeasonEpisodeToken(item);
        if (StrUtil.isBlank(token)) {
            return null;
        }
        return new File(getTorrentDir(ani), token.toUpperCase() + ".episode");
    }

    public static boolean exists(Ani ani, Item item) {
        File torrent = getTorrent(ani, item);
        if (torrent.exists()) {
            return true;
        }
        File marker = getEpisodeMarker(ani, item);
        return Objects.nonNull(marker) && marker.exists();
    }

    public static void touchEpisodeMarker(Ani ani, Item item) {
        synchronized (LocalFiles.class) {
            File marker = getEpisodeMarker(ani, item);
            if (Objects.isNull(marker)) {
                return;
            }
            if (!marker.exists()) FileUtil.touch(marker);
        }
    }

    /**
     * 下载种子文件
     *
     * @param item
     */
    public static File saveTorrent(Ani ani, Item item) {
        synchronized (LocalFiles.class) {
            String torrent = item.getTorrent();
            String reName = item.getReName();

            log.info("下载种子 {}", reName);
            File saveTorrentFile = getTorrent(ani, item);
            if (saveTorrentFile.exists()) {
                touchEpisodeMarker(ani, item);
                return saveTorrentFile;
            }

            try {
                if (ReUtil.contains(StringEnum.MAGNET_REG, torrent)) {
                    FileUtil.writeUtf8String(torrent, saveTorrentFile);
                    touchEpisodeMarker(ani, item);
                    log.info("种子下载完成 {}", reName);
                    return saveTorrentFile;
                }

                if (ReUtil.contains(StringEnum.ED2K_REG, torrent)) {
                    FileUtil.writeUtf8String(torrent, saveTorrentFile);
                    touchEpisodeMarker(ani, item);
                    log.info("种子下载完成 {}", reName);
                    return saveTorrentFile;
                }

                return HttpReq.get(torrent)
                        .thenFunction(res -> {
                            int status = res.getStatus();
                            if (status == 404) {
                                // 如果为 404 则写入空文件 已在 getMagnet 处理过
                                FileUtil.writeUtf8String("", saveTorrentFile);
                                touchEpisodeMarker(ani, item);
                                log.info("种子下载完成 {}", reName);
                                return saveTorrentFile;
                            }
                            HttpReq.assertStatus(res);
                            FileUtil.writeFromStream(res.bodyStream(), saveTorrentFile, true);
                            touchEpisodeMarker(ani, item);
                            log.info("种子下载完成 {}", reName);
                            return saveTorrentFile;
                        });
            } catch (Exception e) {
                String message = ExceptionUtils.getMessage(e);
                log.error("下载种子时出现问题 {}", message);
                log.error(message, e);
                // 种子未下载异常，删除
                FileUtil.del(saveTorrentFile);
            }
            return saveTorrentFile;
        }
    }

    /**
     * 登录 qBittorrent
     *
     * @return
     */
    public static synchronized Boolean login() {
        ThreadUtil.sleep(1000);
        Config config = ConfigUtil.CONFIG;
        if (DOWNLOAD == null || !"qBittorrent".equals(config.getDownloadToolType())) return false;
        String downloadPath = config.getDownloadPathTemplate();
        if (StrUtil.isBlank(downloadPath)) {
            log.warn("下载位置未设置");
            return false;
        }
        try {
            return DOWNLOAD.login(ConfigUtil.CONFIG);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 判断种子是否可以删除
     *
     * @param torrentsInfo
     * @return
     */
    public static Boolean isDelete(TorrentsInfo torrentsInfo) {
        Config config = ConfigUtil.CONFIG;
        Boolean awaitStalledUP = config.getAwaitStalledUP();

        TorrentsInfo.State state = torrentsInfo.getState();

        if (Objects.isNull(state)) {
            return false;
        }

        // 是否等待做种完毕
        if (awaitStalledUP) {
            return List.of(
                    TorrentsInfo.State.pausedUP.name(),
                    TorrentsInfo.State.stoppedUP.name()
            ).contains(state.name());
        }

        return List.of(
                TorrentsInfo.State.queuedUP.name(),
                TorrentsInfo.State.uploading.name(),
                TorrentsInfo.State.stalledUP.name(),
                TorrentsInfo.State.pausedUP.name(),
                TorrentsInfo.State.stoppedUP.name()
        ).contains(state.name());
    }


    /**
     * 删除已完成任务
     *
     * @param torrentsInfo 任务
     * @param forcedDelete 强制删除
     * @param deleteFiles  删除本地文件
     */
    public static synchronized Boolean delete(TorrentsInfo torrentsInfo, Boolean forcedDelete, Boolean deleteFiles) {
        Config config = ConfigUtil.CONFIG;
        Boolean delete = config.getDelete();

        String name = torrentsInfo.getName();

        if (forcedDelete) {
            log.info("删除任务 {}", name);
        } else {
            if (!isDelete(torrentsInfo)) {
                return false;
            }
            if (!delete) {
                return false;
            }
            log.info("删除已完成任务 {}", name);
        }
        ThreadUtil.sleep(500);
        Boolean b = DOWNLOAD.delete(torrentsInfo, deleteFiles);
        if (!b) {
            log.error("删除任务失败 {}", name);
            return false;
        }
        log.info("删除任务成功 {}", name);
        if (!deleteFiles) {
            return true;
        }
        // 清理空文件夹
        SpringUtil.getBean(ClearService.class).clearParentFile(new File(torrentsInfo.getDownloadDir() + "/" + name));
        return true;
    }


    /**
     * 删除已完成任务
     *
     * @param torrentsInfo
     */
    public static synchronized Boolean delete(TorrentsInfo torrentsInfo) {
        return delete(torrentsInfo, false, false);
    }

    /**
     * 重命名
     *
     * @param torrentsInfo
     */
    public static synchronized void rename(TorrentsInfo torrentsInfo) {
        Config config = ConfigUtil.CONFIG;
        Boolean rename = config.getRename();
        if (!rename) {
            return;
        }

        List<String> tags = torrentsInfo.getTags();
        if (tags.contains(TorrentsTags.RENAME.getValue())) {
            return;
        }

        ThreadUtil.sleep(1000);
        Boolean renamed = DOWNLOAD.rename(torrentsInfo);
        if (renamed) {
            addTags(torrentsInfo, TorrentsTags.RENAME.getValue());
        }
    }

    /**
     * 添加标签
     *
     * @param torrentsInfo
     * @param tags
     * @return
     */
    public static Boolean addTags(TorrentsInfo torrentsInfo, String tags) {
        if (StrUtil.isBlank(tags)) {
            return false;
        }
        String name = torrentsInfo.getName();
        log.debug("添加标签 {} {}", name, tags);
        boolean b = false;
        try {
            b = DOWNLOAD.addTags(torrentsInfo, tags);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
        }
        return b;
    }

    public static Boolean removeTags(TorrentsInfo torrentsInfo, String tags) {
        if (StrUtil.isBlank(tags)) {
            return false;
        }
        String name = torrentsInfo.getName();
        log.debug("移除标签 {} {}", name, tags);
        boolean b = false;
        try {
            b = DOWNLOAD.removeTags(torrentsInfo, tags);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
        }
        return b;
    }

    public static Boolean pause(TorrentsInfo torrentsInfo) {
        try {
            return DOWNLOAD.pause(torrentsInfo);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            return false;
        }
    }

    public static Boolean resume(TorrentsInfo torrentsInfo) {
        try {
            return DOWNLOAD.resume(torrentsInfo);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            return false;
        }
    }


    /**
     * 修改保存位置
     *
     * @param torrentsInfo
     * @param path
     */
    public static void setSavePath(TorrentsInfo torrentsInfo, String path) {
        if (StrUtil.isBlank(path)) {
            return;
        }
        try {
            log.info("修改保存位置 {} ==> {}", torrentsInfo.getName(), path);
            DOWNLOAD.setSavePath(torrentsInfo, path);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
        }
    }

    public static synchronized void load() {
        Config config = ConfigUtil.CONFIG;
        String download = config.getDownloadToolType();

        if (!"qBittorrent".equals(download)) {
            DOWNLOAD = null;
            log.warn("请先配置 qBittorrent，已暂停自动投递");
            return;
        }

        DOWNLOAD = SpringUtil.getBean(ClassUtil.loadClass("ani.rss.download." + download));
        log.info("下载工具 {}", download);
    }

    /**
     * 通过种子获取到磁力链接
     *
     * @param file
     * @return
     */
    public static String getMagnet(File file) {
        String hexHash = FileUtil.mainName(file);
        if (file.length() < 1) {
            return StrFormatter.format("magnet:?xt=urn:btih:{}", hexHash);
        }
        String extName = FileUtil.extName(file);
        if ("txt".equals(extName)) {
            return FileUtil.readUtf8String(file);
        }
        try {
            TorrentFile torrentFile = new TorrentFile(file);
            hexHash = torrentFile.getHexHash();
        } catch (Exception e) {
            log.error("转换种子为磁力链接时出现错误 {}", FileUtils.getAbsolutePath(file));
            log.error(e.getMessage(), e);
        }
        return StrFormatter.format("magnet:?xt=urn:btih:{}", hexHash);
    }

}
