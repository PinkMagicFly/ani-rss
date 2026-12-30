package ani.rss.task;

import ani.rss.state.DeletionGate;

import ani.rss.commons.ExceptionUtils;
import ani.rss.entity.Config;
import ani.rss.entity.TorrentsInfo;
import ani.rss.service.DownloadService;
import ani.rss.state.DownloadJournal;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.thread.ThreadUtil;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 重命名
 */
@Slf4j
@Component
public class RenameTask implements BaseTask {
    @Resource
    private DownloadService downloadService;

    public void recover() {
        if (!TorrentUtil.login()) return;
        long epoch = DeletionGate.generation();
        var torrents = TorrentUtil.getTorrentsInfos();
        reconcile(torrents);
        for (var info : torrents) try (var lease = DeletionGate.enter(info.getHash())) {
            if (lease != null && epoch == DeletionGate.generation()) downloadService.dispatchNotification(info);
        }
    }

    private void reconcile(List<TorrentsInfo> torrents) {
        for (var ani : List.copyOf(AniUtil.ANI_LIST)) {
            try (var lease = DeletionGate.enter(ani.getId())) {
                if (lease == null || !AniUtil.ANI_LIST.contains(ani)) continue;
                DownloadJournal.reconcile(ani, torrents);
            } catch (RuntimeException e) {
                log.warn("订阅 {} 核对失败，保留待确认状态", ani.getId());
            }
        }
    }

    @Override
    public void accept(AtomicBoolean loop) {
        Config config = ConfigUtil.CONFIG;
        int renameSleepSeconds = config.getRenameSleepSeconds();

        if (!TorrentUtil.login()) {
            ThreadUtil.sleep(renameSleepSeconds * 1000L);
            return;
        }
        try {
            long epoch = DeletionGate.generation();
            List<TorrentsInfo> torrentsInfos = TorrentUtil.getTorrentsInfos();
            reconcile(torrentsInfos);
            for (TorrentsInfo torrentsInfo : torrentsInfos) {
                if (!loop.get()) {
                    return;
                }
                try (var lease = DeletionGate.enter(torrentsInfo.getHash())) {
                    if (lease == null || epoch != DeletionGate.generation()) continue;
                    TorrentUtil.rename(torrentsInfo);
                    downloadService.dispatchNotification(torrentsInfo);
                } catch (Exception e) {
                    log.error(e.getMessage(), e);
                }
            }
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            log.error(message, e);
        }
        ThreadUtil.sleep(renameSleepSeconds * 1000L);
    }
}
