package ani.rss.controller;

import ani.rss.state.DeletionGate;

import ani.rss.state.LocalFiles;
import ani.rss.annotation.Auth;
import ani.rss.commons.FileUtils;
import ani.rss.entity.Ani;
import ani.rss.state.DeliveryJournal;
import ani.rss.state.DownloadJournal;
import ani.rss.entity.web.Result;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import io.swagger.v3.oas.annotations.Operation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

@Slf4j
@RestController
public class TorrentController extends BaseController {

    @Auth
    @Operation(summary = "删除缓存种子")
    @PostMapping("/deleteTorrent")
    public Result<Void> deleteTorrent(@RequestParam("id") String id, @RequestParam("hash") String hash) {
        Optional<Ani> first = AniUtil.ANI_LIST.stream()
                .filter(ani -> id.equals(ani.getId()))
                .findFirst();
        if (first.isEmpty()) {
            return Result.error("此订阅不存在");
        }

        List<String> hashList = StrUtil.split(hash, ",", true, true);
        Ani ani = first.get();
        synchronized (LocalFiles.class) {
            DeletionGate.check(id);
            if (!AniUtil.ANI_LIST.contains(ani)) return Result.error("订阅已变化");
            File torrentDir = TorrentUtil.getTorrentDir(ani);
            File[] files = FileUtils.listFiles(torrentDir);
            for (File file : files) {
                String name = FileUtil.mainName(file);
                if (file.isFile() && (file.getName().endsWith(".torrent") || file.getName().endsWith(".txt"))
                        && hashList.contains(name)) {
                    log.info("删除种子 {}", file);
                    FileUtil.del(file);
                }
            }
        }
        return Result.success("删除完成");
    }

    @Auth
    @PostMapping("/deliveryTasks")
    public Result<List<DeliveryJournal.Row>> deliveryTasks() throws SQLException {
        return Result.success(new DeliveryJournal(DownloadJournal.store()).tasks());
    }

    @Auth
    @PostMapping("/retryUpload")
    public Result<Void> retryUpload(@RequestParam("hash") String hash,
                                    @RequestParam(value="id", required=false) Long id) throws SQLException {
        return resume("retryUpload", hash, id);
    }

    @Auth
    @PostMapping("/continueUpload")
    public Result<Void> continueUpload(@RequestParam("hash") String hash, @RequestParam("id") long id) throws SQLException {
        return resume("continueUpload", hash, id);
    }

    @Auth
    @PostMapping("/resendMessage")
    public Result<Void> resendMessage(@RequestParam(value="hash", required=false) String hash,
                                      @RequestParam("id") long id) throws SQLException {
        return resume("resendMessage", hash, id);
    }

    private Result<Void> resume(String action, String hash, Long id) throws SQLException {
        String owner = ani.rss.entity.Global.REQUEST.get().getHeader("X-Subscription-Id");
        synchronized (LocalFiles.class) {
            var journal = new DeliveryJournal(DownloadJournal.store());
            if (id == null || owner == null || journal.tasks().stream()
                    .noneMatch(row -> row.id() == id && owner.equals(row.subscription())))
                return Result.error("任务已变化，请刷新");
            int count = journal.resume(action, hash, id, System.currentTimeMillis());
            return count == 0 ? Result.error("没有符合条件的任务") : Result.success("已加入队列");
        }
    }
}
