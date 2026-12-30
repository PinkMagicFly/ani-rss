package ani.rss.state;

import ani.rss.service.TaskService;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.thread.ThreadUtil;

import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Stop producers before draining the old generation, including queued child jobs. */
public final class Activity implements LocalFiles.Runtime {
    private static final ReentrantReadWriteLock REQUESTS = new ReentrantReadWriteLock(true);
    private static int pending;
    private static volatile boolean halted;
    private final TaskService tasks;
    private boolean running;

    public Activity(TaskService tasks) {
        this.tasks = tasks;
    }

    public static void enter() {
        REQUESTS.readLock().lock();
        if (halted) {
            leave();
            throw new IllegalStateException("切换未恢复，暂停访问，请重启后恢复整批数据");
        }
    }
    public static void leave() { REQUESTS.readLock().unlock(); }

    public static void submit(Runnable task) {
        submit(ThreadUtil::execute, task);
    }

    public static void submit(Executor executor, Runnable task) {
        synchronized (Activity.class) { pending++; }
        try {
            executor.execute(() -> {
                try { task.run(); }
                finally { finished(); }
            });
        } catch (RuntimeException e) {
            finished();
            throw e;
        }
    }

    private static synchronized void finished() {
        pending--;
        Activity.class.notifyAll();
    }

    private static synchronized void drain() {
        while (pending != 0) {
            try {
                Activity.class.wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待旧任务结束时被中断");
            }
        }
    }

    @Override
    public void pause() {
        if (REQUESTS.getReadHoldCount() != 0) throw new IllegalStateException("导入路径不正确");
        REQUESTS.writeLock().lock();
        running = TaskService.LOOP.get();
        try {
            if (running) tasks.stop();
            drain();
        } catch (RuntimeException e) {
            resume();
            throw e;
        }
    }

    @Override
    public void reload() throws Exception {
        ConfigUtil.load();
    }

    @Override
    public void halt() {
        halted = true;
        REQUESTS.writeLock().unlock();
    }

    @Override
    public void resume() {
        try {
            if (running) tasks.start();
        } finally {
            REQUESTS.writeLock().unlock();
        }
    }
}
