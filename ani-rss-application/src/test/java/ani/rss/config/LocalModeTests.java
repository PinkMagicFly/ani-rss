package ani.rss.config;

import ani.rss.controller.RecoveryController;
import ani.rss.entity.Config;
import ani.rss.service.TaskService;
import ani.rss.util.basic.LogUtil;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.bean.BeanUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Isolated
class LocalModeTests {
    @Test void legacyStartupAndRestartNeverStartProducers(@TempDir Path root) throws Exception {
        var original = BeanUtil.copyProperties(ConfigUtil.CONFIG, Config.class);
        var subscriptions = List.copyOf(AniUtil.ANI_LIST);
        var mode = RecoveryMode.current();
        Files.writeString(root.resolve("recovery.mode"), "LOCAL");
        for (String name : List.of("config.v2.json", "ani.v2.json"))
            Files.copy(Path.of("src/test/resources/v18", name), root.resolve(name));
        var runner = new Runner();
        ReflectionTestUtils.setField(runner, "taskService", new TaskService());
        try (var config = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS);
             var logs = mockStatic(LogUtil.class);
             var qb = mockStatic(TorrentUtil.class)) {
            config.when(ConfigUtil::getConfigDir).thenReturn(root.toFile());
            for (int i = 0; i < 2; i++) {
                runner.initialize();
                assertEquals(RecoveryMode.LOCAL, new RecoveryController().recoveryMode().getData());
                assertEquals(3, AniUtil.ANI_LIST.size());
                assertFalse(TaskService.LOOP.get());
                assertTrue(TaskService.THREADS.isEmpty());
                var cron = new CronConfig();
                cron.scheduledBackup();
                cron.autoTrackersUpdate();
                cron.autoUpdate();
            }
            qb.verify(TorrentUtil::login, never());
            config.verify(ConfigUtil::backup, never());
        } finally {
            RecoveryMode.setCurrent(mode);
            BeanUtil.copyProperties(original, ConfigUtil.CONFIG);
            AniUtil.ANI_LIST.clear();
            AniUtil.ANI_LIST.addAll(subscriptions);
        }
    }
}
