package ani.rss.download;

import ani.rss.commons.GsonStatic;
import ani.rss.entity.Config;
import ani.rss.entity.TorrentsInfo;
import ani.rss.util.basic.HttpReq;
import com.google.gson.JsonArray;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Unfiltered qB inventory. Failed, partial and malformed replies must never mean "unused". */
public record QbSnapshot(Map<String, Torrent> torrents) {
    public record Torrent(String hash, Path directory, String state, long added, Set<String> tags, String temporary) {
        public boolean seeding() { return Set.of("uploading", "stalledUP").contains(state); }
        public boolean paused() { return Set.of("stoppedUP", "pausedUP").contains(state); }
        public TorrentsInfo info() { return new TorrentsInfo().setHash(hash); }
    }

    public static QbSnapshot read(Config config) {
        if (!"qBittorrent".equals(config.getDownloadToolType())) throw new IllegalStateException();
        return HttpReq.get(config.getDownloadToolHost() + "/api/v2/torrents/info")
                .setFollowRedirects(false).thenFunction(response -> {
                    if (response.getStatus() != 200) throw new IllegalStateException();
                    Map<String, Torrent> torrents = new HashMap<>();
                    for (var item : GsonStatic.fromJson(response.body(), JsonArray.class)) {
                        var row = item.getAsJsonObject();
                        String hash = row.get("hash").getAsString().toLowerCase(Locale.ROOT);
                        Path directory = Path.of(row.get("save_path").getAsString());
                        if (!hash.matches("[0-9a-f]{40}|[0-9a-f]{64}") || !directory.isAbsolute()
                                || !directory.equals(directory.normalize())) throw new IllegalArgumentException();
                        var torrent = new Torrent(hash, directory, row.get("state").getAsString(),
                                row.get("added_on").getAsLong(), new HashSet<>(Arrays.asList(
                                row.get("tags").getAsString().split(", *"))),
                                row.has("download_path") ? row.get("download_path").getAsString() : "");
                        if (torrents.put(hash, torrent) != null) throw new IllegalStateException();
                    }
                    return new QbSnapshot(Map.copyOf(torrents));
                });
    }

    public boolean referenced(String hash, Path source, Config config) throws IOException {
        if (torrents.containsKey(hash.toLowerCase(Locale.ROOT))) return true;
        for (Torrent torrent : torrents.values()) {
            if (!torrent.temporary.isBlank() && source.startsWith(Path.of(torrent.temporary).toRealPath())) return true;
            Path root = torrent.directory.toRealPath();
            if (!source.startsWith(root)) continue;
            var files = qBittorrent.files(torrent.info(), false, config);
            if (files.isEmpty()) throw new IOException("qB 清单不完整");
            for (var file : files) {
                Path name = Path.of(file.getName());
                if (name.isAbsolute() || name.toString().isBlank() || !name.normalize().equals(name))
                    throw new IOException("qB 路径无效");
                Path path = root.resolve(name);
                if (source.equals(path) || java.nio.file.Files.exists(path) && source.equals(path.toRealPath()))
                    return true;
            }
        }
        return false;
    }
}
