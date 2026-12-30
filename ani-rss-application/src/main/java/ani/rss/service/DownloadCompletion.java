package ani.rss.service;

import ani.rss.commons.FileUtils;
import ani.rss.download.qBittorrent;
import ani.rss.entity.*;
import ani.rss.enums.*;
import ani.rss.state.DeliveryJournal;
import ani.rss.state.DeliveryJournal.*;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.StrUtil;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;

import static ani.rss.util.other.ConfigUtil.CONFIG;

public final class DownloadCompletion {
    private final DownloadService downloads;
    private final DeliveryJournal journal;

    public DownloadCompletion(DownloadService downloads, DeliveryJournal journal) {
        this.downloads = downloads;
        this.journal = journal;
    }

    public static NotificationConfig enabled(NotificationTypeEnum type) {
        return CONFIG.getNotificationConfigList().stream()
                .filter(c -> c.getNotificationType() == type && Boolean.TRUE.equals(c.getEnable()))
                .findFirst().orElse(null);
    }

    public static NotificationConfig selected(Ani ani, NotificationStatusEnum event) {
        NotificationConfig c = enabled(NotificationTypeEnum.SERVER_CHAN);
        return Boolean.TRUE.equals(ani.getMessage()) && c != null && c.getStatusList() != null
                && c.getStatusList().contains(event) ? c : null;
    }

    static Message message(Ani ani, NotificationStatusEnum event, String text) {
        return selected(ani, event) == null ? null : new Message(event, text, ani.getSubgroup());
    }

    public boolean register(TorrentsInfo info) throws SQLException {
        Download d = journal.download(info.getHash(), info.getDownloadDir()).orElse(null);
        if (d == null || !Set.of("TV", "OVA").contains(d.type())) return false;
        Ani ani = downloads.findAniRefById(d.subscription()).map(ObjectUtil::clone).orElse(null);
        if (ani == null || ani.getSeason() != d.season() || ani.getOva() != "OVA".equals(d.type())) return false;
        ani.getStandbyRssList().stream().map(StandbyRss::getLabel).filter(info.getTags()::contains)
                .findFirst().ifPresent(ani::setSubgroup);
        List<qBittorrent.FileEntity> selected = qBittorrent.files(info, true, CONFIG).stream()
                .filter(f -> f.getPriority() > 0).toList();
        if (selected.isEmpty() || selected.stream().anyMatch(f -> !Double.valueOf(1).equals(f.getProgress()))) return false;

        String prefix = info.getTags().contains(TorrentsTags.BACK_RSS.getValue()) ? "(备用RSS) " : "";
        Message event = message(ani, NotificationStatusEnum.DOWNLOAD_END, prefix + info.getName() + " 下载完成");
        List<Media> files;
        String hold = Boolean.TRUE.equals(ani.getUpload()) && enabled(NotificationTypeEnum.OPEN_LIST_UPLOAD) == null
                ? "未启用 OpenList，保留本地" : null;
        try {
            files = plan(ani, info, d, selected);
        } catch (IOException | RuntimeException ex) {
            files = List.of();
            hold = ex instanceof IOException && !(ex instanceof FileSystemException)
                    ? ex.getMessage() + "，保留本地" : "来源或目标映射无法核对，保留本地";
        }
        return journal.finish(d, files, event, hold, System.currentTimeMillis());
    }

    private List<Media> plan(Ani ani, TorrentsInfo info, Download d, List<qBittorrent.FileEntity> selected) throws IOException {
        Path base = absolute(d.directory());
        NotificationConfig upload = Boolean.TRUE.equals(ani.getUpload()) ? enabled(NotificationTypeEnum.OPEN_LIST_UPLOAD) : null;
        Path target = upload == null ? null : destination(ani, upload);
        Set<String> stems = new HashSet<>();
        for (var f : selected) {
            if (!FileUtils.isVideoFormat(f.getName())) continue;
            String name = Path.of(f.getName()).getFileName().toString();
            String stem = name.substring(0, name.lastIndexOf('.'));
            if (!ani.getOva()) {
                var token = Pattern.compile(StringEnum.SEASON_REG).matcher(stem);
                if (!stem.equals(info.getName()) || !token.find() || Integer.parseInt(token.group(1)) != d.season()
                        || Double.parseDouble(token.group(2)) != d.filenameNo() || token.find())
                    throw new IOException("命名与本次投递不符");
            }
            stems.add(stem);
        }
        if (stems.isEmpty()) throw new IOException("没有正片");

        List<Media> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<String> targets = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (var f : selected) {
            String relative = f.getName();
            if (relative.contains("\\") || relative.contains(":") || Path.of(relative).isAbsolute()
                    || !Path.of(relative).normalize().toString().equals(relative) || !seen.add(relative))
                throw new IOException("文件路径无效");
            Path source = base.resolve(relative);
            if (!source.startsWith(base)) throw new IOException("文件越界");
            String name = source.getFileName().toString();
            boolean video = FileUtils.isVideoFormat(name);
            if (!video && stems.stream().noneMatch(s -> name.startsWith(s + ".")))
                throw new IOException("字幕归属不明");
            String identity = identity(source, f.getSize());
            Tracking t = null;
            String error = null;
            if (upload != null) {
                if (!targets.add(name)) throw new IOException("本次文件存在同名目标");
                Path mapped = map(upload, source);
                if (mapped.getName(0).equals(target.getName(0))) throw new IOException("来源和目标挂载相同");
                t = new Tracking(OpenListClient.origin(upload), mapped.toString(), 0, 0, 0, 0);
                if (!Boolean.TRUE.equals(upload.getOpenListUploadNoOverwriteConfirmed())) error = Issue.POLICY_REQUIRED.name();
            }
            result.add(new Media(relative, video ? "VIDEO" : "SUBTITLE", source.toString(), identity,
                    f.getSize(), target == null ? null : target.resolve(name).toString(), t, error));
        }
        return result;
    }

    int backfill(Ani ani, ani.rss.state.EpisodeSnapshot.Attempt attempt) throws SQLException {
        var c = enabled(NotificationTypeEnum.OPEN_LIST_UPLOAD);
        if (!Boolean.TRUE.equals(ani.getUpload()) || c == null || !attempt.downloaded()
                || attempt.files().stream().noneMatch(f -> "VIDEO".equals(f.role()))) return 0;
        List<Media> files = new ArrayList<>();
        Path directory = destination(ani, c);
        try {
            for (var f : attempt.files()) {
                Path source = absolute(f.path());
                Path mapped = map(c, source);
                if (directory.getName(0).equals(mapped.getName(0))
                        || !matches(f.identity(), identity(source, f.bytes()))) return 0;
                var tracking = new Tracking(OpenListClient.origin(c), mapped.toString(), 0, 0, 0, 0);
                String name = source.getFileName().toString();
                files.add(new Media(name, f.role(), f.path(), f.identity(), f.bytes(),
                        directory.resolve(name).toString(), tracking, null));
            }
        } catch (IOException | IllegalArgumentException invalid) {
            return 0;
        }
        return journal.backfill(attempt, files);
    }

    private Path destination(Ani ani, NotificationConfig config) {
        String template = ani.getCustomUploadEnable() ? ani.getCustomUploadPathTarget()
                : ani.getOva() ? config.getOpenListUploadOvaPath() : config.getOpenListUploadPath();
        absolute(template);
        Ani copy = ObjectUtil.clone(ani).setDownloadPath(template).setCustomDownloadPath(true);
        // Validate substitutions before FileUtils normalizes away any ".." components.
        String directory = downloads.renderPath(copy, CONFIG, true);
        if (directory.contains("${")) throw new IllegalArgumentException();
        return absolute(directory);
    }

    private static Path absolute(String value) {
        Path path = Path.of(value);
        if (!path.isAbsolute() || path.getNameCount() < 1 || !path.normalize().equals(path)
                || value.contains("\\") || value.contains("\n") || value.contains("\r"))
            throw new IllegalArgumentException();
        return path;
    }

    public static Path map(NotificationConfig c, Path source) {
        Path root = absolute(StrUtil.blankToDefault(c.getOpenListUploadLocalPathPrefix(), "/downloads"));
        Path mount = absolute(StrUtil.blankToDefault(c.getOpenListUploadLocalOpenListPathPrefix(), "/local"));
        if (!source.startsWith(root) || source.equals(root) || !source.normalize().equals(source))
            throw new IllegalArgumentException();
        return mount.resolve(root.relativize(source));
    }

    static String identity(Path source, long size) throws IOException {
        if (!source.toRealPath().equals(source)) throw new IOException("路径越界");
        var attrs = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return identity(source, size, attrs);
    }

    // 05 stored file key and mtime. New registrations also bind the birth time.
    public static boolean matches(String recorded, String actual) {
        return actual.equals(recorded) || actual.substring(0, actual.lastIndexOf('|')).equals(recorded);
    }

    public static String identity(Path source, long size, BasicFileAttributes attrs) throws IOException {
        if (!attrs.isRegularFile() || size <= 0 || attrs.size() != size || attrs.fileKey() == null)
            throw new IOException("文件身份不符");
        return source + "|" + attrs.fileKey() + "|" + attrs.lastModifiedTime() + "|" + attrs.creationTime();
    }
}
