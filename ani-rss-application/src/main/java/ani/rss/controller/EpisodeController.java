package ani.rss.controller;

import ani.rss.annotation.Auth;
import ani.rss.entity.web.Result;
import ani.rss.service.DownloadService;
import ani.rss.service.EpisodePlan;
import org.springframework.web.bind.annotation.*;

import java.sql.SQLException;

@RestController
public class EpisodeController extends BaseController {
    private final DownloadService downloads;

    public EpisodeController(DownloadService downloads) { this.downloads = downloads; }

    @Auth
    @PostMapping("/episodeProgress")
    public Result<EpisodePlan.View> episodeProgress(@RequestBody DownloadService.Operation op) throws SQLException {
        if (!"PREVIEW".equals(op.action())) throw new IllegalArgumentException("仅允许预览");
        return Result.success(downloads.progress(op));
    }

    @Auth
    @PostMapping("/episodeAction")
    public Result<EpisodePlan.View> episodeAction(@RequestBody DownloadService.Operation op) throws SQLException {
        return Result.success(downloads.progress(op));
    }
}
