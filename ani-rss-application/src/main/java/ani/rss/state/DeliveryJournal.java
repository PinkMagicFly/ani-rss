package ani.rss.state;

import ani.rss.commons.GsonStatic;
import ani.rss.enums.NotificationStatusEnum;

import java.sql.*;
import java.util.*;

import static ani.rss.state.StateStore.*;

/** Durable download fan-out. All network calls are outside these transactions. */
public final class DeliveryJournal {
    private final StateStore store;
    public DeliveryJournal(StateStore store) { this.store = store; }

    public StateStore store() { return store; }

    // Keep the v1 work schema. UNKNOWN holds files whose remote contents cannot be assumed.
    // A terminal failure has a distinct reason and must never be picked up as a paused query.
    public enum Issue {
        COPY_FAILED("复制失败，需核对是否部分写入"),
        AUTH_REJECTED("提交认证失败"),
        POLICY_REQUIRED("尚未确认防覆盖"),
        UPLOAD_DISABLED("上传已关闭"),
        RATE_LIMITED("提交限流");

        public final String text;
        Issue(String text) { this.text = text; }
    }

    public record Download(long id, long episode, long candidate, String version, String subscription,
                           String hash, String directory, int season, String type, double filenameNo) {}
    public record Media(String relative, String role, String source, String identity, long size,
                        String target, Tracking tracking, String error) {}
    public record Tracking(String origin, String mapped, int polls, int errors, long advancedAt, double progress) {}
    public record Message(NotificationStatusEnum event, String text, String subgroup, List<Integer> subjects) {
        public Message(NotificationStatusEnum event, String text, String subgroup) {
            this(event, text, subgroup, List.of());
        }
    }

    /** Preserve one grouped notification per check and the rolling 24h per-episode cooldown. */
    public void remind(String subscription, int season, NotificationStatusEnum event, String group,
                       Map<Integer, String> lines, long now) throws SQLException {
        if (event != NotificationStatusEnum.OMIT && event != NotificationStatusEnum.PROCRASTINATING)
            throw new IllegalArgumentException("不支持的提醒事件");
        if (lines.isEmpty()) return;
        store.transaction(db -> {
            // No fictitious download, candidate or regular episode for subscription-wide events.
            long scope = id(db, """
                    INSERT INTO episode(subscription_id,season,kind,logical_no) VALUES(?,?,'REMINDER','0')
                    ON CONFLICT DO UPDATE SET id=id RETURNING id
                    """, subscription, season);
            Map<Integer, String> pending = new LinkedHashMap<>(lines);
            try (var stmt = prepare(db, """
                    SELECT evidence FROM work WHERE episode_id=? AND kind='MESSAGE' AND target=?
                    AND CAST(version AS INTEGER)>?
                    """, scope, event.name(), now - 86_400_000); var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    Message previous = GsonStatic.GSON.fromJson(rs.getString(1), Message.class);
                    pending.keySet().removeAll(previous.subjects());
                }
            }
            if (!pending.isEmpty()) {
                Message message = new Message(event, String.join("\n", pending.values()), group, List.copyOf(pending.keySet()));
                message(db, scope, null, now + "/" + pending.keySet(), message);
            }
            return null;
        });
    }

    public Optional<Download> download(String hash, String directory) throws SQLException {
        return store.transaction(db -> {
            try (var stmt = prepare(db, """
                    SELECT w.id,w.episode_id,w.candidate_id,w.version,e.subscription_id,w.external_id,w.target,
                           e.season,e.kind,c.filename_no
                    FROM work w JOIN episode e ON w.episode_id=e.id JOIN candidate c ON w.candidate_id=c.id
                    WHERE w.kind='DOWNLOAD' AND w.status='ACCEPTED' AND w.external_id=? COLLATE NOCASE
                      AND c.info_hash=? AND w.target=?
                    """, hash, hash, directory); var rs = stmt.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                Download d = new Download(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getInt(8), rs.getString(9), rs.getDouble(10));
                return rs.next() ? Optional.empty() : Optional.of(d);
            }
        });
    }

    private static void message(Connection db, long episode, Long candidate, String version, Message message) throws SQLException {
        if (message == null) return;
        String key = "server/" + episode + "/" + message.event + "/" + version;
        update(db, """
                INSERT INTO work(kind,event_id,episode_id,version,candidate_id,target,evidence)
                VALUES('MESSAGE',?,?,?,?,?,?) ON CONFLICT(kind,event_id) DO NOTHING
                """, key, episode, version, candidate, message.event.name(), GsonStatic.toJson(message));
    }

    public void message(Download d, Message message) throws SQLException {
        store.transaction(db -> { message(db, d.episode, d.candidate, d.version, message); return null; });
    }

    public void uploadCompleted(Job job, String filename, String subgroup) throws SQLException {
        store.transaction(db -> {
            try (var stmt = prepare(db, "SELECT episode_id,candidate_id,version FROM work WHERE id=? AND kind='COPY' AND status='SUCCEEDED'",
                    job.id); var rs = stmt.executeQuery()) {
                if (!rs.next()) return null;
                long episode = rs.getLong(1);
                long candidateValue = rs.getLong(2);
                Long candidate = rs.wasNull() ? null : candidateValue;
                Message event = new Message(NotificationStatusEnum.UPLOAD_END, filename + " 上传完成", subgroup);
                message(db, episode, candidate, rs.getString(3) + "/upload/" + job.id, event);
            }
            return null;
        });
    }

    public boolean finish(Download d, List<Media> files, Message message, String hold, long now) throws SQLException {
        return store.transaction(db -> {
            if (update(db, """
                    UPDATE work SET status='SUCCEEDED',receipt='QB_COMPLETE',succeeded_at=?,error_kind=?
                    WHERE id=? AND kind='DOWNLOAD' AND status='ACCEPTED' AND external_id=? AND target=?
                    """, now, hold, d.id, d.hash, d.directory) != 1) return false;
            message(db, d.episode, d.candidate, d.version, message);
            for (Media f : files) {
                validatePath(f.relative);
                long file = id(db, """
                        INSERT INTO media_file(download_id,episode_id,role,relative_path,size,identity,source_path)
                        VALUES(?,?,?,?,?,?,?) RETURNING id
                        """, d.id, d.episode, f.role, f.relative, f.size, f.identity, f.source);
                if (f.target == null) continue;
                String error = f.error;
                if (id(db, """
                        SELECT EXISTS(SELECT 1 FROM work w JOIN media_file m ON w.file_id=m.id
                          WHERE w.kind='COPY' AND (w.target=? COLLATE NOCASE OR m.source_path=? OR m.identity=?))
                        """, f.target, f.source, f.identity) != 0) error = "本地记录冲突";
                update(db, """
                        INSERT INTO work(kind,event_id,episode_id,version,candidate_id,file_id,target,evidence,status,error_kind)
                        VALUES('COPY',?,?,?,?,?,?,?,?,?)
                        """, "copy/" + file, d.episode, d.version, d.candidate, file, f.target,
                        GsonStatic.toJson(f.tracking), error == null ? "READY" : "UNKNOWN", error);
            }
            return true;
        });
    }

    public record Job(long id, String subscription, String target, String evidence, String external,
                      String source, String identity, long size, String token, int attempts, int season) {}

    /** A poll leases the existing ID. A POST has to pass CLAIMED -> INTENT separately. */
    public Optional<Job> take(Kind kind, long now) throws SQLException {
        if (kind != Kind.COPY && kind != Kind.MESSAGE) throw new IllegalArgumentException();
        return store.transaction(db -> {
            StateStore.recover(db, now);
            String exclusion = "";
            if (!DeletionGate.frozen().isEmpty()) {
                update(db, "CREATE TEMP TABLE frozen(id TEXT PRIMARY KEY)");
                for (String key : DeletionGate.frozen()) update(db, "INSERT INTO frozen VALUES(?)", key);
                exclusion = " AND episode_id NOT IN (SELECT id FROM episode WHERE subscription_id IN frozen)";
            }
            String token = UUID.randomUUID().toString();
            try (var stmt = prepare(db, """
                    UPDATE work SET token=?,lease_until=?,claimed_at=?,
                        attempts=attempts+(status='READY'),
                        status=CASE WHEN status='READY' THEN 'CLAIMED' ELSE status END
                    WHERE id=(SELECT id FROM work WHERE kind=? AND next_run<=?
                      %s
                      AND (kind='MESSAGE' OR candidate_id IS NOT NULL) AND evidence IS NOT NULL
                      AND (status='READY' OR (kind='COPY' AND status='ACCEPTED' AND coalesce(lease_until,0)<=?))
                      ORDER BY CASE WHEN next_run=0 THEN ? ELSE next_run END,id LIMIT 1) RETURNING id
                    """.formatted(exclusion), token, now + 120_000, now, kind.name(), now, now, now); var row = stmt.executeQuery()) {
                if (!row.next()) return Optional.empty();
            }
            try (var stmt = prepare(db, """
                    SELECT w.id,e.subscription_id,w.target,w.evidence,w.external_id,m.source_path,m.identity,m.size,w.attempts,e.season
                    FROM work w JOIN episode e ON w.episode_id=e.id LEFT JOIN media_file m ON w.file_id=m.id WHERE w.token=?
                    """, token); var rs = stmt.executeQuery()) {
                rs.next();
                return Optional.of(new Job(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getLong(8), token, rs.getInt(9), rs.getInt(10)));
            }
        });
    }

    public boolean intent(Job job, long now) throws SQLException {
        return store.intent(new Claim(job.id, job.token, job.attempts), now);
    }

    public void result(Job job, Status status, String external, Tracking tracking, String error,
                       long next, long now) throws SQLException {
        store.transaction(db -> {
            if (external != null && job.external == null &&
                    id(db, "SELECT EXISTS(SELECT 1 FROM work WHERE kind='COPY' AND external_id=?)", external) != 0) {
                return update(db, """
                        UPDATE work SET status='UNKNOWN',error_kind='复制 ID 冲突',token=NULL,lease_until=NULL,next_run=0
                        WHERE id=? AND token=? AND status='INTENT'
                        """, job.id, job.token);
            }
            if (job.external != null && !job.external.equals(external)) throw new SQLException("复制 ID 不匹配");
            boolean ok = status == Status.SUCCEEDED;
            if (ok && job.source != null && job.external == null) throw new SQLException("复制尚未受理");
            String receipt = !ok ? null : external == null ? "SERVER_CHAN_OK" : external;
            int changed = update(db, """
                    UPDATE work SET status=?,external_id=?,evidence=?,error_kind=?,next_run=?,token=NULL,
                      lease_until=NULL,receipt=?,succeeded_at=?
                    WHERE id=? AND token=? AND status IN ('CLAIMED','INTENT','ACCEPTED') AND external_id IS ?
                    """, status.name(), external, tracking == null ? job.evidence : GsonStatic.toJson(tracking),
                    error, next, receipt, ok ? now : null, job.id, job.token, job.external);
            // No individual retention deadline until every registered attachment has a receipt.
            if (changed == 1 && ok && external != null) {
                CleanupJournal.schedule(db, job.id);
            }
            return changed;
        });
    }

    public record Row(long id, String subscription, String hash, String kind, String target, String status, String error,
                      String external, int attempts, long next, Long succeeded, Long retainUntil, String action,
                      int season, String type, String episode, String sourceId, String sourceEpisode) {}

    private static String action(String kind, String status, String error, String external) {
        if (!"UNKNOWN".equals(status)) return null;
        if ("MESSAGE".equals(kind)) return "resendMessage";
        if (!"COPY".equals(kind)) return null;
        if (external != null) return "continueUpload";
        if (Set.of(Issue.AUTH_REJECTED.name(), Issue.POLICY_REQUIRED.name(), Issue.UPLOAD_DISABLED.name(),
                Issue.RATE_LIMITED.name()).contains(Objects.toString(error, ""))) return "retryUpload";
        return null;
    }

    private static List<Row> rows(Connection db, String hash, Long job, boolean allDownloads) throws SQLException {
        List<Row> result = new ArrayList<>();
        try (var stmt = prepare(db, """
                SELECT w.id,c.info_hash,w.kind,w.target,w.status,w.error_kind,w.external_id,w.attempts,
                       w.next_run,w.succeeded_at,w.retain_until,e.subscription_id,
                       e.season,e.kind,e.logical_no,c.source_id,c.source_no
                FROM work w JOIN episode e ON w.episode_id=e.id LEFT JOIN candidate c ON w.candidate_id=c.id
                WHERE (w.kind IN ('COPY','MESSAGE') OR (w.kind='DOWNLOAD' AND (? OR (w.status='SUCCEEDED' AND w.error_kind IS NOT NULL))))
                AND (? IS NULL OR c.info_hash=?) AND (? IS NULL OR w.id=?) ORDER BY w.id DESC
                """, allDownloads, hash, hash, job, job); var rs = stmt.executeQuery()) {
            while (rs.next()) {
                String kind = rs.getString(3), status = rs.getString(5), error = rs.getString(6), external = rs.getString(7);
                if (Issue.COPY_FAILED.name().equals(error)) status = "FAILED";
                String action = action(kind, status, error, external);
                for (Issue issue : Issue.values()) {
                    if (issue.name().equals(error)) error = issue.text;
                }
                result.add(new Row(rs.getLong(1), rs.getString(12), rs.getString(2), kind, rs.getString(4), status,
                        error, external, rs.getInt(8), rs.getLong(9), timestamp(rs, 10), timestamp(rs, 11), action,
                        rs.getInt(13), rs.getString(14), rs.getString(15), rs.getString(16), rs.getString(17)));
            }
        }
        return result;
    }

    private static Long timestamp(ResultSet rs, int column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    public List<Row> list() throws SQLException { return store.transaction(db -> rows(db, null, null, false)); }

    public List<Row> tasks() throws SQLException { return store.transaction(db -> rows(db, null, null, true)); }

    // Evidence can contain file identities or notification content. Only expose transitions.
    public record Transition(String kind, String status, long at) {}
    public List<Transition> transitions(long task) throws SQLException {
        return store.transaction(db -> {
            List<Transition> result = new ArrayList<>();
            try (var stmt = prepare(db, """
                    SELECT w.kind,a.status,a.at FROM audit a JOIN work w ON a.work_id=w.id
                    WHERE w.id=? ORDER BY a.id DESC LIMIT 200
                    """, task); var rs = stmt.executeQuery()) {
                while (rs.next()) result.add(new Transition(rs.getString(1), rs.getString(2), rs.getLong(3)));
            }
            return result;
        });
    }

    /** Only explicit user verification may retry a terminal failure. Keep its old ID in the audit trail. */
    public int retryFailed(long copy, String external) throws SQLException {
        return store.transaction(db -> update(db, """
                UPDATE work SET status='READY',evidence=json_set(evidence,'$.previousFailure',external_id),
                    external_id=NULL,error_kind=NULL,next_run=0,intent_at=NULL
                WHERE id=? AND kind='COPY' AND status='UNKNOWN' AND error_kind='COPY_FAILED'
                  AND external_id=? AND token IS NULL AND receipt IS NULL
                """, copy, external));
    }

    /** Reuse a verified qB manifest if upload was switched on after completion. All files or none. */
    public int backfill(EpisodeSnapshot.Attempt attempt, List<Media> files) throws SQLException {
        return store.transaction(db -> {
            if (files.size() != attempt.files().size() || files.isEmpty()) return 0;
            if (id(db, """
                    SELECT count(*) FROM media_file m LEFT JOIN work c ON c.file_id=m.id AND c.kind='COPY'
                    WHERE m.download_id=? AND c.id IS NULL
                    """, attempt.id()) != files.size()) return 0;
            for (int i = 0; i < files.size(); i++) {
                Media f = files.get(i);
                long file = attempt.files().get(i).id();
                if (update(db, """
                        INSERT INTO work(kind,event_id,episode_id,version,candidate_id,file_id,target,evidence,status,error_kind)
                        SELECT 'COPY',?,d.episode_id,d.version,d.candidate_id,m.id,?,?,'READY',NULL
                        FROM media_file m JOIN work d ON d.id=m.download_id
                        WHERE m.id=? AND d.id=? AND d.kind='DOWNLOAD' AND d.status='SUCCEEDED'
                          AND d.receipt='QB_COMPLETE' AND m.identity=? AND m.source_path=? AND m.size=?
                          AND NOT EXISTS(SELECT 1 FROM work w JOIN media_file x ON w.file_id=x.id
                            WHERE w.kind='COPY' AND (w.target=? COLLATE NOCASE OR x.source_path=? OR x.identity=?))
                        """, "copy/" + file, f.target, GsonStatic.toJson(f.tracking), file, attempt.id(),
                        f.identity, f.source, f.size, f.target, f.source, f.identity) != 1)
                    throw new SQLException("补传文件身份或目的地冲突");
            }
            update(db, "UPDATE work SET error_kind=NULL WHERE id=?", attempt.id());
            return files.size();
        });
    }

    public int resume(String action, String hash, Long job, long now) throws SQLException {
        if (job == null && !"retryUpload".equals(action)) return 0;
        if ((hash == null || hash.isBlank()) && !"resendMessage".equals(action)) return 0;
        return store.transaction(db -> {
            int count = 0;
            for (Row row : rows(db, hash, job, false)) {
                if (DeletionGate.blocked(row.subscription) || !action.equals(row.action)) continue;
                boolean query = "continueUpload".equals(action);
                if (query) {
                    try (var stmt = prepare(db, "SELECT evidence FROM work WHERE id=?", row.id); var rs = stmt.executeQuery()) {
                        rs.next();
                        Tracking t = GsonStatic.GSON.fromJson(rs.getString(1), Tracking.class);
                        update(db, "UPDATE work SET evidence=? WHERE id=?", GsonStatic.toJson(
                                new Tracking(t.origin, t.mapped, t.polls, 0, now, t.progress)), row.id);
                    }
                }
                count += update(db, """
                        UPDATE work SET status=?,next_run=?,error_kind=NULL WHERE id=? AND status='UNKNOWN'
                        """, query ? "ACCEPTED" : "READY", now, row.id);
            }
            return count;
        });
    }
}
