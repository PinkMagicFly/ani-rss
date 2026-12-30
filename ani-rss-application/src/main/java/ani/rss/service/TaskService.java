package ani.rss.service;

import ani.rss.task.BaseTask;
import ani.rss.task.FileCleanupTask;
import ani.rss.config.RecoveryMode;
import ani.rss.state.DownloadJournal;
import ani.rss.state.CleanupJournal;
import ani.rss.task.DeliveryTask;
import ani.rss.state.StateStore.Kind;
import ani.rss.task.BgmTask;
import ani.rss.task.RenameTask;
import ani.rss.task.RssTask;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.extra.spring.SpringUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Vector;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Service
public class TaskService {
    public static final AtomicBoolean LOOP = new AtomicBoolean(false);
    public static final List<Thread> THREADS = new Vector<>();

    public synchronized void stop() {
        LOOP.set(false);
        for (Thread thread : THREADS) {
            try {
                // 等待现有任务结束
                while (thread.isAlive()) {
                    thread.interrupt();
                    ThreadUtil.sleep(100);
                }
                thread.join();
            } catch (Exception e) {
                log.error(e.getMessage(), e);
            }
        }
        THREADS.clear();
    }

    public synchronized void restart() {
        stop();
        start();
    }

    public synchronized void start() {
        start(RecoveryMode.current());
    }

    public synchronized void start(RecoveryMode mode) {
        if (mode == RecoveryMode.LOCAL || mode == RecoveryMode.BOOTING) return;
        if (LOOP.get() && !THREADS.isEmpty()) {
            log.warn("任务已经在运行中");
            return;
        }
        // No cleanup thread exists while reconciling this generation.
        SpringUtil.getBean(RenameTask.class).recover();
        try {
            new CleanupJournal(DownloadJournal.store()).restore();
            new SeedingManager(DownloadJournal.store(), Clock.systemUTC()).recover();
        } catch (SQLException e) {
            throw new IllegalStateException("状态库恢复失败，调度已停止", e);
        }
        List<Class<? extends BaseTask>> classList = switch (mode) {
            case NORMAL -> List.of(RenameTask.class, RssTask.class, BgmTask.class, FileCleanupTask.class);
            case MANUAL -> List.of(RenameTask.class);
            default -> List.of();
        };
        LOOP.set(true);

        for (Kind kind : List.of(Kind.COPY, Kind.MESSAGE)) {
            DeliveryTask task = new DeliveryTask(kind);
            THREADS.add(new Thread(() -> task.run(kind.name(), LOOP)));
        }
        for (Class<? extends BaseTask> aClass : classList) {
            BaseTask task = SpringUtil.getBean(aClass);
            String name = aClass.getSimpleName();
            THREADS.add(new Thread(() -> task.run(name, LOOP)));
        }
        for (Thread thread : THREADS) {
            thread.start();
        }
    }
}
