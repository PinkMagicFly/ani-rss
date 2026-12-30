package ani.rss.notification;

import ani.rss.commons.GsonStatic;
import ani.rss.entity.Ani;
import ani.rss.entity.NotificationConfig;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.enums.ServerChanTypeEnum;
import ani.rss.util.basic.HttpReq;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.util.StrUtil;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;

/**
 * ServerChan
 */
@Slf4j
public class ServerChanNotification implements BaseNotification {
    /**
     * 测试
     *
     * @param notificationConfig     通知配置
     * @param ani                    订阅
     * @param text                   通知内容
     * @param notificationStatusEnum 通知状态
     */
    @Override
    public void test(NotificationConfig notificationConfig, Ani ani, String text, NotificationStatusEnum notificationStatusEnum) {
        if (!Boolean.TRUE.equals(send(notificationConfig, ani, text, notificationStatusEnum)))
            throw new IllegalStateException("Server酱未确认成功");
    }

    private static final String MARKDOWN_STRING = "# <message>\n\n![<image>](<image>)";

    /**
     * 发送通知
     *
     * @param notificationConfig     通知配置
     * @param ani                    订阅
     * @param text                   通知内容
     * @param notificationStatusEnum 通知状态
     * @return 是否成功
     */
    @Override
    public Boolean send(NotificationConfig notificationConfig, Ani ani, String text, NotificationStatusEnum notificationStatusEnum) {
        ServerChanTypeEnum type = notificationConfig.getServerChanType();
        String sendKey = notificationConfig.getServerChanSendKey();
        String apiUrl = notificationConfig.getServerChan3ApiUrl();
        boolean serverChanTitleAction = Boolean.TRUE.equals(notificationConfig.getServerChanTitleAction());

        Boolean flag = checkParam(type, sendKey, apiUrl);
        if (!flag) {
            return false;
        }

        String title = serverChanTitleAction
                ? StrFormatter.format("{}#{}", notificationStatusEnum.getAction(), ani.getTitle())
                : truncateMessage(ani.getTitle(), 15);
        String notificationTemplate = replaceNotificationTemplate(ani, notificationConfig, text, notificationStatusEnum);
        String desp = MARKDOWN_STRING
                .replace("<message>", notificationTemplate.replace("\n", "\n\n"))
                .replace("<image>", StrUtil.nullToEmpty(ani.getImage()));
        Map<String, String> payload = new java.util.LinkedHashMap<>();
        payload.put("title", redact(title));
        payload.put("desp", redact(desp));
        if (type == ServerChanTypeEnum.SERVER_CHAN_3) payload.put("tags", "ani-rss");
        String serverChanUrl = type == ServerChanTypeEnum.SERVER_CHAN_3 ? apiUrl : type.getUrl().replace("<sendKey>", sendKey);
        String body = GsonStatic.toJson(payload);
        return HttpReq.post(serverChanUrl).setFollowRedirects(false)
                .body(body).thenFunction(response -> {
                    if (!response.isOk()) return false;
                    JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject();
                    if (!result.has("code") && !result.has("errno")) return false;
                    if (!validCodes(result)) return false;
                    return !result.has("data") || !result.get("data").isJsonObject()
                            || validCodes(result.getAsJsonObject("data"));
                });
    }

    // Templates may contain cover or subscription URLs with signed query parameters.
    private static String redact(String value) {
        return value.replaceAll("(?i)https?://[^\\s()]+[?][^\\s()]*", "[已隐藏链接]")
                .replaceAll("(?i)(?:token|authorization|api[_-]?key|sign|password)[:=]\\S+", "[已隐藏]");
    }

    private static boolean validCodes(JsonObject obj) {
        return (!obj.has("code") || "0".equals(obj.get("code").toString()))
                && (!obj.has("errno") || "0".equals(obj.get("errno").toString()));
    }

    private static Boolean checkParam(ServerChanTypeEnum type, String sendKey, String apiUrl) {
        if (type == null) return false;
        if (type.equals(ServerChanTypeEnum.SERVER_CHAN)) {
            if (StrUtil.isBlank(sendKey)) {
                log.warn("sendKey 不能为空");
                return false;
            }
        }
        if (type.equals(ServerChanTypeEnum.SERVER_CHAN_3)) {
            if (StrUtil.isBlank(apiUrl)) {
                log.warn("apiUrl 不能为空");
                return false;
            }
        }
        return true;
    }

    private String truncateMessage(String message, int maxLength) {
        if (StrUtil.isBlank(message)) {
            return "";
        }
        if (message.length() > maxLength) {
            return message.substring(0, maxLength - 3) + "...";
        }
        return message;
    }
}
