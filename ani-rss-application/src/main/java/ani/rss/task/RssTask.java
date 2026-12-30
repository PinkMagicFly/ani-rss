package ani.rss.task;

import ani.rss.entity.Config;
import ani.rss.service.DownloadService;
import ani.rss.service.RssSchedule;
import ani.rss.service.RssSchedule.Request;
import ani.rss.state.Activity;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.extra.spring.SpringUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

@Slf4j
@Component
public class RssTask implements BaseTask {
    private static final Object SLEEP_MONITOR = new Object();
    private static long generation;

    private static List<Request> requests(boolean manual) {
        return AniUtil.ANI_LIST.stream().filter(a -> Boolean.TRUE.equals(a.getEnable()))
                .map(a -> new Request(a, manual)).toList();
    }

    public static void submit(DownloadService downloads, Request request) {
        submit(downloads, List.of(request));
    }

    public static void refreshAll(DownloadService downloads) {
        submit(downloads, requests(true));
    }

    private static void submit(DownloadService downloads, List<Request> requests) {
        Activity.submit(() -> {
            try {
                runChecks(downloads, requests, new AtomicBoolean(true));
            } finally {
                wakeUp();
            }
        });
    }

    public static void download(AtomicBoolean loop) {
        runChecks(SpringUtil.getBean(DownloadService.class), requests(false), loop);
    }

    private static void runChecks(DownloadService downloads, List<Request> requests, AtomicBoolean loop) {
        // Empty/failed feeds need no qB connection. Share one login within a scan.
        BooleanSupplier login = new BooleanSupplier() {
            private Boolean available;
            public boolean getAsBoolean() {
                if (available == null) available = TorrentUtil.login();
                return available;
            }
        };
        for (Request request : requests) {
            if (!loop.get()) return;
            try {
                var result = downloads.downloadAni(request, login);
                if (!result.sources().isEmpty() && requests.size() > 1) ThreadUtil.sleep(500);
            } catch (RuntimeException failure) {
                log.error("RSS 检查或保存失败 {}", failure.getClass().getSimpleName());
            }
        }
    }

    public static void wakeUp() {
        synchronized (SLEEP_MONITOR) {
            generation++;
            SLEEP_MONITOR.notifyAll();
        }
    }

    @Override
    public void accept(AtomicBoolean loop) {
        long before;
        synchronized (SLEEP_MONITOR) {
            before = generation;
        }
        Config config = ConfigUtil.CONFIG;
        long delay = RssSchedule.interval(config);
        try {
            if (Boolean.TRUE.equals(config.getRss())) {
                download(loop);
                delay = getLoopSleepMillis(config, System.currentTimeMillis());
            }
        } catch (RuntimeException failure) {
            log.error("RSS 调度异常 {}", failure.getClass().getSimpleName());
        }
        synchronized (SLEEP_MONITOR) {
            if (!loop.get() || generation != before) return;
            try {
                SLEEP_MONITOR.wait(delay);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static long getLoopSleepMillis(Config config, long now) {
        synchronized (AniUtil.class) {
            long next = AniUtil.ANI_LIST.stream().mapToLong(ani -> RssSchedule.delay(ani, config, now))
                    .min().orElse(Long.MAX_VALUE);
            return Math.max(1_000L, Math.min(RssSchedule.interval(config), next));
        }
    }
}
