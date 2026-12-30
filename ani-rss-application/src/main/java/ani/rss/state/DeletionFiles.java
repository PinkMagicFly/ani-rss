package ani.rss.state;

import ani.rss.entity.Ani;
import ani.rss.util.other.TorrentUtil;

import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributeView;
import java.util.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class DeletionFiles {
    record Entry(String root, String path, long size, String identity) {
        boolean present() { return identity != null; }
    }

    static Path resolve(Path root, String child) throws IOException {
        Path path = root.resolve(child);
        if (!root.isAbsolute() || root.getNameCount() == 0 || child.isBlank() || Path.of(child).isAbsolute()
                || child.contains("\\") || child.contains(":") || !path.equals(path.normalize())
                || !path.startsWith(root) || root.equals(path))
            throw new IOException("路径超出许可目录");
        return path;
    }

    static Entry inspect(Path base, String relative) throws IOException {
        return visit(base, resolve(base, relative), null);
    }

    static void remove(Entry expected) throws IOException {
        Path root = Path.of(expected.root);
        Path path = Path.of(expected.path);
        if (!resolve(root, root.relativize(path).toString()).equals(path)) throw new IOException("非法清单");
        visit(root, path, expected);
    }

    private static Entry visit(Path root, Path path, Entry expected) throws IOException {
        try (var stream = Files.newDirectoryStream(path.getRoot())) {
            if (!(stream instanceof SecureDirectoryStream<Path> dir)) throw new IOException("缺少安全目录支持");
            return visit(root, path, expected, dir, 0);
        } catch (NoSuchFileException absent) {
            return new Entry(root.toString(), path.toString(), 0, null);
        }
    }

    private static Entry visit(Path root, Path path, Entry expected, SecureDirectoryStream<Path> dir, int depth)
            throws IOException {
        Path name = path.getName(depth);
        var attrs = dir.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS).readAttributes();
        if (depth + 1 < path.getNameCount()) {
            if (!attrs.isDirectory()) throw new IOException("目录含链接或类型异常");
            try (var child = dir.newDirectoryStream(name, NOFOLLOW_LINKS)) {
                return visit(root, path, expected, child, depth + 1);
            }
        }
        if (!attrs.isRegularFile() || attrs.fileKey() == null) throw new IOException("文件身份不明");
        Entry current = new Entry(root.toString(), path.toString(), attrs.size(),
                path + "|" + attrs.fileKey() + "|" + attrs.lastModifiedTime() + "|" + attrs.creationTime());
        if (expected != null) {
            if (!current.equals(expected)) throw new IOException("文件身份已更改");
            dir.deleteFile(name);
        }
        return current;
    }

    static Set<String> images(Ani a) {
        Set<String> result = new HashSet<>();
        if (a.getCover() != null && !a.getCover().isBlank() && !"cover.png".equals(a.getCover())) {
            String cover = Path.of(a.getCover()).normalize().toString();
            if (!cover.equals(a.getCover()) || cover.startsWith("/") || cover.startsWith(".."))
                throw new IllegalArgumentException("封面路径无效");
            result.add("files/" + cover);
        }
        if (a.getImage() != null) {
            try {
                Path p = Path.of(URI.create(a.getImage()).getPath());
                if (p.getNameCount() >= 2) result.add("img/" + p.subpath(p.getNameCount()-2, p.getNameCount()));
            } catch (RuntimeException ignored) { /* no local URL mapping */ }
        }
        return result;
    }

    static boolean cacheName(String name) {
        return name.matches("(?i)S[0-9]+E[0-9]+(?:[.][0-9]+)?[.]episode|(?:[0-9a-f]{40}|[0-9a-f]{64})[.](?:torrent|txt)");
    }

    static Set<String> caches(Path root, Settings.Batch batch, Set<String> ids, List<String> conflicts)
            throws IOException {
        Set<String> owned = new TreeSet<>(), shared = new HashSet<>();
        Map<Path,Set<String>> dirs = new HashMap<>();
        for (Ani a : batch.subscriptions()) {
            (ids.contains(a.getId()) ? owned : shared).addAll(images(a));
            var dir = TorrentUtil.torrentDirectory(root.toFile(), a).toPath();
            dirs.computeIfAbsent(dir, k -> new HashSet<>()).add(a.getId());
        }
        owned.removeAll(shared);
        for (var entry : dirs.entrySet()) {
            if (Collections.disjoint(ids, entry.getValue())) continue;
            Path dir = entry.getKey();
            if (Files.notExists(dir, NOFOLLOW_LINKS)) continue;
            if (!dir.equals(dir.toRealPath()) || !dir.startsWith(root.resolve("torrents")))
                throw new IOException("缓存目录不安全");
            try (var paths = Files.list(dir)) {
                for (Path path : paths.toList()) {
                    String name = path.getFileName().toString();
                    if (!cacheName(name)) continue;
                    if (!ids.containsAll(entry.getValue())) conflicts.add("共享种子缓存 " + name);
                    else owned.add(root.relativize(path).toString());
                }
            }
        }
        return owned;
    }
}
