package ani.rss.state;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/** Short-lived connections. No network I/O inside a transaction. */
public final class StateStore {
    public static final String FILE = "state.db";
    static final int VERSION = 1;
    private final Path file;

    public StateStore(Path directory) {
        file = directory.resolve(FILE);
    }

    public enum Kind { DOWNLOAD, COPY, MESSAGE, CLEANUP }
    public enum Status { READY, CLAIMED, INTENT, UNKNOWN, ACCEPTED, SUCCEEDED, CANCELLED }
    public record Claim(long id, String token, int attempts) {}

    private static final List<String> SCHEMA = List.of(
            "CREATE TABLE metadata(singleton INTEGER PRIMARY KEY CHECK(singleton=1), batch_id TEXT NOT NULL)",
            """
            CREATE TABLE episode(
                id INTEGER PRIMARY KEY, subscription_id TEXT NOT NULL, season INTEGER NOT NULL,
                kind TEXT NOT NULL, logical_no TEXT NOT NULL,
                UNIQUE(subscription_id, season, kind, logical_no))
            """,
            """
            CREATE TABLE candidate(
                id INTEGER PRIMARY KEY, episode_id INTEGER NOT NULL REFERENCES episode,
                source_id TEXT NOT NULL, identity TEXT NOT NULL, info_hash TEXT COLLATE NOCASE,
                source_no TEXT NOT NULL, marker_no TEXT NOT NULL, filename_no TEXT NOT NULL,
                offset_value INTEGER NOT NULL, scope TEXT NOT NULL CHECK(scope IN ('BOTH','RENAME','EPISODE')),
                UNIQUE(episode_id,source_id,identity,source_no,offset_value,scope), UNIQUE(id,episode_id))
            """,
            """
            CREATE TABLE alias(candidate_id INTEGER NOT NULL REFERENCES candidate, value TEXT NOT NULL,
                PRIMARY KEY(candidate_id,value))
            """,
            """
            CREATE TABLE work(
                id INTEGER PRIMARY KEY, kind TEXT NOT NULL CHECK(kind IN ('DOWNLOAD','COPY','MESSAGE','CLEANUP')),
                event_id TEXT NOT NULL, episode_id INTEGER NOT NULL REFERENCES episode,
                candidate_id INTEGER, version TEXT NOT NULL, file_id INTEGER,
                status TEXT NOT NULL DEFAULT 'READY' CHECK(status IN
                    ('READY','CLAIMED','INTENT','UNKNOWN','ACCEPTED','SUCCEEDED','CANCELLED')),
                token TEXT, claimed_at INTEGER, lease_until INTEGER, intent_at INTEGER,
                attempts INTEGER NOT NULL DEFAULT 0, next_run INTEGER NOT NULL DEFAULT 0,
                external_id TEXT, target TEXT, receipt TEXT, succeeded_at INTEGER, retain_until INTEGER,
                error_kind TEXT, evidence TEXT, previous_seeding_state TEXT, pause_owner TEXT,
                UNIQUE(kind,event_id), UNIQUE(id,episode_id),
                FOREIGN KEY(candidate_id,episode_id) REFERENCES candidate(id,episode_id),
                FOREIGN KEY(file_id,episode_id) REFERENCES media_file(id,episode_id),
                CHECK(kind!='DOWNLOAD' OR (candidate_id IS NOT NULL AND file_id IS NULL)),
                CHECK(kind NOT IN ('COPY','CLEANUP') OR file_id IS NOT NULL),
                CHECK(kind!='COPY' OR length(coalesce(target,''))>0),
                CHECK(status NOT IN ('CLAIMED','INTENT') OR (token IS NOT NULL AND lease_until IS NOT NULL)),
                CHECK(status!='ACCEPTED' OR length(coalesce(external_id,''))>0),
                CHECK(retain_until IS NULL OR (kind='COPY' AND succeeded_at IS NOT NULL AND retain_until>=succeeded_at)),
                CHECK(status!='SUCCEEDED' OR (succeeded_at IS NOT NULL AND length(trim(coalesce(receipt,'')))>0)))
            """,
            """
            CREATE UNIQUE INDEX active_download ON work(episode_id,version)
                WHERE kind='DOWNLOAD' AND status NOT IN ('SUCCEEDED','CANCELLED')
            """,
            "CREATE UNIQUE INDEX file_operation ON work(kind,file_id) WHERE kind IN ('COPY','CLEANUP')",
            """
            CREATE TABLE media_file(
                id INTEGER PRIMARY KEY, download_id INTEGER NOT NULL, episode_id INTEGER NOT NULL,
                role TEXT NOT NULL, relative_path TEXT NOT NULL, size INTEGER NOT NULL CHECK(size>=0),
                identity TEXT NOT NULL, checksum TEXT, source_path TEXT NOT NULL,
                UNIQUE(download_id,relative_path), UNIQUE(id,episode_id),
                FOREIGN KEY(download_id,episode_id) REFERENCES work(id,episode_id))
            """,
            """
            CREATE TABLE history(
                kind TEXT NOT NULL, location TEXT NOT NULL, subscription_id TEXT, marker_no TEXT, info_hash TEXT,
                status TEXT NOT NULL DEFAULT 'UNCONFIRMED' CHECK(status='UNCONFIRMED'),
                PRIMARY KEY(kind,location))
            """,
            """
            CREATE TABLE audit(
                id INTEGER PRIMARY KEY, work_id INTEGER NOT NULL REFERENCES work,
                status TEXT NOT NULL, at INTEGER NOT NULL, evidence TEXT)
            """,
            """
            CREATE TRIGGER work_audit AFTER UPDATE OF status ON work WHEN NEW.status<>OLD.status
            BEGIN INSERT INTO audit(work_id,status,at,evidence)
                VALUES(NEW.id,NEW.status,unixepoch('subsec')*1000,NEW.evidence); END
            """
    );

    static Connection connect(Path file) throws SQLException {
        Connection db = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement stmt = db.createStatement()) {
            stmt.execute("PRAGMA foreign_keys=ON");
            stmt.execute("PRAGMA trusted_schema=OFF");
            stmt.execute("PRAGMA busy_timeout=5000");
            return db;
        } catch (SQLException e) {
            db.close();
            throw e;
        }
    }

    private static void schema(Connection db) throws SQLException {
        try (Statement stmt = db.createStatement()) {
            for (String sql : SCHEMA) stmt.execute(sql);
            stmt.execute("PRAGMA user_version=" + VERSION);
        }
    }

    void create(String batch) throws SQLException {
        if (Files.exists(file)) throw new SQLException("state.db 已存在");
        try (Connection db = connect(file)) {
            db.setAutoCommit(false);
            schema(db);
            update(db, "INSERT INTO metadata VALUES(1,?)", batch);
            db.commit();
        }
    }

    static void integrity(Connection db) throws SQLException {
        try (Statement stmt = db.createStatement()) {
            try (ResultSet rs = stmt.executeQuery("PRAGMA integrity_check")) {
                if (!rs.next() || !"ok".equals(rs.getString(1))) throw new SQLException("SQLite 完整性检查失败");
            }
            try (ResultSet rs = stmt.executeQuery("PRAGMA foreign_key_check")) {
                if (rs.next()) throw new SQLException("SQLite 引用无效");
            }
        }
    }

    private static List<String> definitions(Connection db) throws SQLException {
        List<String> result = new ArrayList<>();
        try (Statement stmt = db.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT sql FROM sqlite_schema WHERE sql IS NOT NULL ORDER BY name")) {
            while (rs.next()) result.add(rs.getString(1));
        }
        return result;
    }

    private static void checkVersion(Connection db) throws SQLException {
        try (Statement stmt = db.createStatement(); ResultSet rs = stmt.executeQuery("PRAGMA user_version")) {
            if (!rs.next() || rs.getInt(1) != VERSION) throw new SQLException("state.db 版本不支持，停止写入");
        }
    }

    void checkBatch(String batch) throws SQLException {
        transaction(db -> id(db, "SELECT singleton FROM metadata WHERE singleton=1 AND batch_id=?", batch));
    }

    void validate(String batch, Set<String> subscriptions) throws SQLException {
        if (!Files.isRegularFile(file)) throw new SQLException("缺少 state.db");
        try (Connection db = connect(file);
             Connection expected = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement stmt = db.createStatement()) {
            checkVersion(db);
            schema(expected);
            if (!definitions(db).equals(definitions(expected))) throw new SQLException("state.db 结构不匹配");
            integrity(db);
            try (ResultSet rs = stmt.executeQuery("SELECT batch_id FROM metadata WHERE singleton=1")) {
                if (!rs.next() || !batch.equals(rs.getString(1))) throw new SQLException("state.db 批次不匹配");
            }
            try (ResultSet rs = stmt.executeQuery("SELECT subscription_id FROM episode UNION SELECT subscription_id FROM history WHERE subscription_id IS NOT NULL")) {
                while (rs.next()) if (!subscriptions.contains(rs.getString(1))) throw new SQLException("状态库引用未知订阅");
            }
            try (ResultSet rs = stmt.executeQuery("SELECT relative_path,kind FROM media_file f JOIN work w ON w.id=f.download_id")) {
                while (rs.next()) {
                    if (!"DOWNLOAD".equals(rs.getString(2))) throw new SQLException("文件引用非下载任务");
                    validatePath(rs.getString(1));
                }
            }
        }
    }

    static void validatePath(String path) throws SQLException {
        if (path.isBlank() || path.startsWith("/") || path.contains("\\") || path.contains(":")
                || Arrays.stream(path.split("/", -1)).anyMatch(p -> p.isEmpty() || p.equals(".") || p.equals(".."))) {
            throw new SQLException("文件相对路径无效");
        }
    }

    @FunctionalInterface
    interface Operation<T> { T run(Connection db) throws SQLException; }

    <T> T transaction(Operation<T> op) throws SQLException {
        synchronized (LocalFiles.class) {
            if (!Files.isRegularFile(file)) throw new SQLException("缺少 state.db");
            try (Connection db = connect(file)) {
                checkVersion(db);
                db.setAutoCommit(false);
                try {
                    T result = op.run(db);
                    db.commit();
                    return result;
                } catch (SQLException | RuntimeException e) {
                    db.rollback();
                    throw e;
                }
            }
        }
    }

    static PreparedStatement prepare(Connection db, String sql, Object... args) throws SQLException {
        PreparedStatement stmt = db.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
        return stmt;
    }

    static int update(Connection db, String sql, Object... args) throws SQLException {
        try (PreparedStatement stmt = prepare(db, sql, args)) {
            return stmt.executeUpdate();
        }
    }

    static long id(Connection db, String sql, Object... args) throws SQLException {
        try (PreparedStatement stmt = prepare(db, sql, args); ResultSet rs = stmt.executeQuery()) {
            if (!rs.next()) throw new SQLException("记录不存在或身份冲突");
            return rs.getLong(1);
        }
    }

    private static String number(BigDecimal n) {
        return n.stripTrailingZeros().toPlainString();
    }

    public record Submission(long id, String infoHash, double logicalEpisode, String status,
                             int season, String kind, double marker, String target) {}

    public List<Submission> submissions(String subscription) throws SQLException {
        return transaction(db -> {
            List<Submission> result = new ArrayList<>();
            try (PreparedStatement stmt = prepare(db, """
                    SELECT w.id,lower(c.info_hash),e.logical_no,w.status,e.season,e.kind,c.marker_no,w.target
                    FROM work w JOIN episode e ON e.id=w.episode_id JOIN candidate c ON c.id=w.candidate_id
                    WHERE e.subscription_id=? AND w.kind='DOWNLOAD'
                      AND w.status IN ('INTENT','UNKNOWN','ACCEPTED','SUCCEEDED') ORDER BY w.id
                    """, subscription); ResultSet rows = stmt.executeQuery()) {
                while (rows.next()) result.add(new Submission(rows.getLong(1), rows.getString(2), rows.getDouble(3),
                        rows.getString(4), rows.getInt(5), rows.getString(6), rows.getDouble(7), rows.getString(8)));
            }
            return result;
        });
    }

    void cancelQueuedDownloads(String subscription) throws SQLException {
        transaction(db -> update(db, """
                UPDATE work SET status='CANCELLED',token=NULL,lease_until=NULL,evidence='RULE_REVISION'
                WHERE kind='DOWNLOAD' AND status IN ('READY','CLAIMED')
                AND episode_id IN (SELECT id FROM episode WHERE subscription_id=?)
                """, subscription));
    }

    public boolean rejected(Claim claim) throws SQLException {
        return transaction(db -> update(db, """
                UPDATE work SET status='CANCELLED',token=NULL,lease_until=NULL,error_kind='QB_REJECTED'
                WHERE id=? AND token=? AND status='INTENT'
                """, claim.id(), claim.token()) == 1);
    }

    /** A cancelled attempt cannot be revived by an old worker. A fresh selection gets a new event. */
    public Optional<Claim> claimDownload(long episode, long candidate, String hash, String path, String version) throws SQLException {
        synchronized (LocalFiles.class) {
            long now = System.currentTimeMillis();
            recover(now);
            long occupied = transaction(db -> id(db, """
                    SELECT EXISTS(SELECT 1 FROM history WHERE kind='COLLECTION_INTENT' AND location=?)
                    OR EXISTS(SELECT 1 FROM work w JOIN candidate c ON c.id=w.candidate_id
                        JOIN episode e ON e.id=w.episode_id
                        WHERE w.kind='DOWNLOAD' AND w.status!='CANCELLED'
                        AND e.subscription_id=(SELECT subscription_id FROM episode WHERE id=?)
                        AND (c.info_hash=? OR (w.episode_id=? AND w.version=?))
                        AND (w.status!='READY' OR w.candidate_id!=?))
                    """, hash, episode, hash, episode, version, candidate));
            if (occupied != 0) return Optional.empty();
            long attempt = transaction(db -> id(db, """
                    SELECT count(*) FROM work WHERE kind='DOWNLOAD' AND candidate_id=? AND status='CANCELLED'
                    """, candidate));
            String event = "rss/" + candidate + (attempt == 0 ? "" : "/" + attempt);
            long job = enqueue(Kind.DOWNLOAD, event, episode, version, candidate, null, path);
            return claim(job, now, 300_000);
        }
    }

    /** Only unambiguous, previously parsed identities are useful to a hashless preview. */
    public Map<String, String> knownAliases(String subscription) throws SQLException {
        Map<String, String> result = new HashMap<>();
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=ro");
             PreparedStatement stmt = prepare(db, """
                     SELECT a.value,min(lower(c.info_hash))
                     FROM alias a JOIN candidate c ON c.id=a.candidate_id JOIN episode e ON e.id=c.episode_id
                     WHERE e.subscription_id=? AND c.info_hash IS NOT NULL
                     GROUP BY a.value HAVING count(DISTINCT lower(c.info_hash))=1
                     """, subscription); ResultSet rows = stmt.executeQuery()) {
            while (rows.next()) result.put(rows.getString(1), rows.getString(2));
        }
        return result;
    }

    public Set<String> owners(String hash) throws SQLException {
        return transaction(db -> {
            Set<String> owners = new HashSet<>();
            try (PreparedStatement stmt = prepare(db, """
                    SELECT e.subscription_id FROM candidate c JOIN episode e ON e.id=c.episode_id WHERE c.info_hash=?
                    UNION SELECT subscription_id FROM history WHERE info_hash=? COLLATE NOCASE
                    """, hash, hash); ResultSet rows = stmt.executeQuery()) {
                while (rows.next()) owners.add(rows.getString(1));
            }
            return owners;
        });
    }

    // A standalone collection has no subscription FK. Keep an unconfirmed intent until qB is verified.
    public boolean reserveCollection(String hash) throws SQLException {
        return transaction(db -> update(db, """
                INSERT INTO history(kind,location,info_hash) VALUES('COLLECTION_INTENT',?,?) ON CONFLICT DO NOTHING
                """, hash, hash) == 1);
    }

    public void clearCollectionIntent(String hash) throws SQLException {
        transaction(db -> update(db, "DELETE FROM history WHERE kind='COLLECTION_INTENT' AND location=?", hash));
    }

    public record PreviewKey(double logical, String hash) {}
    public record Evidence(String download, String upload) {}

    /** One read-only snapshot. Absence of a receipt is never a successful upload. */
    public Map<PreviewKey, Evidence> preview(String subscription, int season, String kind) throws SQLException {
        Map<PreviewKey, Evidence> result = new HashMap<>();
        String sql = """
                SELECT e.logical_no, lower(c.info_hash), d.status,
                       count(f.id), count(u.id), count(u.receipt) FILTER (WHERE u.status='SUCCEEDED'),
                       max(u.status IN ('UNKNOWN','INTENT')), max(u.status='CANCELLED'), max(u.error_kind='COPY_FAILED')
                FROM episode e JOIN candidate c ON c.episode_id=e.id
                JOIN work d ON d.candidate_id=c.id AND d.kind='DOWNLOAD'
                LEFT JOIN media_file f ON f.download_id=d.id
                LEFT JOIN work u ON u.file_id=f.id AND u.kind='COPY'
                WHERE e.subscription_id=? AND e.season=? AND e.kind=? AND c.info_hash IS NOT NULL
                GROUP BY d.id ORDER BY d.id
                """;
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=ro");
             PreparedStatement stmt = prepare(db, sql, subscription, season, kind);
             ResultSet rows = stmt.executeQuery()) {
            while (rows.next()) {
                int files = rows.getInt(4), copies = rows.getInt(5), receipts = rows.getInt(6);
                String upload = copies == 0 ? "NONE" : receipts == files ? "SUCCEEDED"
                        : rows.getBoolean(9) ? "FAILED" : rows.getBoolean(7) ? "UNKNOWN" : receipts > 0 ? "PARTIAL"
                        : rows.getBoolean(8) ? "CANCELLED" : "PENDING";
                result.put(new PreviewKey(rows.getDouble(1), rows.getString(2)),
                        new Evidence(rows.getString(3), upload));
            }
        }
        return result;
    }

    public long episode(String subscription, int season, String kind, BigDecimal logical) throws SQLException {
        return transaction(db -> id(db, """
                INSERT INTO episode(subscription_id,season,kind,logical_no) VALUES(?,?,?,?)
                ON CONFLICT DO UPDATE SET id=id RETURNING id
                """, subscription, season, kind, number(logical)));
    }

    public long candidate(long episode, String source, String identity, String hash, BigDecimal raw,
                          int offset, String scope, Collection<String> aliases) throws SQLException {
        BigDecimal shifted = raw.add(BigDecimal.valueOf(offset));
        return transaction(db -> {
            long key = id(db, """
                    INSERT INTO candidate(episode_id,source_id,identity,info_hash,source_no,marker_no,filename_no,offset_value,scope)
                    VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT DO UPDATE SET info_hash=coalesce(info_hash,excluded.info_hash)
                    WHERE info_hash IS NULL OR excluded.info_hash IS NULL OR info_hash=excluded.info_hash RETURNING id
                    """, episode, source, identity, hash == null ? null : hash.toLowerCase(Locale.ROOT), number(raw),
                    number("RENAME".equals(scope) ? raw : shifted), number("EPISODE".equals(scope) ? raw : shifted), offset, scope);
            for (String alias : aliases) update(db, "INSERT INTO alias VALUES(?,?) ON CONFLICT DO NOTHING", key, alias);
            return key;
        });
    }

    public long registerFile(long download, String role, String path, long size, String identity,
                             String checksum, String sourcePath) throws SQLException {
        validatePath(path);
        return transaction(db -> id(db, """
                INSERT INTO media_file(download_id,episode_id,role,relative_path,size,identity,checksum,source_path)
                SELECT id,episode_id,?,?,?,?,?,? FROM work WHERE id=? AND kind='DOWNLOAD'
                ON CONFLICT DO UPDATE SET id=id WHERE identity=excluded.identity AND size=excluded.size
                AND role=excluded.role AND checksum IS excluded.checksum AND source_path=excluded.source_path RETURNING id
                """, role, path, size, identity, checksum, sourcePath, download));
    }

    public long enqueue(Kind kind, String event, long episode, String version, Long candidate, Long fileId,
                        String target) throws SQLException {
        return transaction(db -> id(db, """
                INSERT INTO work(kind,event_id,episode_id,version,candidate_id,file_id,target) VALUES(?,?,?,?,?,?,?)
                ON CONFLICT(kind,event_id) DO UPDATE SET id=id WHERE episode_id=excluded.episode_id
                AND version=excluded.version AND candidate_id IS excluded.candidate_id AND file_id IS excluded.file_id RETURNING id
                """, kind.name(), event, episode, version, candidate, fileId, target));
    }

    static int recover(Connection db, long now) throws SQLException {
        return update(db, """
                UPDATE work SET status=CASE WHEN status='CLAIMED' OR kind='CLEANUP' THEN 'READY' ELSE 'UNKNOWN' END,
                attempts=attempts-(status='CLAIMED' AND kind IN ('COPY','MESSAGE') AND attempts>0),
                error_kind=CASE WHEN kind='COPY' AND status='INTENT' THEN '提交结果未知'
                                WHEN kind='MESSAGE' AND status='INTENT' THEN '推送结果未知，请核对后补发'
                                ELSE error_kind END,
                token=NULL,lease_until=NULL WHERE status IN ('INTENT','CLAIMED') AND lease_until<=?
                """, now);
    }

    /** Only at process startup or after draining the previous batch. No live lease can survive. */
    public void restart() throws SQLException {
        transaction(db -> {
            recover(db, Long.MAX_VALUE);
            return update(db, "UPDATE work SET token=NULL,lease_until=NULL WHERE kind='COPY' AND status='ACCEPTED' AND token IS NOT NULL");
        });
    }

    public int recover(long now) throws SQLException {
        return transaction(db -> recover(db, now));
    }

    public Optional<Claim> claim(long id, long now, long leaseMillis) throws SQLException {
        if (leaseMillis <= 0) throw new IllegalArgumentException("租约必须为正数");
        return transaction(db -> {
            recover(db, now);
            String token = UUID.randomUUID().toString();
            int rows = update(db, """
                    UPDATE work SET status='CLAIMED',token=?,claimed_at=?,lease_until=?,attempts=attempts+1
                    WHERE id=? AND status='READY' AND next_run<=? AND
                    (kind!='CLEANUP' OR EXISTS(SELECT 1 FROM work c WHERE c.kind='COPY' AND c.file_id=work.file_id
                    AND c.status='SUCCEEDED' AND c.retain_until<=? AND c.version=work.version))
                    """, token, now, Math.addExact(now, leaseMillis), id, now, now);
            return rows == 0 ? Optional.empty() :
                    Optional.of(new Claim(id, token, (int) id(db, "SELECT attempts FROM work WHERE id=?", id)));
        });
    }

    public boolean intent(Claim claim, long now) throws SQLException {
        return transaction(db -> update(db, """
                UPDATE work SET status='INTENT',intent_at=?,error_kind=NULL WHERE id=? AND token=? AND status='CLAIMED' AND lease_until>?
                """, now, claim.id, claim.token, now) == 1);
    }

    public boolean release(Claim claim, long nextRun, String error) throws SQLException {
        return transaction(db -> update(db, """
                UPDATE work SET status='READY',token=NULL,lease_until=NULL,next_run=?,error_kind=?
                WHERE id=? AND token=? AND status='CLAIMED'
                """, nextRun, error, claim.id, claim.token) == 1);
    }

    public boolean accepted(Claim claim, String externalId, long now) throws SQLException {
        return transaction(db -> update(db, """
                UPDATE work SET status='ACCEPTED',external_id=?,token=NULL,lease_until=NULL
                WHERE id=? AND status='INTENT' AND token=? AND lease_until>?
                """, externalId, claim.id, claim.token, now) == 1);
    }

    public boolean complete(Claim claim, String receipt, long now, Long retainUntil) throws SQLException {
        return transaction(db -> update(db, """
                UPDATE work SET status='SUCCEEDED',receipt=?,succeeded_at=?,retain_until=?,token=NULL,lease_until=NULL
                WHERE id=? AND token=? AND status='INTENT' AND lease_until>?
                """, receipt, now, retainUntil, claim.id, claim.token, now) == 1);
    }

    public boolean completeAccepted(long id, String externalId, String receipt, long now, Long retainUntil) throws SQLException {
        return transaction(db -> update(db, """
                UPDATE work SET status='SUCCEEDED',receipt=?,succeeded_at=?,retain_until=?
                WHERE id=? AND status='ACCEPTED' AND external_id=?
                """, receipt, now, retainUntil, id, externalId) == 1);
    }

    public OptionalLong acceptedDownload(String hash, String subscription) throws SQLException {
        return transaction(db -> {
            try (PreparedStatement stmt = prepare(db, """
                    SELECT w.id FROM work w JOIN episode e ON e.id=w.episode_id
                    WHERE w.kind='DOWNLOAD' AND w.status='ACCEPTED' AND w.external_id=? COLLATE NOCASE
                    AND (? IS NULL OR e.subscription_id=?)
                    """, hash, subscription, subscription); ResultSet rows = stmt.executeQuery()) {
                if (!rows.next()) return OptionalLong.empty();
                long result = rows.getLong(1);
                return rows.next() ? OptionalLong.empty() : OptionalLong.of(result);
            }
        });
    }

    public boolean uncertain(Claim claim, String error) throws SQLException {
        return transaction(db -> update(db, """
                UPDATE work SET status='UNKNOWN',error_kind=?,token=NULL,lease_until=NULL
                WHERE id=? AND token=? AND status='INTENT'
                """, error, claim.id, claim.token) == 1);
    }

    public boolean reconcile(long id, String externalId, String evidence) throws SQLException {
        if (evidence == null || evidence.isBlank()) throw new IllegalArgumentException("需要提供核对证据");
        return transaction(db -> update(db, """
                UPDATE work SET status='ACCEPTED',external_id=?,evidence=?
                WHERE id=? AND status='UNKNOWN' AND kind IN ('DOWNLOAD','COPY')
                """, externalId, evidence, id) == 1);
    }

    public boolean cancelReady(long id, String evidence) throws SQLException {
        return transaction(db -> update(db, """
                UPDATE work SET status='CANCELLED',token=NULL,lease_until=NULL,evidence=?
                WHERE id=? AND status IN ('READY','CLAIMED')
                """, evidence, id) == 1);
    }

    public void observeTag(String hash, String tag) throws SQLException {
        transaction(db -> update(db, """
                INSERT INTO history(kind,location,info_hash) SELECT 'QB_TAG',?,?
                WHERE NOT EXISTS (SELECT 1 FROM work WHERE kind='DOWNLOAD' AND status='SUCCEEDED'
                    AND external_id=? COLLATE NOCASE) ON CONFLICT DO NOTHING
                """, hash + "/" + tag, hash, hash));
    }
}
