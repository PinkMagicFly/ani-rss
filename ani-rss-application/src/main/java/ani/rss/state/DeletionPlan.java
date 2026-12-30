package ani.rss.state;

import ani.rss.commons.GsonStatic;
import ani.rss.service.DownloadCompletion;
import ani.rss.service.DownloadService;
import ani.rss.util.other.TorrentUtil;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;
import static ani.rss.state.DeletionFiles.*;

/** Only evidence from accepted submissions, recorded files or verified legacy payloads can own a download. */
record DeletionPlan(String batch, String downloader, String version, Set<String> ids, Set<String> hashes,
                    Map<String,DeletionClient.Task> tasks, Map<String,Entry> files,
                    Set<String> caches, int risk, List<String> conflicts, Set<String> protectedFiles) {

    static DeletionPlan build(Path root, Set<String> ids, Map<String,DeletionClient.Task> inventory) throws Exception {
        var batch = Settings.load(root, new HashSet<>());
        if (ids.isEmpty() || !batch.ids().containsAll(ids)) throw new IllegalArgumentException("订阅已变化");
        new StateStore(root).validate(batch.config().getBatchId(), batch.ids());
        var evidence = DeletionStore.read(root, ids);
        List<String> conflicts = new ArrayList<>(evidence.conflicts());
        Set<String> hashes = new TreeSet<>(), others = new HashSet<>(), known = new HashSet<>();
        Map<String,Set<Path>> expected = new HashMap<>();
        Set<Path> roots = new HashSet<>();
        var downloads = new DownloadService();
        var targets = batch.subscriptions().stream().filter(a -> ids.contains(a.getId())).toList();
        for (var a : targets) {
            Path dir = Path.of(downloads.getDownloadPath(a, batch.config(), true));
            if (dir.isAbsolute() && dir.getNameCount() > 0 && dir.equals(dir.normalize())) roots.add(dir);
        }
        var caches = DeletionFiles.caches(root, batch, ids, conflicts);
        for (var a : batch.subscriptions()) if (!ids.contains(a.getId())) {
            Path dir = TorrentUtil.torrentDirectory(root.toFile(), a).toPath();
            if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && dir.equals(dir.toRealPath())) {
                try (var list = Files.list(dir)) {
                    for (var item : list.toList()) {
                        String name = item.getFileName().toString();
                        if (!cacheName(name)) continue;
                        var hash = TorrentIdentity.hash(name.split("[.]")[0]);
                        if (hash != null) others.add(hash);
                    }
                }
            }
        }
        for (var h : evidence.history()) {
            String hash = TorrentIdentity.hash(h.hash());
            if (h.owner() != null && !ids.contains(h.owner())) {
                if (hash != null) others.add(hash);
                if (caches.contains(h.location())) conflicts.add("缓存另有归属 " + h.location());
            } else if (h.owner() != null && h.location().startsWith("torrents/")
                    && cacheName(Path.of(h.location()).getFileName().toString())) {
                caches.add(h.location());
                if (hash != null) hashes.add(hash);
            }
        }
        Map<String,Entry> files = new TreeMap<>();
        for (String path : caches) {
            Entry entry = inspect(root, path);
            files.put(entry.path(), entry);
            if (!entry.present() || !path.startsWith("torrents/") || path.endsWith(".episode")) continue;
            var file = Path.of(entry.path()).toFile();
            String hash = TorrentIdentity.hash(file.getName().split("[.]")[0]);
            if (hash == null || !hash.equals(TorrentUtil.payloadHash(file))) conflicts.add("缓存内容不符 " + path);
            else { hashes.add(hash); known.add(hash); }
        }
        for (var d : evidence.downloads()) {
            String hash = TorrentIdentity.hash(d.hash());
            if (!ids.contains(d.owner())) {
                if (hash != null) others.add(hash);
                continue;
            }
            if (hash == null) {
                if (d.status() != null) conflicts.add("缺少可靠的下载 hash");
                continue;
            }
            hashes.add(hash);
            if ("UNKNOWN".equals(d.status()) && !inventory.containsKey(hash))
                conflicts.add("qB 投递结果未知 " + hash);
            if ("UNKNOWN".equals(d.status()) || "ACCEPTED".equals(d.status()) || "SUCCEEDED".equals(d.status())) {
                if (d.external() != null && !hash.equalsIgnoreCase(d.external()))
                    conflicts.add("下载回执与候选不符 " + hash);
                if (d.target() != null) expected.computeIfAbsent(hash, k -> new HashSet<>()).add(Path.of(d.target()));
            }
        }
        for (var h : evidence.history()) {
            if (h.owner() != null || !hashes.contains(Objects.toString(h.hash(), ""))) continue;
            if ("CACHE".equals(h.kind()) && !caches.contains(h.location()))
                conflicts.add("旧缓存归属不明 " + h.location());
            if ("COLLECTION_INTENT".equals(h.kind()) && !expected.containsKey(h.hash()))
                conflicts.add("合集投递尚未核对 " + h.hash());
        }
        for (var m : evidence.media()) {
            if (!ids.contains(m.owner())) continue;
            Path base = Path.of(m.directory());
            if (!permitted(base, roots, batch)) {
                conflicts.add("原下载目录不在许可范围 " + base);
                continue;
            }
            Entry entry = inspect(base, m.relative());
            if (!entry.path().equals(m.source()) || entry.present() && (entry.size() != m.size()
                    || !DownloadCompletion.matches(m.identity(), entry.identity())))
                conflicts.add("已登记文件身份不符 " + m.relative());
            files.put(entry.path(), entry);
        }
        Map<String,DeletionClient.Task> tasks = new TreeMap<>();
        for (String hash : hashes) {
            if (others.contains(hash)) conflicts.add("其他订阅也引用此 hash " + hash);
            var task = inventory.get(hash);
            if (task == null) continue;
            Path directory = Path.of(task.directory());
            if (task.added() <= 0 || !permitted(directory, roots, batch)
                    || !(expected.getOrDefault(hash, Set.of()).contains(directory)
                    || roots.contains(directory) && (known.contains(hash) || expected.containsKey(hash)))) {
                conflicts.add("无法核对 qB 任务来源或路径 " + hash);
                continue;
            }
            tasks.put(hash, task);
            Set<String> seen = new HashSet<>();
            paths(task, (base, name) -> {
                try {
                    if (!permitted(base, roots, batch)) {
                        conflicts.add("请先核对临时下载目录 " + base);
                        return;
                    }
                    Entry entry = inspect(base, name);
                    String original = name.endsWith(".!qB") ? name.substring(0, name.length()-4) : name;
                    if (entry.present() && (!seen.add(original) || entry.size() > task.files().getOrDefault(original, 0L)))
                        conflicts.add("下载残片或文件大小不符 " + name);
                    files.putIfAbsent(entry.path(), entry);
                } catch (IOException e) {
                    conflicts.add("文件路径或链接异常 " + name);
                }
            });
        }
        for (var entry : files.values()) {
            Path path = Path.of(entry.path());
            if (path.startsWith(root) && !caches.contains(root.relativize(path).toString())) {
                Path relative = root.relativize(path);
                if (relative.getNameCount() == 1 || Set.of("torrents", "logs", "files", "img", "backup", ".batches")
                        .contains(relative.getName(0).toString())) conflicts.add("下载路径与应用数据重叠");
            }
        }
        for (var m : evidence.media())
            if (!ids.contains(m.owner()) && files.containsKey(m.source())) conflicts.add("文件另有归属 " + m.relative());
        checkReferences(inventory, hashes, files.keySet(), conflicts);
        Set<String> samples = new TreeSet<>();
        for (Path dir : roots) {
            if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) continue;
            if (!dir.equals(dir.toRealPath())) throw new IOException("下载目录含链接");
            try (var list = Files.list(dir)) {
                for (Path p : list.filter(p -> !files.containsKey(p.toString())).limit(20).toList())
                    samples.add(p.toString());
            }
        }
        boolean legacy = (caches.stream().anyMatch(s -> s.startsWith("torrents/"))
                || targets.stream().anyMatch(a -> a.getCurrentEpisodeNumber() != null && a.getCurrentEpisodeNumber() > 0))
                && expected.isEmpty();
        if (legacy) for (String sample : samples)
            conflicts.add("旧下载来源不明，请人工核对 " + sample);
        for (var t : inventory.values())
            if (legacy && roots.contains(Path.of(t.directory())) && !tasks.containsKey(t.hash()) && !others.contains(t.hash()))
                conflicts.add("旧下载归属不明 " + t.hash());
        String version = SubscriptionDeletion.digest(GsonStatic.toJson(List.of(targets, batch.config(),
                evidence.downloads().stream().filter(d -> ids.contains(d.owner())).toList(),
                evidence.media().stream().filter(m -> ids.contains(m.owner())).toList())));
        return new DeletionPlan(batch.config().getBatchId(), downloader(batch), version, new TreeSet<>(ids), hashes, tasks, files,
                caches, evidence.unconfirmed(), conflicts, samples);
    }

    static String downloader(Settings.Batch batch) {
        var config = batch.config();
        return SubscriptionDeletion.digest(GsonStatic.toJson(Arrays.asList(config.getDownloadToolType(),
                config.getDownloadToolHost(), config.getDownloadToolUsername(), config.getDownloadPathTemplate(),
                config.getOvaDownloadPathTemplate())));
    }

    private static boolean permitted(Path base, Set<Path> roots, Settings.Batch batch) {
        if (!base.isAbsolute() || base.getNameCount() == 0 || !base.equals(base.normalize())) return false;
        if (roots.contains(base)) return true;
        for (String template : Arrays.asList(batch.config().getDownloadPathTemplate(), batch.config().getOvaDownloadPathTemplate())) {
            if (template == null || !template.contains("${")) continue;
            String prefix = template.substring(0, template.indexOf("${"));
            Path parent = Path.of(prefix);
            if (prefix.endsWith("/") && parent.isAbsolute() && parent.getNameCount() > 0 && base.startsWith(parent))
                return true;
        }
        return false;
    }

    private static void paths(DeletionClient.Task task, BiConsumer<Path,String> visitor) {
        Set<String> dirs = new HashSet<>();
        dirs.add(task.directory());
        if (!task.temporary().isBlank()) dirs.add(task.temporary());
        for (String dir : dirs) for (String name : task.files().keySet()) {
            visitor.accept(Path.of(dir), name);
            visitor.accept(Path.of(dir), name + ".!qB");
        }
    }

    static void checkReferences(Map<String,DeletionClient.Task> inventory, Set<String> hashes, Set<String> paths,
                                List<String> conflicts) {
        for (var task : inventory.values()) if (!hashes.contains(task.hash()))
            paths(task, (base, name) -> {
                var path = base.resolve(name);
                try {
                    if (paths.contains(path.normalize().toString()) || Files.exists(path) && paths.contains(path.toRealPath().toString()))
                        conflicts.add("其他 qB 任务仍引用 " + name);
                } catch (IOException e) { conflicts.add("无法核对共享引用 " + name); }
            });
    }
}
