package ani.rss.state;

import java.sql.*;
import java.util.*;

import static ani.rss.state.StateStore.*;

/** Deletion is a separate operation. Neither download history nor notification results grant it. */
public record CleanupJournal(StateStore store) {
    public record FileRow(long copy, long download, String subscription, int season, String type,
                          String hash, String directory, String relative, String source, String role,
                          String identity, long size, String destination, String upload, Long confirmed,
                          Long earliest, Long cleanup, String status, String reason, long next,
                          boolean interrupted, String pause, String receipt) {}

    private static final String FILES = """
            SELECT c.id,d.id,e.subscription_id,e.season,e.kind,d.external_id,d.target,m.relative_path,
                   m.source_path,m.role,m.identity,m.size,c.target,c.status,c.succeeded_at,c.retain_until,
                   k.id,k.status,k.error_kind,k.next_run,k.intent_at IS NOT NULL AND k.status!='SUCCEEDED',d.pause_owner,c.receipt
            FROM media_file m JOIN work d ON d.id=m.download_id JOIN episode e ON e.id=d.episode_id
            JOIN work c ON c.file_id=m.id AND c.kind='COPY'
            LEFT JOIN work k ON k.file_id=m.id AND k.kind='CLEANUP'
            WHERE d.kind='DOWNLOAD' AND d.status='SUCCEEDED' AND d.receipt='QB_COMPLETE'
              AND d.candidate_id=c.candidate_id AND d.version=c.version
            """;

    private static List<FileRow> rows(Connection db, String filter, Object... args) throws SQLException {
        List<FileRow> result = new ArrayList<>();
        try (var stmt = prepare(db, FILES + filter, args); var r = stmt.executeQuery()) {
            while (r.next()) result.add(new FileRow(r.getLong(1), r.getLong(2), r.getString(3), r.getInt(4),
                    r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9), r.getString(10),
                    r.getString(11), r.getLong(12), r.getString(13), r.getString(14), nullable(r,15), nullable(r,16),
                    nullable(r,17), r.getString(18), r.getString(19), r.getLong(20), r.getBoolean(21), r.getString(22),
                    r.getString(23)));
        }
        return result;
    }

    private static Long nullable(ResultSet r, int index) throws SQLException {
        long value = r.getLong(index);
        return r.wasNull() ? null : value;
    }

    public List<FileRow> files() throws SQLException { return store.transaction(db -> rows(db, " ORDER BY c.id")); }

    public record Tag(String hash, String status) {}
    public List<Tag> history() throws SQLException {
        return store.transaction(db -> {
            List<Tag> tags = new ArrayList<>();
            try (var stmt = prepare(db, "SELECT info_hash,status FROM history WHERE kind='QB_TAG'");
                 var r = stmt.executeQuery()) {
                while (r.next()) tags.add(new Tag(r.getString(1), r.getString(2)));
            }
            return tags;
        });
    }

    /** Also backfill 05 receipts. Replays leave both the first timestamp and any holds intact. */
    static void schedule(Connection db, long copy) throws SQLException {
        update(db, """
                WITH required AS (SELECT id FROM media_file WHERE download_id=(
                  SELECT m.download_id FROM media_file m JOIN work w ON w.file_id=m.id WHERE w.id=?)),
                deadline AS (SELECT max(c.succeeded_at)+7200000 AS due
                  FROM required r LEFT JOIN work c ON c.file_id=r.id AND c.kind='COPY'
                  HAVING count(*)=count(c.receipt) FILTER(WHERE c.status='SUCCEEDED'))
                UPDATE work SET retain_until=(SELECT due FROM deadline)
                WHERE kind='COPY' AND file_id IN required AND retain_until IS NULL AND EXISTS(SELECT 1 FROM deadline)
                """, copy);
        update(db, """
                INSERT INTO work(kind,event_id,episode_id,version,candidate_id,file_id,target,next_run)
                SELECT 'CLEANUP','cleanup/'||m.id,c.episode_id,c.version,c.candidate_id,m.id,m.source_path,c.retain_until
                FROM work c JOIN media_file m ON c.file_id=m.id WHERE c.kind='COPY' AND c.retain_until IS NOT NULL
                  AND m.download_id=(SELECT f.download_id FROM media_file f JOIN work w ON f.id=w.file_id WHERE w.id=?)
                ON CONFLICT DO NOTHING
                """, copy);
    }

    public void restore() throws SQLException {
        store.transaction(db -> {
            List<Long> copies = new ArrayList<>();
            try (var stmt = prepare(db, """
                    SELECT min(c.id) FROM work c JOIN media_file m ON m.id=c.file_id
                    LEFT JOIN work k ON k.file_id=m.id AND k.kind='CLEANUP'
                    WHERE c.kind='COPY' AND c.status='SUCCEEDED' AND k.id IS NULL GROUP BY m.download_id
                    """); var r = stmt.executeQuery()) {
                while (r.next()) copies.add(r.getLong(1));
            }
            for (long copy : copies) schedule(db, copy);
            return null;
        });
    }

    public List<FileRow> due(long now) throws SQLException {
        return store.transaction(db -> rows(db, " AND k.status='READY' AND k.next_run<=? ORDER BY k.id", now));
    }

    /** Called with the local write lock held immediately before unlinking. */
    public boolean eligible(FileRow row, long now) throws SQLException {
        return store.transaction(db -> id(db, """
                SELECT EXISTS(
                  SELECT 1 FROM work d JOIN candidate a ON a.id=d.candidate_id
                  JOIN media_file m ON m.download_id=d.id JOIN work k ON k.file_id=m.id
                  WHERE k.id=? AND k.kind='CLEANUP' AND k.version=d.version AND k.candidate_id=d.candidate_id
                  AND k.status='READY' AND k.target=m.source_path AND m.source_path=? AND m.identity=? AND m.size=?
                  AND d.id=? AND d.error_kind IS NULL AND d.external_id=a.info_hash COLLATE NOCASE
                  AND (d.pause_owner IS NULL OR json_extract(d.pause_owner,'$.phase')='RELEASED')
                  AND EXISTS(SELECT 1 FROM media_file WHERE download_id=d.id AND role='VIDEO')
                  AND NOT EXISTS(SELECT 1 FROM media_file other WHERE other.id<>m.id
                    AND (other.source_path=m.source_path OR other.identity=m.identity))
                  AND NOT EXISTS(
                    SELECT 1 FROM media_file f LEFT JOIN work c ON c.file_id=f.id AND c.kind='COPY'
                    LEFT JOIN work h ON h.file_id=f.id AND h.kind='CLEANUP'
                    WHERE f.download_id=d.id AND (c.status IS NOT 'SUCCEEDED' OR c.version<>d.version
                      OR c.candidate_id IS NOT d.candidate_id OR c.error_kind IS NOT NULL
                      OR c.retain_until IS NULL OR c.retain_until>? OR c.succeeded_at>?
                      OR NOT (c.receipt='MANUAL/'||c.id OR (c.external_id IS NOT NULL AND c.receipt=c.external_id))
                      OR h.status IS NULL OR h.status IN ('UNKNOWN','CANCELLED'))))
                """, row.cleanup, row.source, row.identity, row.size, row.download, now, now - 7_200_000) == 1);
    }

    public record Decision(long copy, String identity, String destination, String action) {}

    public FileRow decide(Decision request, long now) throws SQLException {
        return store.transaction(db -> {
            var matches = rows(db, " AND c.id=? AND m.identity=? AND c.target=?", request.copy,
                    request.identity, request.destination);
            if (matches.size() != 1) throw new IllegalArgumentException("逐文件确认对象不匹配");
            FileRow file = matches.get(0);
            DeletionGate.check(file.subscription);
            switch (request.action) {
                case "CONFIRM_UPLOADED" -> {
                    if (update(db, """
                            UPDATE work SET status='SUCCEEDED',receipt='MANUAL/'||id,succeeded_at=?,error_kind=NULL,next_run=0
                            WHERE id=? AND kind='COPY' AND status IN ('UNKNOWN','CANCELLED') AND token IS NULL
                            AND (external_id IS NULL OR error_kind='COPY_FAILED' OR status='CANCELLED')
                            """, now, request.copy) != 1) throw new IllegalArgumentException("文件仍在使用或已有回执");
                    schedule(db, request.copy);
                }
                case "HOLD" -> {
                    if (update(db, """
                            INSERT INTO work(kind,event_id,episode_id,version,candidate_id,file_id,target,status,error_kind)
                            SELECT 'CLEANUP','cleanup/'||m.id,c.episode_id,c.version,c.candidate_id,m.id,m.source_path,'UNKNOWN','人工保留'
                            FROM work c JOIN media_file m ON c.file_id=m.id WHERE c.id=?
                            ON CONFLICT(kind,file_id) WHERE kind IN ('COPY','CLEANUP')
                            DO UPDATE SET status='UNKNOWN',error_kind='人工保留',next_run=0 WHERE work.status='READY'
                            """, file.copy) != 1) throw new IllegalArgumentException("文件已处理或待核对");
                }
                default -> throw new IllegalArgumentException("无效操作");
            }
            FileRow updated = rows(db, " AND c.id=?", file.copy).get(0);
            update(db, "INSERT INTO audit(work_id,status,at,evidence) VALUES(?,?,?,?)", file.copy,
                    request.action, now, ani.rss.commons.GsonStatic.toJson(updated));
            return updated;
        });
    }

    public void defer(FileRow row, String error, long next) throws SQLException {
        store.transaction(db -> update(db, """
                UPDATE work SET status=?,error_kind=?,next_run=?,token=NULL,lease_until=NULL
                WHERE id=? AND kind='CLEANUP' AND status IN ('READY','CLAIMED','INTENT')
                """, next == 0 ? "UNKNOWN" : "READY", error, next, row.cleanup));
    }
}
