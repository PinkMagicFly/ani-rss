package ani.rss.task;

import ani.rss.commons.FileUtils;
import ani.rss.download.QbSnapshot;
import ani.rss.entity.Ani;
import ani.rss.service.DownloadCompletion;
import ani.rss.service.DownloadService;
import ani.rss.state.*;
import ani.rss.state.CleanupJournal.FileRow;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.thread.ThreadUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributeView;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import static ani.rss.util.other.ConfigUtil.CONFIG;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Slf4j
@Component
public class FileCleanupTask implements BaseTask {
    private static final long PERIOD = 300_000;
    private final DownloadService downloads;

    public FileCleanupTask(DownloadService downloads) { this.downloads = downloads; }

    @Override
    public void accept(AtomicBoolean loop) {
        try {
            run(new CleanupJournal(DownloadJournal.store()), Clock.systemUTC(), loop);
        } catch (Exception e) {
            log.warn("清理暂停，无法核对本地记录 {}", e.getClass().getSimpleName());
        }
        ThreadUtil.sleep(PERIOD);
    }

    public void run(CleanupJournal journal, Clock clock, AtomicBoolean loop) throws SQLException {
        long now = clock.millis();
        long epoch = DeletionGate.generation();
        var files = journal.due(now);
        if (files.isEmpty()) return;
        Boolean loggedIn = null;
        for (FileRow row : files) {
            if (!loop.get()) return;
            try (var lease = DeletionGate.enter(row.subscription())) {
                if (lease == null || epoch != DeletionGate.generation()) continue;
                Path source = path(row);
                if (row.interrupted() && !check(source, row, false)) {
                    finish(journal, row, clock, false);
                    continue;
                }
                if (!allowed(row, source, now) || !journal.eligible(row, now)) {
                    journal.defer(row, "开关、保留期、回执或引用条件未满足", now + PERIOD);
                    continue;
                }
                if (loggedIn == null) loggedIn = TorrentUtil.login();
                String host = CONFIG.getDownloadToolHost();
                if (!loggedIn || QbSnapshot.read(CONFIG).referenced(row.hash(), source, CONFIG)) {
                    journal.defer(row, "qB 占用或无法确认", now + PERIOD);
                    continue;
                }
                synchronized (AniUtil.class) {
                    synchronized (LocalFiles.class) {
                        if (!loop.get()) return;
                        if (!Objects.equals(host, CONFIG.getDownloadToolHost()) || !allowed(row, source, now)
                                || !journal.eligible(row, now)) {
                            journal.defer(row, "清理条件已更改", now + PERIOD);
                            continue;
                        }
                        if (!check(source, row, false)) throw new Changed();
                        finish(journal, row, clock, true);
                    }
                }
            } catch (Changed ex) {
                journal.defer(row, "路径或文件身份变化，请人工核对", 0);
            } catch (IOException | RuntimeException ex) {
                journal.defer(row, "文件或 qB 核对失败 " + ex.getClass().getSimpleName(), now + PERIOD);
            }
        }
    }

    private void finish(CleanupJournal journal, FileRow row, Clock clock, boolean remove) throws SQLException, IOException {
        var store = journal.store();
        var claim = store.claim(row.cleanup(), clock.millis(), 60_000).orElse(null);
        if (claim == null || !store.intent(claim, clock.millis())) return;
        if (remove && !check(path(row), row, true)) throw new Changed();
        if (!store.complete(claim, remove ? "DELETED" : "ALREADY_ABSENT", clock.millis(), null))
            throw new SQLException("清理回执写回失败");
    }

    private Path path(FileRow row) throws Changed {
        Path root = Path.of(row.directory());
        Path relative = Path.of(row.relative());
        Path source = root.resolve(relative);
        if (!root.isAbsolute() || root.getNameCount() == 0 || relative.isAbsolute() || !source.startsWith(root)
                || row.relative().contains("\\") || row.relative().contains(":") || !relative.toString().equals(row.relative())
                || !source.normalize().equals(source) || !source.toString().equals(row.source())
                || !(row.role().equals("VIDEO") && FileUtils.isVideoFormat(row.relative())
                  || row.role().equals("SUBTITLE") && FileUtils.isSubtitleFormat(row.relative()))) throw new Changed();
        return source;
    }

    private boolean allowed(FileRow row, Path source, long now) {
        Ani ani = downloads.findAniRefById(row.subscription()).orElse(null);
        var channel = DownloadCompletion.uploadConfig();
        if (ani == null || channel == null || !Boolean.TRUE.equals(ani.getUpload())
                || !Boolean.TRUE.equals(ani.getAutoDeleteLocalFilesEnable()) || ani.getSeason() != row.season()
                || !Objects.equals(ani.getOva(), "OVA".equals(row.type()))
                || !downloads.getDownloadPath(ani, CONFIG, true).equals(row.directory())
                || !"qBittorrent".equals(CONFIG.getDownloadToolType())) return false;
        DownloadCompletion.map(channel, source);
        Integer hours = ani.getAutoDeleteLocalFilesHours();
        return hours != null && hours > 0 && row.earliest() != null
                && now >= row.earliest() + Math.max(0L, hours - 2L) * 3_600_000L;
    }

    private static class Changed extends IOException {}

    /** Traverse from the filesystem root using open directory handles, never following symlinks. */
    private boolean check(Path source, FileRow row, boolean remove) throws IOException {
        try (var root = Files.newDirectoryStream(source.getRoot())) {
            if (!(root instanceof SecureDirectoryStream<Path> secure)) throw new IOException("缺少安全目录支持");
            return check(secure, source, 0, row, remove);
        }
    }

    private boolean check(SecureDirectoryStream<Path> dir, Path source, int depth, FileRow row, boolean remove)
            throws IOException {
        Path name = source.getName(depth);
        var view = dir.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS);
        try {
            var attrs = view.readAttributes();
            if (depth + 1 < source.getNameCount()) {
                if (!attrs.isDirectory()) throw new Changed();
                try (var child = dir.newDirectoryStream(name, NOFOLLOW_LINKS)) {
                    return check(child, source, depth + 1, row, remove);
                }
            }
            if (!attrs.isRegularFile() || attrs.size() != row.size()
                    || !DownloadCompletion.matches(row.identity(), DownloadCompletion.identity(source, row.size(), attrs)))
                throw new Changed();
            if (remove) dir.deleteFile(name);
            return true;
        } catch (NoSuchFileException e) {
            if (depth + 1 == source.getNameCount()) return false;
            throw e;
        }
    }
}
