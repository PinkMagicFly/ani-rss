package ani.rss.util.other;

import ani.rss.state.Activity;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.NotificationConfig;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.enums.NotificationTypeEnum;
import ani.rss.notification.*;
import cn.hutool.core.thread.ExecutorBuilder;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.ReflectUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;

@Slf4j
public class NotificationUtil {
    private static final ExecutorService EXECUTOR_SERVICE = ExecutorBuilder.create()
            .setCorePoolSize(1)
            .setMaxPoolSize(1)
            .setWorkQueue(new LinkedBlockingQueue<>(256))
            .build();

    public final static Map<NotificationTypeEnum, Class<? extends BaseNotification>>
            NOTIFICATION_MAP =
            Map.of(
                    NotificationTypeEnum.EMBY_REFRESH, EmbyRefreshNotification.class,
                    NotificationTypeEnum.MAIL, MailNotification.class,
                    NotificationTypeEnum.SERVER_CHAN, ServerChanNotification.class,
                    NotificationTypeEnum.SYSTEM, SystemNotification.class,
                    NotificationTypeEnum.TELEGRAM, TelegramNotification.class,
                    NotificationTypeEnum.WEB_HOOK, WebHookNotification.class,
                    NotificationTypeEnum.SHELL, ShellNotification.class,
                    NotificationTypeEnum.FILE_MOVE, FileMoveNotification.class,
                    NotificationTypeEnum.OPEN_LIST_UPLOAD, OpenListUploadNotification.class
            );

    /**
     * 发送通知
     *
     * @param config
     * @param ani
     * @param text
     * @param notificationStatusEnum
     */
    public static void send(Config config, Ani ani, String text, NotificationStatusEnum notificationStatusEnum) {
        List<NotificationTask> tasks = getNotificationTasks(config, ani, text, notificationStatusEnum);
        for (NotificationTask task : tasks) {
            Activity.submit(EXECUTOR_SERVICE, () -> execute(task));
        }
    }

    public static boolean sendAndWait(Config config, Ani ani, String text, NotificationStatusEnum notificationStatusEnum) {
        List<NotificationTask> tasks = getNotificationTasks(config, ani, text, notificationStatusEnum);
        boolean success = true;
        for (NotificationTask task : tasks) {
            success = execute(task) && success;
        }
        return success;
    }

    private static List<NotificationTask> getNotificationTasks(Config config, Ani ani, String text, NotificationStatusEnum notificationStatusEnum) {
        List<NotificationConfig> notificationConfigList = config.getNotificationConfigList();
        notificationConfigList = notificationConfigList
                .stream()
                .sorted(Comparator.comparingLong(NotificationConfig::getSort))
                .toList();

        List<NotificationTask> tasks = new java.util.ArrayList<>();
        for (NotificationConfig notificationConfig : notificationConfigList) {
            boolean enable = notificationConfig.getEnable();
            int retry = notificationConfig.getRetry();
            NotificationTypeEnum notificationType = notificationConfig.getNotificationType();
            List<NotificationStatusEnum> statusList = notificationConfig.getStatusList();

            // 通知状态可能被删除
            statusList = statusList.stream().filter(Objects::nonNull).toList();

            boolean upload = notificationType == NotificationTypeEnum.OPEN_LIST_UPLOAD;
            if (!Boolean.TRUE.equals(upload ? ani.getUpload() : ani.getMessage())) continue;
            if (!enable) {
                // 未开启
                continue;
            }

            if (!statusList.contains(notificationStatusEnum)) {
                // 未启用 通知状态
                continue;
            }

            if (Objects.isNull(notificationType)) {
                // 通知类型可能已经被删除
                continue;
            }

            if (!NOTIFICATION_MAP.containsKey(notificationType)) {
                continue;
            }

            Class<? extends BaseNotification> aClass = NOTIFICATION_MAP.get(notificationType);

            BaseNotification baseNotification = ReflectUtil.newInstance(aClass);
            tasks.add(new NotificationTask(aClass, baseNotification, notificationConfig, ani, text, notificationStatusEnum, retry));
        }
        return tasks;
    }

    private static boolean execute(NotificationTask task) {
        int currentRetry = 0;
        do {
            if (currentRetry > 0) {
                log.warn("通知失败 正在重试 第{}次 {}", currentRetry, task.notificationClass().getName());
            }
            try {
                task.notification().send(task.config(), task.ani(), task.text(), task.status());
                return true;
            } catch (Exception e) {
                log.error(e.getMessage(), e);
            }
            currentRetry += 1;
            ThreadUtil.sleep(1000);
        } while (currentRetry < task.retry());
        return false;
    }

    private record NotificationTask(Class<? extends BaseNotification> notificationClass,
                                    BaseNotification notification,
                                    NotificationConfig config,
                                    Ani ani,
                                    String text,
                                    NotificationStatusEnum status,
                                    int retry) {
    }
}
