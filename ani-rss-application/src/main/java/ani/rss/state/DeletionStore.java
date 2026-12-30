package ani.rss.state;

import java.nio.file.*;
import java.sql.*;
import java.util.*;

import static ani.rss.state.StateStore.*;

final class DeletionStore {
    record Download(String owner, String hash, String target, String status, String external, String receipt) {}
    record Media(String owner, String directory, String relative, String source, long size, String identity) {}
    record Legacy(String owner, String location, String hash, String kind) {}
    record Evidence(List<Download> downloads, List<Media> media, List<Legacy> history,
                    List<String> conflicts, int unconfirmed) {}

    static Evidence read(Path root, Set<String> ids) throws SQLException {
        return new StateStore(root).transaction(db -> {
            List<Download> downloads = new ArrayList<>();
            List<Media> media = new ArrayList<>();
            List<Legacy> history = new ArrayList<>();
            List<String> conflicts = new ArrayList<>();
            int risk = 0;
            try (Statement s = db.createStatement()) {
                try (var r = s.executeQuery("""
                        SELECT e.subscription_id,c.info_hash,w.target,w.status,w.external_id,w.receipt
                        FROM candidate c JOIN episode e ON e.id=c.episode_id
                        LEFT JOIN work w ON w.candidate_id=c.id AND w.kind='DOWNLOAD' ORDER BY c.id,w.id
                        """)) {
                    while (r.next()) downloads.add(new Download(r.getString(1),r.getString(2),r.getString(3),
                            r.getString(4),r.getString(5),r.getString(6)));
                }
                try (var r = s.executeQuery("""
                        SELECT e.subscription_id,d.target,f.relative_path,f.source_path,f.size,f.identity,
                               coalesce(c.status='SUCCEEDED',0)
                        FROM media_file f JOIN episode e ON e.id=f.episode_id JOIN work d ON d.id=f.download_id
                        LEFT JOIN work c ON c.file_id=f.id AND c.kind='COPY' ORDER BY f.id
                        """)) {
                    while (r.next()) {
                        media.add(new Media(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                                r.getLong(5),r.getString(6)));
                        if (ids.contains(r.getString(1)) && !r.getBoolean(7)) risk++;
                    }
                }
                try (var r = s.executeQuery("SELECT subscription_id,location,info_hash,kind FROM history ORDER BY kind,location")) {
                    while (r.next()) history.add(new Legacy(r.getString(1),r.getString(2),r.getString(3),r.getString(4)));
                }
                try (var r = s.executeQuery("""
                        SELECT e.subscription_id,w.id,w.kind FROM work w JOIN episode e ON e.id=w.episode_id
                        WHERE w.status IN ('CLAIMED','INTENT') OR (w.kind='COPY' AND
                         (w.status='ACCEPTED' OR (w.status='UNKNOWN' AND coalesce(w.error_kind,'')!='COPY_FAILED'
                           AND (w.external_id IS NOT NULL OR coalesce(w.error_kind,'') NOT IN
                             ('POLICY_REQUIRED','UPLOAD_DISABLED','AUTH_REJECTED','RATE_LIMITED')))))
                        """)) {
                    while (r.next()) if (ids.contains(r.getString(1)))
                        conflicts.add(r.getString(3) + " #" + r.getLong(2) + " 在途或结果未知，请先在任务页核对");
                }
            }
            return new Evidence(downloads, media, history, conflicts, risk);
        });
    }

    static void purge(Path root, Set<String> ids, Set<String> hashes, Set<String> locations) throws SQLException {
        if (Files.notExists(root.resolve(FILE))) return;
        new StateStore(root).transaction(db -> {
            try (var s = db.createStatement()) {
                s.execute("PRAGMA secure_delete=ON");
                s.execute("CREATE TEMP TABLE owners(id TEXT PRIMARY KEY)");
                for (String id : ids) update(db, "INSERT INTO owners VALUES(?)", id);
                s.execute("CREATE TEMP TABLE episodes AS SELECT id FROM episode WHERE subscription_id IN owners");
                s.execute("CREATE TEMP TABLE candidates AS SELECT id FROM candidate WHERE episode_id IN episodes");
                s.execute("CREATE TEMP TABLE jobs AS SELECT id FROM work WHERE episode_id IN episodes");
                s.execute("CREATE TEMP TABLE media AS SELECT id FROM media_file WHERE episode_id IN episodes");
                s.execute("DELETE FROM audit WHERE work_id IN jobs");
                s.execute("DELETE FROM work WHERE id IN jobs AND kind!='DOWNLOAD'");
                s.execute("DELETE FROM media_file WHERE id IN media");
                s.execute("DELETE FROM work WHERE id IN jobs");
                s.execute("DELETE FROM alias WHERE candidate_id IN candidates");
                s.execute("DELETE FROM candidate WHERE id IN candidates");
                s.execute("DELETE FROM episode WHERE id IN episodes");
                s.execute("DELETE FROM history WHERE subscription_id IN owners");
                for (String path : locations)
                    update(db, "DELETE FROM history WHERE subscription_id IS NULL AND kind IN ('MARKER','CACHE') AND location=?", path);
                for (String hash : hashes)
                    update(db, """
                            DELETE FROM history WHERE subscription_id IS NULL AND kind IN ('QB_TAG','COLLECTION_INTENT')
                            AND lower(info_hash)=? AND NOT EXISTS(SELECT 1 FROM candidate WHERE info_hash=?)
                            AND NOT EXISTS(SELECT 1 FROM history WHERE lower(info_hash)=? AND subscription_id IS NOT NULL)
                            """, hash, hash, hash);
                if (id(db, """
                        SELECT EXISTS(SELECT 1 FROM episode WHERE id IN episodes UNION ALL
                        SELECT 1 FROM work WHERE id IN jobs UNION ALL SELECT 1 FROM audit WHERE work_id IN jobs UNION ALL
                        SELECT 1 FROM media_file WHERE id IN media UNION ALL SELECT 1 FROM candidate WHERE id IN candidates
                        UNION ALL SELECT 1 FROM alias WHERE candidate_id IN candidates UNION ALL
                        SELECT 1 FROM history WHERE subscription_id IN owners)
                        """) != 0) throw new SQLException("关联记录未清空");
                integrity(db);
            }
            return null;
        });
        checkpoint(root.resolve(FILE));
    }

    static void checkpoint(Path file) throws SQLException {
        try (var db = connect(file); var s = db.createStatement();
             var r = s.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            if (!r.next() || r.getInt(1) != 0) throw new SQLException("WAL 仍被占用");
        }
    }
}
