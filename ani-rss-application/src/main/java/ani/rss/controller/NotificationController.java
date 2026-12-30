package ani.rss.controller;

import ani.rss.annotation.Auth;
import ani.rss.entity.Ani;
import ani.rss.entity.NotificationConfig;
import ani.rss.entity.UploadConfig;
import ani.rss.entity.web.Result;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.notification.ServerChanNotification;
import ani.rss.service.OpenListClient;
import ani.rss.util.other.AniUtil;
import com.google.gson.JsonObject;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static ani.rss.commons.GsonStatic.GSON;

@RestController
public class NotificationController extends BaseController {

    @Auth
    @Operation(summary = "测试通知")
    @PostMapping("/testNotification")
    public Result<Void> testNotification(@RequestBody JsonObject body) {
        String type = body.has("notificationType") && body.get("notificationType").isJsonPrimitive()
                ? body.get("notificationType").getAsString() : "";
        if ("OPEN_LIST_UPLOAD".equals(type)) {
            try {
                new OpenListClient(GSON.fromJson(body, UploadConfig.class), 10000);
                return Result.success("本机地址和密钥格式检查通过，未发起复制");
            } catch (IllegalArgumentException e) {
                return Result.error(e.getMessage());
            }
        }
        if (!"SERVER_CHAN".equals(type)) return Result.error("仅支持 Server酱");
        NotificationConfig notificationConfig = GSON.fromJson(body, NotificationConfig.class);
        Ani ani = AniUtil.createAni().setSeason(1).setTitle("ani-rss 测试").setJpTitle("テスト")
                .setTmdb(null).setBgmUrl("").setCurrentEpisodeNumber(6)
                .setTotalEpisodeNumber(12).setSubgroup("测试字幕组");
        try {
            new ServerChanNotification().test(notificationConfig, ani, "test", NotificationStatusEnum.DOWNLOAD_START);
            return Result.success();
        } catch (Exception e) {
            return Result.error("通知测试失败");
        }
    }

    @Auth
    @Operation(summary = "新的通知")
    @PostMapping("/newNotification")
    public Result<NotificationConfig> newNotification() {
        NotificationConfig notificationConfig = NotificationConfig.createNotificationConfig();
        return Result.success(notificationConfig);
    }
}
