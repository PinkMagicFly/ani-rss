package ani.rss.task;

import ani.rss.service.DeliveryWorker;
import ani.rss.service.SeedingManager;
import ani.rss.state.DeliveryJournal;
import ani.rss.state.DownloadJournal;
import ani.rss.state.StateStore.Kind;
import cn.hutool.core.thread.ThreadUtil;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent loops, stopped and drained by TaskService before an import. */
@Slf4j
public final class DeliveryTask implements BaseTask {
    private final Kind kind;
    private long nextCheck;

    public DeliveryTask(Kind kind) { this.kind = kind; }

    @Override
    public void accept(AtomicBoolean loop) {
        try {
            var journal = new DeliveryJournal(DownloadJournal.store());
            if (kind == Kind.COPY && System.currentTimeMillis() >= nextCheck) {
                nextCheck = System.currentTimeMillis() + 60_000;
                new SeedingManager(journal.store(), Clock.systemUTC()).recover();
            }
            if (new DeliveryWorker(journal, Clock.systemUTC(), 15_000).runOne(kind)) return;
        } catch (Exception e) {
            log.warn("{} 处理失败 {}", kind, e.getClass().getSimpleName());
        }
        ThreadUtil.sleep(2000);
    }
}
