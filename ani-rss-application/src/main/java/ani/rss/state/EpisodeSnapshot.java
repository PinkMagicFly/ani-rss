package ani.rss.state;

import java.sql.SQLException;
import java.util.*;

import static ani.rss.state.StateStore.prepare;

/** Read the whole season in one transaction, including unsubmitted attachments and legacy evidence. */
public record EpisodeSnapshot(List<Attempt> attempts, Set<String> tags, Set<String> cache) {
    public record File(long id, String path, String identity, long bytes, String role, Long copy,
                       String status, String error, String external) {}
    public record Attempt(long id, double number, String hash, String state, String reason,
                          double marker, double filename, List<File> files) {
        public boolean uploaded() {
            return !files.isEmpty() && files.stream().allMatch(f -> "SUCCEEDED".equals(f.status));
        }
        public boolean downloaded() { return state.equals("SUCCEEDED"); }
    }

    public Map<StateStore.PreviewKey, StateStore.Evidence> evidence() {
        var result = new HashMap<StateStore.PreviewKey, StateStore.Evidence>();
        for (Attempt d : attempts) {
            if (d.hash == null) continue;
            String status = d.files.stream().noneMatch(f -> f.copy != null) ? "NONE"
                    : d.uploaded() ? "SUCCEEDED"
                    : d.files.stream().anyMatch(f -> "COPY_FAILED".equals(f.error)) ? "FAILED"
                    : d.files.stream().anyMatch(f -> "UNKNOWN".equals(f.status) || "INTENT".equals(f.status)) ? "UNKNOWN"
                    : d.files.stream().anyMatch(f -> "SUCCEEDED".equals(f.status)) ? "PARTIAL"
                    : d.files.stream().anyMatch(f -> "CANCELLED".equals(f.status)) ? "CANCELLED" : "PENDING";
            result.put(new StateStore.PreviewKey(d.number, d.hash), new StateStore.Evidence(d.state, status));
        }
        return result;
    }

    public static EpisodeSnapshot read(StateStore store, String id, int season, String type) throws SQLException {
        return store.transaction(db -> {
            Map<Long, Attempt> attempts = new LinkedHashMap<>();
            try (var query = prepare(db, """
                    SELECT d.id,e.logical_no,lower(c.info_hash),d.status,d.error_kind,c.marker_no,c.filename_no,
                           f.id,f.source_path,f.identity,f.size,f.role,u.id,u.status,u.error_kind,u.external_id
                    FROM episode e JOIN work d ON d.episode_id=e.id AND d.kind='DOWNLOAD'
                    JOIN candidate c ON c.id=d.candidate_id
                    LEFT JOIN media_file f ON f.download_id=d.id
                    LEFT JOIN work u ON u.file_id=f.id AND u.kind='COPY'
                    WHERE e.subscription_id=? AND e.season=? AND e.kind=? ORDER BY d.id,f.id
                    """, id, season, type); var r = query.executeQuery()) {
                while (r.next()) {
                    long key = r.getLong(1);
                    if (!attempts.containsKey(key)) attempts.put(key, new Attempt(key, r.getDouble(2),
                            r.getString(3), r.getString(4), r.getString(5), r.getDouble(6),
                            r.getDouble(7), new ArrayList<>()));
                    if (r.getObject(8) != null) attempts.get(key).files.add(new File(r.getLong(8), r.getString(9),
                            r.getString(10), r.getLong(11), r.getString(12), r.getObject(13) == null ? null : r.getLong(13),
                            r.getString(14), r.getString(15), r.getString(16)));
                }
            }
            Set<String> tags = new HashSet<>(), cache = new HashSet<>();
            try (var query = prepare(db, """
                    SELECT kind,location,lower(info_hash) FROM history
                    WHERE kind='QB_TAG' OR (subscription_id=? AND kind IN ('MARKER','CACHE'))
                    """, id); var r = query.executeQuery()) {
                while (r.next()) {
                    if ("QB_TAG".equals(r.getString(1))) tags.add(r.getString(3));
                    else cache.add(java.nio.file.Path.of(r.getString(2)).getFileName().toString());
                }
            }
            return new EpisodeSnapshot(List.copyOf(attempts.values()), tags, cache);
        });
    }
}
