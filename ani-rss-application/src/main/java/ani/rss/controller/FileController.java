package ani.rss.controller;

import ani.rss.annotation.Auth;
import ani.rss.auth.enums.AuthType;
import ani.rss.commons.ExceptionUtils;
import ani.rss.entity.Global;
import ani.rss.entity.web.Header;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.codec.Base64;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.IoUtil;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.util.StrUtil;
import cn.hutool.core.util.URLUtil;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpRange;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.io.InputStream;

@Slf4j
@RestController
public class FileController extends BaseController {

    @Auth(type = {AuthType.IP_WHITE_LIST, AuthType.HEADER, AuthType.FORM, AuthType.API_KEY, AuthType.PLAYBACK})
    @Operation(summary = "获取文件")
    @GetMapping("/file")
    public void file(@RequestParam("filename") String filename) {
        if (Base64.isBase64(filename)) {
            filename = filename.replace(" ", "+");
            filename = Base64.decodeStr(filename);
        }

        doFile(filename);
    }

    /**
     * 处理文件
     *
     * @param filename 文件名
     */
    private void doFile(String filename) {
        HttpServletRequest request = Global.REQUEST.get();
        HttpServletResponse response = Global.RESPONSE.get();

        File file = new File(filename);
        if (!file.exists()) {
            File configDir = ConfigUtil.getConfigDir();
            file = new File(configDir + "/files/" + filename);
            if (!file.exists()) {
                writeNotFound();
                return;
            }
        }

        boolean hasRange = false;
        long fileLength = file.length();
        long start = 0;
        long end = fileLength - 1;

        String contentType = getContentType(file.getName());

        response.setHeader(Header.CONTENT_DISPOSITION, StrFormatter.format("inline; filename=\"{}\"", URLUtil.encode(file.getName())));
        if (contentType.startsWith("video/")) {
            response.setContentType(contentType);
            response.setHeader(Header.ACCEPT_RANGES, "bytes");
            String rangeHeader = request.getHeader("Range");
            // Ignore multipart requests and serve the full representation.
            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && !rangeHeader.contains(",")) {
                try {
                    var ranges = HttpRange.parseRanges(rangeHeader);
                    if (ranges.size() != 1) throw new IllegalArgumentException();
                    var range = ranges.get(0);
                    start = range.getRangeStart(fileLength);
                    end = range.getRangeEnd(fileLength);
                    if (start < 0 || start >= fileLength || end < start) throw new IllegalArgumentException();
                } catch (IllegalArgumentException invalid) {
                    response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                    response.setHeader(Header.CONTENT_RANGE, "bytes */" + fileLength);
                    response.setContentLengthLong(0);
                    return;
                }
                response.setHeader(Header.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + fileLength);
                hasRange = true;
            }
        } else {
            long maxAge = 0;

            // 小于或者等于 3M 缓存
            if (fileLength <= 1024 * 1024 * 3) {
                // 30 天
                maxAge = 86400 * 30;
            }

            setCacheControl(response, maxAge);
            response.setContentType(contentType);
        }

        try (InputStream input = FileUtil.getInputStream(file)) {
            long length = end - start + 1;
            if (hasRange) {
                input.skipNBytes(start);
                response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            }
            response.setContentLengthLong(length);
            if (length > 0) IoUtil.copy(input, response.getOutputStream(), 40960, length, null);
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            log.debug(message, e);
        }
    }
}
