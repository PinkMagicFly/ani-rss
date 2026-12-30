package ani.rss.controller;

import ani.rss.annotation.Auth;
import ani.rss.config.RecoveryMode;
import ani.rss.entity.web.Result;
import ani.rss.state.CleanupJournal;
import ani.rss.state.DownloadJournal;
import org.springframework.web.bind.annotation.*;

import java.sql.SQLException;
import java.util.List;

@RestController
public class RecoveryController extends BaseController {
    @Auth
    @PostMapping("/recoveryMode")
    public Result<RecoveryMode> recoveryMode() {
        return Result.success(RecoveryMode.current());
    }

    @Auth
    @PostMapping("/recoveryFiles")
    public Result<List<CleanupJournal.FileRow>> recoveryFiles() throws SQLException {
        return Result.success(new CleanupJournal(DownloadJournal.store()).files());
    }

    @Auth
    @PostMapping("/recoveryHistory")
    public Result<List<CleanupJournal.Tag>> recoveryHistory() throws SQLException {
        return Result.success(new CleanupJournal(DownloadJournal.store()).history());
    }

    @Auth
    @PostMapping("/recoveryDecision")
    public Result<CleanupJournal.FileRow> recoveryDecision(@RequestBody CleanupJournal.Decision decision) throws SQLException {
        var row = new CleanupJournal(DownloadJournal.store()).decide(decision, System.currentTimeMillis());
        return Result.success(row).setMessage(row.earliest() == null || "UNKNOWN".equals(row.status())
                ? "当前保留，尚无清理计划" : "最早清理时间 " + java.time.Instant.ofEpochMilli(row.earliest()));
    }
}
