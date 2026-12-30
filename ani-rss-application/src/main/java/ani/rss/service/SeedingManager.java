package ani.rss.service;

import ani.rss.state.DeletionGate;

import ani.rss.download.QbSnapshot;
import ani.rss.download.qBittorrent;
import ani.rss.state.SeedingJournal;
import ani.rss.state.SeedingJournal.*;
import ani.rss.state.StateStore;
import ani.rss.util.other.TorrentUtil;
import lombok.extern.slf4j.Slf4j;

import java.sql.SQLException;
import java.time.Clock;
import java.util.UUID;

import static ani.rss.state.SeedingJournal.Phase.*;
import static ani.rss.util.other.ConfigUtil.CONFIG;

/** Called by the single COPY loop, including its idle ticks, and before starting it. */
@Slf4j
public final class SeedingManager {
    private final SeedingJournal journal;
    private final Clock clock;

    public SeedingManager(StateStore store, Clock clock) {
        this.journal = new SeedingJournal(store);
        this.clock = clock;
    }

    public void beforeSubmit(long copy) throws SQLException {
        for (Entry entry : journal.entries(copy)) {
            if (entry.pause() != null || !(TorrentUtil.DOWNLOAD instanceof qBittorrent qb)) continue;
            try {
                var torrent = QbSnapshot.read(CONFIG).torrents().get(entry.hash());
                if (torrent == null || !torrent.seeding() || torrent.added() <= 0
                        || !torrent.directory().toString().equals(entry.directory())
                        || torrent.tags().stream().anyMatch(t -> t.startsWith("ani-copy-"))) continue;
                String tag = "ani-copy-" + UUID.randomUUID();
                long now = clock.millis();
                var intent = new Pause(STOPPING, tag, torrent.added(), now, "上传文件", entry.users());
                journal.record(entry, intent, torrent.state(), now);
                if (!qb.addTags(torrent.info(), tag)) continue;
                var check = QbSnapshot.read(CONFIG).torrents().get(entry.hash());
                if (!matches(entry, intent, check) || !check.seeding() || !qb.pause(check.info())) continue;
                // qB can acknowledge stop before its inventory reflects the transition.
                // Never infer ownership after a lost response or a restart.
                for (int delay : new int[]{0, 100, 200, 400, 800}) {
                    if (delay > 0) Thread.sleep(delay);
                    var stopped = QbSnapshot.read(CONFIG).torrents().get(entry.hash());
                    if (!matches(entry, intent, stopped)) break;
                    if (stopped.paused()) {
                        journal.record(entry, new Pause(OWNED, tag, torrent.added(), now, "上传文件", entry.users()), null, now);
                        break;
                    }
                    if (!stopped.seeding()) break;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("暂停状态核对被中断", interrupted);
            } catch (RuntimeException ex) {
                log.warn("下载 {} 无法确认暂停状态，请核对 qB", entry.id());
            }
        }
    }

    private boolean matches(Entry e, Pause p, QbSnapshot.Torrent t) {
        return t != null && t.added() == p.added() && t.directory().toString().equals(e.directory())
                && t.tags().contains(p.tag());
    }

    private void change(Entry e, Phase phase, String reason) throws SQLException {
        Pause p = e.pause();
        journal.record(e, new Pause(phase, p.tag(), p.added(), p.since(), reason, e.users()), null, clock.millis());
        if (phase == REVIEW) log.warn("下载 {} 做种需人工核对，{}", e.id(), reason);
    }

    public void recover() throws SQLException { recover(null); }

    public void recover(Long copy) throws SQLException {
        long epoch = DeletionGate.generation();
        for (Entry entry : journal.entries(copy)) try (var lease = DeletionGate.enter(entry.hash())) {
            if (lease == null || epoch != DeletionGate.generation()) continue;
            Pause pause = entry.pause();
            if (pause == null || pause.phase() == RELEASED || pause.phase() == REVIEW) continue;
            if (pause.phase() != OWNED) {
                change(entry, REVIEW, "暂停或恢复请求结果未知");
                continue;
            }
            if (pause.users() != entry.users()) change(entry, OWNED, "上传文件");
            if (!(TorrentUtil.DOWNLOAD instanceof qBittorrent qb)) continue;
            try {
                var torrent = QbSnapshot.read(CONFIG).torrents().get(entry.hash());
                if (!matches(entry, pause, torrent) || !torrent.paused()) {
                    change(entry, REVIEW, "qB 归属或暂停状态已改变");
                    continue;
                }
                boolean timeout = clock.millis() - pause.since() >= 3_600_000;
                if (entry.users() > 0 && !timeout) continue;
                String reason = timeout ? "暂停已达一小时上限" : "关联上传结束";
                if (timeout) log.warn("下载 {} 暂停超时，恢复做种", entry.id());
                change(entry, STARTING, reason);
                if (!qb.resume(torrent.info())) {
                    change(entry, REVIEW, "恢复做种失败");
                    continue;
                }
                change(entry, RELEASED, reason);
                qb.removeTags(torrent.info(), pause.tag());
            } catch (RuntimeException ex) {
                log.warn("下载 {} 无法核对做种，请检查 qB", entry.id());
            }
        }
    }
}
