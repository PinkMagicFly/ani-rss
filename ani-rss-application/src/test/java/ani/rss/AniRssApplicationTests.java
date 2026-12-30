package ani.rss;

import ani.rss.entity.NotificationConfig;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.notification.ServerChanNotification;
import ani.rss.util.other.AniUtil;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AniRssApplicationTests {
    @Test
    void serverChanTemplate() {
        var channel = NotificationConfig.createNotificationConfig().setComment("测试")
                .setNotificationTemplate("${comment} ${action} ${title} ${seasonFormat} ${episodeFormat} ${text}");
        var ani = AniUtil.createAni().setTitle("Orbit").setSeason(2);
        assertEquals("测试 下载完成 Orbit 02 03 S02E03", new ServerChanNotification()
                .replaceNotificationTemplate(ani, channel, "S02E03", NotificationStatusEnum.DOWNLOAD_END));
    }
}
