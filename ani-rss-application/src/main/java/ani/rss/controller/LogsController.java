package ani.rss.controller;

import ani.rss.annotation.Auth;
import ani.rss.entity.Global;
import ani.rss.state.DeliveryJournal;
import ani.rss.state.DownloadJournal;
import ani.rss.entity.Log;
import ani.rss.entity.web.Header;
import ani.rss.entity.web.Result;
import ani.rss.util.basic.LogUtil;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.util.StrUtil;
import cn.hutool.core.util.ZipUtil;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletResponse;
import lombok.Cleanup;
import lombok.Synchronized;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@RestController
public class LogsController extends BaseController {
    List<Log> LOG_LIST = LogUtil.LOG_LIST;

    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)https?://|magnet:|[?&]\\w+=|authorization|password|passwd|cookie|secret|token|sendkey|api[-_ ]?key"
                    + "|signature|sign\\s*[=:]|bearer |密钥|密码|令牌|响应|response|body\\s*[=:]|[{}<>]|\\[\\s*[\"\\[]|[\\r\\n]");

    public static String displayMessage(String message) {
        var match = SENSITIVE.matcher(message);
        if (!match.find()) return message;
        int header = message.indexOf(" - ");
        return (header >= 0 && header < match.start() ? message.substring(0, header + 3) : "") + "[敏感内容或响应已隐藏]";
    }

    @Auth
    @Operation(summary = "日志")
    @PostMapping("/logs")
    public Result<List<Log>> logs(@RequestParam(value = "taskId", required = false) Long taskId) throws SQLException {
        List<Log> logs = new ArrayList<>();
        if (taskId != null) {
            for (var event : new DeliveryJournal(DownloadJournal.store()).transitions(taskId)) {
                logs.add(new Log().setLevel("INFO").setLoggerName(event.kind())
                        .setMessage(Instant.ofEpochMilli(event.at()) + " #" + taskId + " " + event.kind() + " " + event.status()));
            }
        } else {
            synchronized (LOG_LIST) {
                for (Log log : LOG_LIST) logs.add(new Log().setLevel(log.getLevel())
                        .setLoggerName(log.getLoggerName()).setMessage(displayMessage(log.getMessage())));
            }
        }
        return Result.success(logs);
    }

    @Auth
    @Operation(summary = "清理日志")
    @PostMapping("/clearLogs")
    @Synchronized("LOG_LIST")
    public Result<Void> clearLogs() {
        LOG_LIST.clear();
        log.info("清理日志");
        return Result.success();
    }

    @Auth
    @Operation(summary = "下载日志")
    @GetMapping("/downloadLogs")
    public void downloadLogs() throws IOException {
        File configDir = ConfigUtil.getConfigDir();
        String logsPath = configDir + "/logs";

        String filename = "logs.zip";

        String contentType = getContentType(filename);

        HttpServletResponse response = Global.RESPONSE.get();

        response.setContentType(contentType);
        response.setHeader(Header.CONTENT_DISPOSITION, StrFormatter.format("inline; filename=\"{}\"", filename));

        @Cleanup
        OutputStream outputStream = response.getOutputStream();

        ZipUtil.zip(outputStream, StandardCharsets.UTF_8, false, name -> {
            if (FileUtil.isDirectory(name)) {
                return true;
            }
            String extName = FileUtil.extName(name);
            if (StrUtil.isBlank(extName)) {
                return false;
            }
            return extName.equals("log");
        }, new File(logsPath));
    }
}
