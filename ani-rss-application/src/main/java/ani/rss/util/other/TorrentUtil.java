package ani.rss.util.other;

import ani.rss.state.DeletionGate;

import ani.rss.state.LocalFiles;
import ani.rss.state.DownloadJournal;
import ani.rss.state.TorrentIdentity;
import ani.rss.commons.FileUtils;
import ani.rss.commons.PinyinUtils;
import ani.rss.download.qBittorrent;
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
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.extra.spring.SpringUtil;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.bittorrent.TorrentFile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.List;
import java.util.Objects;

/**
 * 管理下载器的调用与种子存取
 */
@Slf4j
public class TorrentUtil {
    public static BaseDownload DOWNLOAD;

    public record Observed(String hash, String name, String directory, boolean complete) {}
    private record Listing(String batch, BaseDownload downloader, List<Observed> rows) {}
    private static volatile Listing listing;

    public static void invalidate() { listing = null; }

    // Reuse the last normal qB scan. Progress views never log in or start a scan.
    public static List<Observed> observed() {
        Listing snapshot = listing;
        return snapshot != null && snapshot.downloader == DOWNLOAD
                && Objects.equals(snapshot.batch, ConfigUtil.CONFIG.getBatchId()) ? snapshot.rows : List.of();
    }

    /**
     * 获取任务列表
     *
     * @return
     */
    public static synchronized List<TorrentsInfo> getTorrentsInfos() {
        ThreadUtil.sleep(1000);
        BaseDownload downloader = DOWNLOAD;
        if (downloader == null) return List.of();
        long epoch = DeletionGate.generation();
        var torrents = downloader.getTorrentsInfos().stream().filter(t -> !DeletionGate.blocked(t.getHash())).toList();
        if (epoch != DeletionGate.generation()) return List.of();
        listing = new Listing(ConfigUtil.CONFIG.getBatchId(), downloader, torrents.stream()
                .map(t -> new Observed(t.getHash(), t.getName(), t.getDownloadDir(),
                        t.getSize() != null && t.getSize() > 0 && Objects.equals(t.getSize(), t.getCompleted()))).toList());
        if (epoch != DeletionGate.generation()) {
            invalidate();
            return List.of();
        }
        return torrents;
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
        String hash = TorrentIdentity.hash(item.getInfoHash());
        if (hash == null) throw new IllegalArgumentException("种子身份待核对");
        boolean magnet = item.getTorrent().toLowerCase(Locale.ROOT).startsWith("magnet:?");
        return new File(getTorrentDir(ani), hash + (magnet ? ".txt" : ".torrent"));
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

    public static boolean hasEpisodeMarker(Ani ani, Item item) {
        File marker = getEpisodeMarker(ani, item);
        return Objects.nonNull(marker) && marker.exists();
    }

    public static void touchEpisodeMarker(Ani ani, Item item) {
        synchronized (LocalFiles.class) {
            if (DeletionGate.blocked(ani.getId())) return;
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
        File temporary = null;
        try {
            if (!DownloadJournal.permits(ani, item, true)) return null;
            String link = item.getTorrent().trim();
            String hash = TorrentIdentity.hash(item.getInfoHash());
            File cached = hash == null ? null : getTorrent(ani, item);
            if (cached != null && cached.isFile()) {
                if (!hash.equals(payloadHash(cached))) return null;
                return DownloadJournal.resolved(ani, item) ? cached : null;
            }
            boolean magnet = link.toLowerCase(Locale.ROOT).startsWith("magnet:?");
            if (magnet) {
                hash = magnetHash(link);
            } else {
                if (!link.matches("(?i)https?://.+")) return null;
                temporary = File.createTempFile("ani-rss-", ".torrent");
                File target = temporary;
                HttpReq.get(link).then(response -> {
                    HttpReq.assertStatus(response);
                    FileUtil.writeFromStream(response.bodyStream(), target, true);
                });
                hash = payloadHash(temporary);
            }
            String declared = TorrentIdentity.hash(item.getInfoHash());
            if (hash == null || declared != null && !declared.equals(hash)) return null;
            item.setInfoHash(hash);
            synchronized (AniUtil.class) {
                if (!DownloadJournal.resolved(ani, item)) return null;
                synchronized (LocalFiles.class) {
                    File file = getTorrent(ani, item);
                    if (!file.exists()) {
                        if (magnet) Files.writeString(file.toPath(), link);
                        else Files.copy(temporary.toPath(), file.toPath());
                    }
                    return file;
                }
            }
        } catch (Exception e) {
            log.warn("种子获取失败或身份待核对 {}", e.getClass().getSimpleName());
            return null;
        } finally {
            if (temporary != null) FileUtil.del(temporary);
        }
    }

    /** RSS repair cannot authorize a second video hidden in the same payload. */
    public static boolean singleVideo(File file) {
        if (file.getName().endsWith(".txt")) return true;
        try {
            int videos = 0;
            for (String name : new TorrentFile(file).getFilenames()) {
                if (FileUtils.isVideoFormat(name) && ++videos > 1) return false;
            }
            return true;
        } catch (Exception invalid) {
            return false;
        }
    }

    public static String magnetHash(String link) {
        if (!link.matches("(?i)magnet:[?]\\S+")) return null;
        return TorrentIdentity.hash(link);
    }

    public static String payloadHash(File file) throws IOException {
        if (file.getName().endsWith(".txt")) return magnetHash(Files.readString(file.toPath(), StandardCharsets.UTF_8).trim());
        if (file.length() == 0) return null;
        return TorrentIdentity.hash(new TorrentFile(file).getHexHash());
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
        if (tags.contains(TorrentsTags.RENAME.getValue()) || tags.contains(TorrentsTags.DOWNLOAD_COMPLETE.getValue())
                || torrentsInfo.getState() == TorrentsInfo.State.pausedUP
                || torrentsInfo.getState() == TorrentsInfo.State.stoppedUP) {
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

        DOWNLOAD = SpringUtil.getBean(qBittorrent.class);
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
