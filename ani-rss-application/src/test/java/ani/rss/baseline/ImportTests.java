package ani.rss.baseline;

import ani.rss.commons.GsonStatic;
import ani.rss.config.CronConfig;
import ani.rss.controller.AniController;
import ani.rss.controller.ConfigController;
import ani.rss.download.BaseDownload;
import ani.rss.entity.*;
import ani.rss.service.TaskService;
import ani.rss.state.LocalFiles;
import ani.rss.state.DownloadRules;
import ani.rss.util.basic.LogUtil;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.bean.BeanUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Isolated
class ImportTests {
    @Test
    void legacyImportReloadAndScheduledBackupStayLocal(@TempDir Path root) throws Exception {
        Config original = BeanUtil.copyProperties(ConfigUtil.CONFIG, Config.class);
        var originalList = List.copyOf(AniUtil.ANI_LIST);
        BaseDownload originalTool = TorrentUtil.DOWNLOAD;
        TaskService tasks = mock(TaskService.class);
        var controller = new ConfigController(new CronConfig());
        ReflectionTestUtils.setField(controller, "taskService", tasks);
        var file = new MockMultipartFile("file", "backup.zip", "application/zip",
                Files.readAllBytes(LocalServices.FIXTURES.resolve("backup.zip")));
        try (LocalServices local = new LocalServices();
             var paths = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS);
             var logs = mockStatic(LogUtil.class);
             var torrent = mockStatic(TorrentUtil.class, CALLS_REAL_METHODS)) {
            paths.when(ConfigUtil::getConfigDir).thenReturn(root.toFile());
            torrent.when(TorrentUtil::load).thenAnswer(call -> null);
            LocalFiles.live().startup();
            ConfigUtil.load();
            assertEquals(200, controller.importConfig(file).getCode());
            assertEquals(3, AniUtil.ANI_LIST.size());
            var old = copy(AniUtil.ANI_LIST.get(0));
            assertEquals(200, controller.importConfig(file).getCode());
            assertThrows(IllegalArgumentException.class, () -> new AniController().setAni(old));
            assertEquals(3, AniUtil.ANI_LIST.size());
            var current = AniUtil.ANI_LIST.get(0);
            var stale = copy(current);
            var change = new DownloadRules.Change(DownloadRules.Scope.TORRENT, DownloadRules.Action.BAN,
                    null, null, "A".repeat(40), List.of("item"));
            var request = new DownloadRules.Request(current.getId(), current.getFormBatch(), 0L, List.of(change));
            assertEquals(1L, new AniController().downloadRules(request).getData().ruleRevision());
            Global.REQUEST.set(new MockHttpServletRequest());
            var edited = copy(current);
            edited.getTorrentBans().clear();
            assertEquals(200, new AniController().setAni(edited).getCode());
            assertEquals(1, current.getTorrentBans().size());
            assertThrows(IllegalArgumentException.class, () -> new AniController().setAni(stale));
            ConfigUtil.CONFIG.setConfigBackup(true);
            ConfigUtil.sync();
            new CronConfig().backupConfig();
            try (var entries = Files.list(root.resolve("backup"))) {
                var backup = entries.findFirst().orElseThrow();
                var zip = new MockMultipartFile("file", "daily.zip", "application/zip", Files.readAllBytes(backup));
                assertEquals(200, controller.importConfig(zip).getCode());
            }
            assertEquals("a".repeat(40), AniUtil.ANI_LIST.get(0).getTorrentBans().get(0).infoHash());
            assertTrue(local.calls().isEmpty());
            verifyNoInteractions(tasks);
            TaskService.LOOP.set(true);
            assertEquals(200, controller.importConfig(file).getCode());
            var order = inOrder(tasks);
            order.verify(tasks).stop();
            order.verify(tasks).start();
            assertTrue(local.calls().isEmpty());
        } finally {
            TaskService.LOOP.set(false);
            Global.REQUEST.remove();
            BeanUtil.copyProperties(original, ConfigUtil.CONFIG);
            AniUtil.ANI_LIST.clear();
            AniUtil.ANI_LIST.addAll(originalList);
            TorrentUtil.DOWNLOAD = originalTool;
        }
    }

    private Ani copy(Ani ani) {
        return GsonStatic.fromJson(GsonStatic.toJson(ani), Ani.class);
    }
}
