package ani.rss.state;

import ani.rss.entity.Ani;
import ani.rss.util.other.TorrentUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;

final class History {
    private static final Pattern MARKER = Pattern.compile("(?i)S[0-9]+E([0-9]+(?:\\.[0-9]+)?)\\.episode");
    private static final Pattern HASH = Pattern.compile("(?i)([0-9a-f]{40}|[0-9a-f]{64})\\.(torrent|txt)");

    static int collect(Path root, List<Ani> subscriptions, StateStore store) throws IOException, SQLException {
        Path torrents = root.resolve("torrents");
        if (!Files.isDirectory(torrents)) return 0;
        Map<Path,String> owners = new HashMap<>();
        for (Ani ani : subscriptions) {
            Path dir = TorrentUtil.torrentDirectory(root.toFile(), ani).toPath();
            owners.merge(dir, ani.getId(), (first, second) -> "");
        }
        try (var paths = Files.walk(torrents)) {
            return store.transaction(db -> {
                int count = 0;
                for (Path path : paths.filter(Files::isRegularFile).toList()) {
                    String owner = owners.getOrDefault(path.getParent(), "");
                    String name = path.getFileName().toString();
                    var marker = MARKER.matcher(name);
                    var hash = HASH.matcher(name);
                    String location = root.relativize(path).toString().replace(java.io.File.separatorChar, '/');
                    count += StateStore.update(db, """
                            INSERT INTO history(kind,location,subscription_id,marker_no,info_hash)
                            VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING
                            """, name.endsWith(".episode") ? "MARKER" : "CACHE", location,
                            owner.isEmpty() ? null : owner, marker.matches() ? marker.group(1) : null,
                            hash.matches() ? hash.group(1).toLowerCase(Locale.ROOT) : null);
                }
                return count;
            });
        }
    }
}
