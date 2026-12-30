package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.entity.*;
import ani.rss.enums.NotificationTypeEnum;
import ani.rss.notification.ServerChanNotification;
import ani.rss.state.DeliveryJournal;
import ani.rss.state.DeliveryJournal.*;
import ani.rss.state.StateStore.Kind;
import ani.rss.util.other.AniUtil;
import cn.hutool.core.util.ObjectUtil;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

import static ani.rss.state.StateStore.Status.*;
import static ani.rss.state.DeliveryJournal.Issue.*;

@Slf4j
public final class DeliveryWorker {
    private static final long[] POLL = {10_000, 30_000, 60_000, 120_000};
    private static final long[] RETRY = {120_000, 600_000, 1_800_000};
    private final DeliveryJournal journal;
    private final Clock clock;
    private final int timeout;
    private final SeedingManager seeding;

    public DeliveryWorker(DeliveryJournal journal, Clock clock, int timeout) {
        this.journal = journal;
        this.clock = clock;
        this.timeout = timeout;
        this.seeding = new SeedingManager(journal.store(), clock);
    }

    public boolean runOne(Kind kind) throws SQLException {
        Job job = journal.take(kind, clock.millis()).orElse(null);
        if (job == null) return false;
        Ani ani;
        synchronized (AniUtil.class) {
            ani = AniUtil.ANI_LIST.stream()
                    .filter(a -> a.getId().equals(job.subscription()) && a.getSeason() == job.season())
                    .findFirst().map(ObjectUtil::clone).orElse(null);
        }
        if (kind == Kind.MESSAGE) send(job, ani);
        else {
            try { copy(job, ani); }
            finally { seeding.recover(job.id()); }
        }
        return true;
    }

    private void send(Job job, Ani ani) throws SQLException {
        Message message = GsonStatic.GSON.fromJson(job.evidence(), Message.class);
        NotificationConfig channel = ani == null ? null : DownloadCompletion.selected(ani, message.event());
        if (channel == null) {
            journal.result(job, UNKNOWN, null, null, "消息已关闭", 0, clock.millis());
            return;
        }
        if (!journal.intent(job, clock.millis())) return;
        boolean sent;
        try {
            sent = Boolean.TRUE.equals(new ServerChanNotification().send(channel, ani.setSubgroup(message.subgroup()),
                    message.text(), message.event()));
        } catch (RuntimeException e) {
            sent = false;
        }
        long now = clock.millis();
        int retries = Math.min(100, Objects.requireNonNullElse(channel.getRetry(), 0));
        boolean retry = !sent && job.attempts() <= retries;
        journal.result(job, sent ? SUCCEEDED : retry ? READY : UNKNOWN, null, null,
                sent ? null : "推送失败", retry ? now + RETRY[Math.min(job.attempts() - 1, 2)] : 0, now);
    }

    private void copy(Job job, Ani ani) throws SQLException {
        Tracking t = GsonStatic.GSON.fromJson(job.evidence(), Tracking.class);
        NotificationConfig c = DownloadCompletion.enabled(NotificationTypeEnum.OPEN_LIST_UPLOAD);
        boolean poll = job.external() != null;
        long now = clock.millis();
        if (poll && now - t.advancedAt() >= 3_600_000) {
            pause(job, t, "一小时无进展");
            return;
        }
        if (c == null || ani == null || !Boolean.TRUE.equals(ani.getUpload())) {
            pause(job, t, UPLOAD_DISABLED.name());
            return;
        }
        OpenListClient client;
        Path mapped = Path.of(t.mapped()), directory = Path.of(job.target()).getParent();
        try {
            client = new OpenListClient(c, timeout);
            if (!OpenListClient.origin(c).equals(t.origin())) throw new IllegalArgumentException();
        } catch (RuntimeException e) {
            pause(job, t, "本机连接配置不符");
            return;
        }
        if (!poll) {
            if (!Boolean.TRUE.equals(c.getOpenListUploadNoOverwriteConfirmed())) {
                pause(job, t, POLICY_REQUIRED.name());
                return;
            }
            seeding.beforeSubmit(job.id());
            try {
                Path source = Path.of(job.source());
                if (!DownloadCompletion.matches(job.identity(), DownloadCompletion.identity(source, job.size()))
                        || !mapped.equals(DownloadCompletion.map(c, source))
                        || !source.getFileName().equals(Path.of(job.target()).getFileName()))
                    throw new IllegalArgumentException();
            } catch (Exception e) {
                pause(job, t, "文件身份或映射已变化");
                return;
            }
            if (!journal.intent(job, clock.millis())) return;
        }

        OpenListClient.Task task;
        try {
            task = poll ? client.info(job.external(), mapped, directory, job.size()) : client.submit(mapped, directory);
        } catch (Exception e) {
            int code = e instanceof OpenListClient.Failure f ? f.code : 0;
            if (poll) queryError(job, t, code);
            else submissionError(job, t, code);
            return;
        }
        now = clock.millis();
        if (!poll) {
            // Acceptance alone is not a receipt, even when the submission includes progress.
            Tracking accepted = new Tracking(t.origin(), t.mapped(), 0, 0, now, task.progress());
            journal.result(job, ACCEPTED, task.id(), accepted, null, next(accepted, now), now);
            return;
        }
        Tracking updated = new Tracking(t.origin(), t.mapped(), t.polls() + 1, 0,
                task.progress() > t.progress() ? now : t.advancedAt(), Math.max(task.progress(), t.progress()));
        switch (task.state()) {
            case SUCCEEDED -> journal.result(job, SUCCEEDED, task.id(), updated, null, 0, now);
            case CANCELLED -> journal.result(job, CANCELLED, task.id(), updated, "已取消", 0, now);
            case FAILED -> journal.result(job, UNKNOWN, task.id(), updated, COPY_FAILED.name(), 0, now);
            case UNKNOWN -> pause(job, updated, "未知状态");
            case PENDING -> pending(job, updated, null, now);
        }
    }

    private void submissionError(Job job, Tracking t, int code) throws SQLException {
        long now = clock.millis();
        if (code == 429 && job.attempts() <= RETRY.length) {
            journal.result(job, READY, null, t, RATE_LIMITED.name(), now + RETRY[job.attempts() - 1], now);
        } else {
            pause(job, t, switch (code) {
                case 401 -> AUTH_REJECTED.name();
                case 403 -> "无权限或同名冲突";
                case 429 -> RATE_LIMITED.name();
                default -> "提交结果未知";
            });
        }
    }

    private void queryError(Job job, Tracking t, int code) throws SQLException {
        Tracking failed = new Tracking(t.origin(), t.mapped(), t.polls() + 1, t.errors() + 1, t.advancedAt(), t.progress());
        String error = switch (code) {
            case 401, 403 -> "查询认证失败";
            case 404 -> "未找到原任务";
            default -> "查询异常";
        };
        if (code == 401 || code == 403 || failed.errors() >= 3) pause(job, failed, error);
        else pending(job, failed, error, clock.millis());
    }

    private void pause(Job job, Tracking t, String error) throws SQLException {
        log.warn("复制任务 {} 已暂停，{}", job.id(), error);
        journal.result(job, UNKNOWN, job.external(), t, error, 0, clock.millis());
    }

    private void pending(Job job, Tracking t, String error, long now) throws SQLException {
        if (now - t.advancedAt() >= 900_000) {
            if (now - t.advancedAt() < 900_000 + POLL[3] + 1000)
                log.warn("复制任务 {} 长时间无进展，降低查询频率", job.id());
            if (error == null) error = "长时间无进展";
        }
        journal.result(job, ACCEPTED, job.external(), t, error, next(t, now), now);
    }

    private long next(Tracking t, long now) {
        long delay = now - t.advancedAt() >= 900_000 ? 600_000 : POLL[Math.min(t.polls(), 3)];
        return Math.min(t.advancedAt() + 3_600_000, now + delay + ThreadLocalRandom.current().nextLong(1000));
    }
}
