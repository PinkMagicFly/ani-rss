package ani.rss.state;

import ani.rss.util.basic.LogUtil;
import ani.rss.util.basic.RenameCacheUtil;
import java.io.*;
import java.nio.file.*;
import java.util.*;

import static ani.rss.state.Settings.*;
import static java.nio.file.StandardCopyOption.*;

/** Rebuild managed copies in isolation. Never install an older batch in the live directory. */
final class DeletionCopies {
    private final Path root;
    private final DeletionPlan plan;
    private final Set<String> terms = new TreeSet<>(Comparator.comparingInt(String::length).reversed().thenComparing(String::compareTo));

    DeletionCopies(Path root, DeletionPlan plan) {
        this.root = root;
        this.plan = plan;
        terms.addAll(plan.ids());
        terms.addAll(plan.hashes());
        for (var file : plan.files().values()) {
            if (root.toString().equals(file.root())) terms.add(root.relativize(Path.of(file.path())).toString());
            else terms.add(Path.of(file.path()).getFileName().toString());
        }
    }

    private void names(Batch batch) {
        for (var a : batch.subscriptions()) if (plan.ids().contains(a.getId())) {
            for (String term : Arrays.asList(a.getTitle(), a.getUrl(), a.getSourceId(), a.getImage(), a.getCover()))
                if (term != null && !term.isBlank() && !term.equals("cover.png")) terms.add(term);
            for (var s : a.getStandbyRssList()) if (s.getUrl() != null && !s.getUrl().isBlank()) terms.add(s.getUrl());
        }
    }

    void clean(Batch live) throws Exception {
        names(live);
        Path stage = root.resolve(".purge-stage");
        if (Files.exists(stage)) LocalFiles.discard(stage);
        for (Path item : children(root)) {
            String name = item.getFileName().toString();
            if (name.startsWith(".export-") || name.startsWith(".write-") && name.endsWith(".tmp"))
                throw new IOException("发现未完成的导出或写入，请核对");
        }
        for (Path path : children(root.resolve("backup"))) {
            if (path.toString().endsWith(".zip")) rewrite(path, stage);
            if (path.toString().endsWith(".part")) throw new IOException("未完成的备份待核对");
        }
        for (Path dir : children(root.resolve(".batches"))) {
            if (Files.exists(dir.resolve("new"))) throw new IOException("存在导入暂存，请核对");
            Path input = dir.resolve("input.zip");
            if (Files.exists(input)) rewrite(input, stage);
            Path before = dir.resolve("before");
            if (Files.isRegularFile(before.resolve(ANI))) {
                if (!before.toRealPath().equals(before)) throw new IOException("历史目录不安全");
                scrub(before);
            }
        }
        synchronized (RenameCacheUtil.class) {
            RenameCacheUtil.close();
            rename(root, plan.hashes());
        }
        for (Path path : children(root.resolve("logs"))) {
            if (!path.getFileName().toString().matches("ani-rss(?:-[0-9]{4}-[0-9]{2}-[0-9]{2})?[.]log")) continue;
            if (!Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("日志存在共享引用");
            // Preserve the appender's inode, offsets and concurrent appends.
            String old = Files.readString(path);
            String value = old;
            for (String term : terms) value = value.replace(term, "*".repeat(term.getBytes(java.nio.charset.StandardCharsets.UTF_8).length));
            if (!old.equals(value)) try (var channel = java.nio.channels.FileChannel.open(path,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var bytes = java.nio.charset.StandardCharsets.UTF_8.encode(value);
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
        }
        LogUtil.LOG_LIST.removeIf(row -> terms.stream().anyMatch(row.getMessage()::contains));
    }

    private static List<Path> children(Path dir) throws IOException {
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        if (!dir.equals(dir.toRealPath())) throw new IOException("副本路径不安全");
        try (var list = Files.list(dir)) {
            var paths = list.toList();
            for (Path p : paths) if (Files.isSymbolicLink(p)) throw new IOException("副本不允许链接");
            return paths;
        }
    }

    private void rewrite(Path zip, Path stage) throws Exception {
        if (!zip.toRealPath().equals(zip)) throw new IOException("备份路径不安全");
        Files.createDirectory(stage);
        try {
            Path work = Files.createDirectory(stage.resolve("data"));
            try (var in = Files.newInputStream(zip)) { Archive.extract(in, work, new HashSet<>()); }
            if (!scrub(work)) return;
            var updated = load(work, new HashSet<>());
            if (updated.legacy()) {
                var store = new StateStore(work);
                store.create(updated.config().getBatchId());
                History.collect(work, updated.subscriptions(), store);
                Files.writeString(work.resolve(CONFIG), configJson(updated.config()));
                Files.writeString(work.resolve(ANI), aniJson(updated.config().getBatchId(), updated.subscriptions(), updated.retired()));
            }
            Path next = stage.resolve("replacement.zip");
            try (var out = Files.newOutputStream(next)) { Archive.snapshot(work, out); }
            Path check = Files.createDirectories(stage.resolve("verify/data"));
            try (var in = Files.newInputStream(next)) { Archive.extract(in, check, new HashSet<>()); }
            Batch verify = load(check, new HashSet<>());
            new StateStore(check).validate(verify.config().getBatchId(), verify.ids());
            if (!verify.ids().equals(updated.ids()) || !Collections.disjoint(verify.ids(), plan.ids()))
                throw new IOException("备份订阅校验失败");
            LocalFiles.force(next);
            Files.move(next, zip, ATOMIC_MOVE, REPLACE_EXISTING);
            LocalFiles.force(zip.getParent());
        } finally {
            LocalFiles.discard(stage);
            if (Files.exists(stage)) throw new IOException("副本暂存未清理");
        }
    }

    private boolean scrub(Path dir) throws Exception {
        Batch batch = load(dir, new HashSet<>());
        boolean related = !Collections.disjoint(batch.ids(), plan.ids());
        if (!related) {
            Set<String> claimed = new HashSet<>();
            for (var a : batch.subscriptions()) claimed.addAll(DeletionFiles.images(a));
            for (String path : plan.caches()) {
                if (claimed.contains(path)) continue;
                var entry = DeletionFiles.inspect(dir, path);
                if (!entry.present()) continue;
                if (path.startsWith("torrents/")) throw new IOException("历史副本有未归属的缓存");
                DeletionFiles.remove(entry);
                related = true;
            }
            if (!related) return false;
        }
        names(batch);
        Set<String> hashes = new TreeSet<>(plan.hashes());
        Set<String> protectedHashes = new HashSet<>();
        List<String> conflicts = new ArrayList<>();
        var caches = DeletionFiles.caches(dir, batch, plan.ids(), conflicts);
        if (!batch.legacy()) {
            var store = new StateStore(dir);
            store.validate(batch.config().getBatchId(), batch.ids());
            var evidence = DeletionStore.read(dir, plan.ids());
            for (var d : evidence.downloads()) if (d.hash() != null)
                (plan.ids().contains(d.owner()) ? hashes : protectedHashes).add(d.hash());
            for (var h : evidence.history()) if (h.owner() != null) {
                if (h.hash() != null) (plan.ids().contains(h.owner()) ? hashes : protectedHashes).add(h.hash());
                if (plan.ids().contains(h.owner()) && h.location().startsWith("torrents/")
                        && DeletionFiles.cacheName(Path.of(h.location()).getFileName().toString())) caches.add(h.location());
            }
        }
        if (!conflicts.isEmpty()) throw new IOException("历史缓存归属冲突");
        hashes.removeAll(protectedHashes);
        for (String cache : caches) DeletionFiles.remove(DeletionFiles.inspect(dir, cache));
        if (!batch.legacy()) {
            Path db = dir.resolve(StateStore.FILE);
            if (!db.toFile().setWritable(true, true)) throw new IOException("历史库只读");
            try { DeletionStore.purge(dir, plan.ids(), hashes, caches); }
            finally { db.toFile().setReadOnly(); }
        }
        rename(dir, hashes);
        save(dir, batch, plan.ids());
        return true;
    }

    static void save(Path dir, Batch batch, Set<String> ids) throws Exception {
        var expected = batch.ids();
        expected.removeAll(ids);
        var list = batch.subscriptions().stream().filter(a -> !ids.contains(a.getId())).toList();
        var retired = new TreeSet<>(batch.retired());
        retired.removeAll(ids);
        String json = batch.legacy() ? ani.rss.commons.GsonStatic.toJson(list)
                : aniJson(batch.config().getBatchId(), list, retired);
        LocalFiles.atomicWrite(dir.resolve(ANI), json);
        Batch result = load(dir, new HashSet<>());
        if (!result.ids().equals(expected)) throw new IOException("订阅清单校验失败");
        if (!batch.legacy()) new StateStore(dir).validate(result.config().getBatchId(), expected);
    }

    private static void rename(Path dir, Set<String> hashes) throws Exception {
        Path file = dir.resolve("database.db");
        if (Files.notExists(file)) return;
        if (!file.toRealPath().equals(file)) throw new IOException("缓存路径不安全");
        try (var db = StateStore.connect(file); var s = db.createStatement()) {
            s.execute("PRAGMA secure_delete=ON");
            for (String hash : hashes)
                StateStore.update(db, "DELETE FROM RENAME_CACHES WHERE lower(K)=? OR lower(V)=?", hash, hash);
            StateStore.integrity(db);
        }
        DeletionStore.checkpoint(file);
    }
}
