package ani.rss.state;

import ani.rss.commons.GsonStatic;

import java.sql.SQLException;
import java.util.*;

import static ani.rss.state.StateStore.*;

/** One pause per completed download. File jobs are the durable reference set. */
public record SeedingJournal(StateStore store) {
    public enum Phase { STOPPING, OWNED, STARTING, RELEASED, REVIEW }
    public record Pause(Phase phase, String tag, long added, long since, String reason, int users) {}
    public record Entry(long id, String hash, String directory, int users, Pause pause) {}

    public List<Entry> entries(Long copy) throws SQLException {
        return store.transaction(db -> {
            List<Entry> entries = new ArrayList<>();
            try (var stmt = prepare(db, """
                    SELECT d.id,d.external_id,d.target,
                       sum(c.status IN ('READY','CLAIMED','INTENT','ACCEPTED')),d.pause_owner
                    FROM work d JOIN media_file f ON f.download_id=d.id JOIN work c ON c.file_id=f.id
                    WHERE d.kind='DOWNLOAD' AND d.receipt='QB_COMPLETE' AND c.kind='COPY'
                      AND ((? IS NULL AND d.pause_owner IS NOT NULL
                            AND json_extract(d.pause_owner,'$.phase') IN ('STOPPING','OWNED','STARTING'))
                        OR d.id=(SELECT m.download_id FROM media_file m JOIN work w ON w.file_id=m.id WHERE w.id=?))
                    GROUP BY d.id
                    """, copy, copy); var r = stmt.executeQuery()) {
                while (r.next()) entries.add(new Entry(r.getLong(1), r.getString(2), r.getString(3),
                        r.getInt(4), GsonStatic.GSON.fromJson(r.getString(5), Pause.class)));
            }
            return entries;
        });
    }

    public void record(Entry entry, Pause pause, String previous, long now) throws SQLException {
        store.transaction(db -> {
            String data = GsonStatic.toJson(pause);
            update(db, """
                    UPDATE work SET pause_owner=?,previous_seeding_state=coalesce(previous_seeding_state,?)
                    WHERE id=? AND kind='DOWNLOAD'
                    """, data, previous, entry.id);
            return update(db, "INSERT INTO audit(work_id,status,at,evidence) VALUES(?,?,?,?)",
                    entry.id, "SEED_" + pause.phase, now, data);
        });
    }
}
