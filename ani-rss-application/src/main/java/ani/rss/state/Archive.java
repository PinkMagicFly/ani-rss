package ani.rss.state;

import java.io.*;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;
import java.util.zip.*;

import static ani.rss.state.Settings.*;

final class Archive {
    static final List<String> TREES = List.of("torrents", "files", "img");
    static final List<String> DATABASES = List.of(StateStore.FILE, "database.db");
    static final String MANIFEST = "manifest.json";
    private static final long MAX_BYTES = 4L << 30;

    private static void check(String name) throws IOException {
        String[] parts = name.split("/", -1);
        if (name.contains("\\") || name.contains(":") || name.length() > 4096 || parts.length > 64
                || Arrays.stream(parts).anyMatch(p -> p.isBlank() || p.equals("..") || p.equals("."))
                || !(TREES.contains(parts[0]) || DATABASES.contains(name) || Set.of(CONFIG, ANI, MANIFEST).contains(name))) {
            throw new IOException("备份包含非法路径或未知文件");
        }
    }

    private static DigestInputStream digest(InputStream stream) {
        try {
            return new DigestInputStream(stream, MessageDigest.getInstance("SHA-256"));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static void extract(InputStream input, Path dir, Collection<String> report) throws IOException {
        Path archive = dir.resolveSibling("input.zip");
        Files.copy(input, archive);
        Map<String,String> hashes = new TreeMap<>();
        Set<String> seen = new HashSet<>();
        long remaining = MAX_BYTES;
        byte[] buffer = new byte[65536];
        // ZipFile requires a central directory. ZipInputStream alone accepts truncated archives.
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            if (zip.size() > 100000) throw new IOException("备份文件数过多");
            for (var entries = zip.entries(); entries.hasMoreElements();) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory()) name = name.substring(0, name.length() - 1);
                check(name);
                if (!seen.add(name)) throw new IOException("备份路径重复");
                Path dest = dir.resolve(name);
                if (entry.isDirectory()) {
                    if (!TREES.contains(name.split("/")[0]) || entry.getSize() != 0) throw new IOException("目录无效");
                    Files.createDirectories(dest);
                    continue;
                }
                if (TREES.contains(name) || entry.getSize() > remaining) throw new IOException("备份文件无效或过大");
                Files.createDirectories(dest.getParent());
                CRC32 crc = new CRC32();
                try (var in = digest(zip.getInputStream(entry)); var out = Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW)) {
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        remaining -= n;
                        if (remaining < 0) throw new IOException("备份展开超过限制");
                        crc.update(buffer, 0, n);
                        out.write(buffer, 0, n);
                    }
                    if (!MANIFEST.equals(name)) hashes.put(name, HexFormat.of().formatHex(in.getMessageDigest().digest()));
                }
                if (crc.getValue() != entry.getCrc() || Files.size(dest) != entry.getSize()) throw new IOException("ZIP 校验失败");
            }
        }
        if (!hashes.keySet().containsAll(List.of(CONFIG, ANI))) throw new IOException("备份缺少配置文件");
        if (seen.contains(MANIFEST)) {
            if (!read(dir.resolve(MANIFEST)).equals(ani.rss.commons.GsonStatic.GSON.toJsonTree(hashes))) {
                throw new IOException("备份清单不匹配");
            }
        } else if (hashes.containsKey(StateStore.FILE)) {
            throw new IOException("新版备份缺少校验清单");
        }
        for (String tree : TREES) {
            if (!Files.exists(dir.resolve(tree))) report.add("缺少 " + tree + "，恢复为空目录");
            Files.createDirectories(dir.resolve(tree));
        }
        if (!hashes.containsKey("database.db")) report.add("缺少旧重命名缓存 database.db");
    }

    static void snapshot(Path root, OutputStream output) throws IOException, SQLException {
        Path temp = Files.createTempDirectory(root, ".export-");
        try {
            for (String name : List.of(CONFIG, ANI)) Files.copy(root.resolve(name), temp.resolve(name));
            for (String name : DATABASES) {
                if (!Files.exists(root.resolve(name))) continue;
                try (Connection db = StateStore.connect(root.resolve(name));
                     PreparedStatement stmt = db.prepareStatement("VACUUM INTO ?")) {
                    stmt.setString(1, temp.resolve(name).toAbsolutePath().toString());
                    stmt.execute();
                }
            }
            Settings.Batch batch = Settings.load(temp, new LinkedHashSet<>());
            Files.writeString(temp.resolve(CONFIG), configJson(batch.config()));
            Files.writeString(temp.resolve(ANI), aniJson(batch.config().getBatchId(), batch.subscriptions(), batch.retired()));
            new StateStore(temp).validate(batch.config().getBatchId(), batch.ids());
            Map<String,String> hashes = new TreeMap<>();
            try (ZipOutputStream zip = new ZipOutputStream(output)) {
                for (String name : List.of(CONFIG, ANI, StateStore.FILE, "database.db")) {
                    if (Files.exists(temp.resolve(name))) add(zip, temp, temp.resolve(name), hashes);
                }
                for (String tree : TREES) {
                    Path path = root.resolve(tree);
                    if (!Files.exists(path)) {
                        zip.putNextEntry(new ZipEntry(tree + "/"));
                        zip.closeEntry();
                        continue;
                    }
                    try (var paths = Files.walk(path)) {
                        for (Path item : paths.toList()) add(zip, root, item, hashes);
                    }
                }
                zip.putNextEntry(new ZipEntry(MANIFEST));
                zip.write(ani.rss.commons.GsonStatic.toJson(hashes).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        } finally {
            LocalFiles.discard(temp);
        }
    }

    private static void add(ZipOutputStream zip, Path base, Path path, Map<String,String> hashes) throws IOException {
        String name = base.relativize(path).toString().replace(File.separatorChar, '/');
        check(name);
        if (Files.isSymbolicLink(path)) throw new IOException("备份不允许符号链接");
        if (Files.isDirectory(path)) {
            zip.putNextEntry(new ZipEntry(name + "/"));
        } else {
            if (!Files.isRegularFile(path)) throw new IOException("备份文件类型无效");
            zip.putNextEntry(new ZipEntry(name));
            try (var in = digest(Files.newInputStream(path))) {
                in.transferTo(zip);
                hashes.put(name, HexFormat.of().formatHex(in.getMessageDigest().digest()));
            }
        }
        zip.closeEntry();
    }
}
