package ani.rss.config;

import ani.rss.download.qBittorrent;
import ani.rss.entity.Config;
import ani.rss.entity.web.ContentType;
import ani.rss.entity.web.Header;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.StrUtil;
import cn.hutool.extra.spring.SpringUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
public class CronConfig {
    @Scheduled(cron = "0 0 0 * * *")
    public void scheduledBackup() {
        if (RecoveryMode.current() == RecoveryMode.NORMAL) backupConfig();
    }

    public void backupConfig() {
        ConfigUtil.backup();
    }

    @Scheduled(cron = "0 0 1 * * *")
    public void autoTrackersUpdate() {
        if (RecoveryMode.current() != RecoveryMode.NORMAL) return;
        Config config = ConfigUtil.CONFIG;
        Boolean autoTrackersUpdate = config.getAutoTrackersUpdate();
        if (!autoTrackersUpdate || !"qBittorrent".equals(config.getDownloadToolType())) {
            // 未开启自动更新  Trackers
            return;
        }
        log.info("定时任务 开始更新 Trackers");
        try {
            updateTrackers(config);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
        }
    }

    public void updateTrackers(Config config) {
        Assert.isTrue("qBittorrent".equals(config.getDownloadToolType()), "请先配置 qBittorrent");
        String trackersUpdateUrls = config.getTrackersUpdateUrls();
        Assert.notBlank(trackersUpdateUrls, "Trackers更新地址 为空");

        Set<String> urls = StrUtil.split(trackersUpdateUrls, "\n").stream()
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toSet());
        Assert.isTrue(!urls.isEmpty(), "Trackers更新地址 为空");

        Set<String> trackers = new HashSet<>();

        for (String url : urls) {
            log.info("获取 tracker {}", url);
            HttpReq.get(url)
                    .then(res -> {
                        int status = res.getStatus();
                        boolean ok = res.isOk();
                        Assert.isTrue(ok, "更新trackers失败 {} {}", status, url);
                        String contentType = res.header(Header.CONTENT_TYPE);
                        Assert.notBlank(contentType, "更新trackers失败 contentType 为空 {}", url);
                        Assert.isTrue(contentType.contains(ContentType.TEXT_PLAIN), "更新trackers失败 {} {}", contentType, url);

                        String body = res.body();
                        StrUtil.split(body, "\n")
                                .stream()
                                .filter(StrUtil::isNotBlank)
                                .map(s -> s.replace("\"", ""))
                                .map(String::trim)
                                .filter(s -> {
                                    for (String string : List.of("udp://", "wss://", "ws://", "https://", "http://")) {
                                        if (s.startsWith(string)) {
                                            return true;
                                        }
                                    }
                                    return false;
                                })
                                .forEach(trackers::add);
                    });
        }

        Assert.isTrue(!trackers.isEmpty(), "获取到0个trackers, 不进行更新");

        qBittorrent baseDownload = SpringUtil.getBean(qBittorrent.class);
        Boolean login = baseDownload.login(config);
        Assert.isTrue(login, "qBittorrent 登录失败");
        baseDownload.updateTrackers(trackers);
    }

}
