package ani.rss.state;

import ani.rss.commons.GsonStatic;
import ani.rss.task.RssTask;
import ani.rss.util.other.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** A confirmed group is one ownership boundary. The journal exists only until the final verification. */
public final class SubscriptionDeletion {
    static final String JOURNAL = ".delete-pending.json";
    private static final AtomicBoolean executing = new AtomicBoolean();
    private static final String session = UUID.randomUUID().toString();
    private final Path root;
    private final DeletionClient qb;
    private final boolean live;
    private final java.util.function.Consumer<String> checkpoint;

    public record Preview(Set<String> ids, int tasks, int files, long bytes, int risk, List<String> conflicts,
                          Set<String> protectedFiles, String confirmation) {}
    public record Outcome(String id, String status, String detail) {}
    public record Pending(Set<String> ids, String phase, String confirmation, Set<String> retired) {}
    record Journal(DeletionPlan plan, String phase, Set<String> removed) {}

    SubscriptionDeletion(Path root, DeletionClient qb, boolean live) {
        this(root, qb, live, phase -> {});
    }

    SubscriptionDeletion(Path root, DeletionClient qb, boolean live, java.util.function.Consumer<String> checkpoint) {
        this.checkpoint = checkpoint;
        this.root = root.toAbsolutePath().normalize();
        this.qb = qb;
        this.live = live;
    }

    public static SubscriptionDeletion live() {
        return new SubscriptionDeletion(ConfigUtil.getConfigDir().toPath(), DeletionClient.live(ConfigUtil.CONFIG), true);
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private String token(DeletionPlan p) { return digest(session + GsonStatic.toJson(p)); }

    private Journal read() throws IOException {
        Path file = root.resolve(JOURNAL);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("删除日志不可用");
        return Objects.requireNonNull(GsonStatic.GSON.fromJson(Files.readString(file), Journal.class));
    }

    private Journal write(DeletionPlan plan, String phase, Set<String> removed) throws IOException {
        Journal journal = new Journal(plan, phase, removed);
        LocalFiles.atomicWrite(root.resolve(JOURNAL), GsonStatic.toJson(journal));
        return journal;
    }

    public Pending pending() throws IOException {
        synchronized (LocalFiles.class) {
            Journal j = read();
            var retired = Settings.load(root, new HashSet<>()).retired();
            return j == null ? new Pending(Set.of(), "", "", retired)
                    : new Pending(j.plan.ids(), j.phase, token(j.plan), retired);
        }
    }

    public Preview preview(Set<String> ids) {
        try {
            if (read() != null) return blocked(ids, "有待续办的删除，请先核对");
            var inventory = qb.inventory();
            DeletionPlan p = DeletionPlan.build(root, ids, inventory);
            var entries = p.files().values().stream().filter(DeletionFiles.Entry::present).toList();
            return new Preview(p.ids(), p.tasks().size(), entries.size(), entries.stream().mapToLong(DeletionFiles.Entry::size).sum(),
                    p.risk(), p.conflicts(), p.protectedFiles(), p.conflicts().isEmpty() ? token(p) : "");
        } catch (Exception e) {
            return blocked(ids, "无法核对订阅、qB 或文件身份，请检查连接、路径和链接后重试");
        }
    }

    private Preview blocked(Set<String> ids, String reason) {
        return new Preview(ids, 0, 0, 0, 0, List.of(reason), Set.of(), "");
    }

    private List<Outcome> result(Set<String> ids, String status, String detail) {
        return ids.stream().map(id -> new Outcome(id, status, detail)).toList();
    }

    public List<Outcome> confirm(Set<String> ids, String confirmation, boolean resume) {
        if (!executing.compareAndSet(false, true)) return result(ids, "BLOCKED", "已有删除正在执行");
        try {
            Journal journal = read();
            if (journal != null) {
                if (!resume || !journal.plan.ids().equals(ids) || !token(journal.plan).equals(confirmation))
                    return result(ids, "BLOCKED", "请先核对待办清单");
            } else {
                if (resume) return result(ids, "BLOCKED", "待办已变化，请刷新");
                var inventory = qb.inventory();
                synchronized (AniUtil.class) {
                    synchronized (LocalFiles.class) {
                        var plan = DeletionPlan.build(root, ids, inventory);
                        if (!plan.conflicts().isEmpty() || !token(plan).equals(confirmation))
                            return result(ids, "BLOCKED", "目标或清单已变化，请重新预览");
                        DeletionGate.freeze(ids, plan.hashes());
                        try { journal = write(plan, "QB", new TreeSet<>()); }
                        catch (Exception e) {
                            if (Files.notExists(root.resolve(JOURNAL))) DeletionGate.release();
                            throw e;
                        }
                    }
                }
            }
            finish(journal);
            return result(ids, "DONE", "应用侧已完成，独立快照和外部日志待维护复核");
        } catch (Exception e) {
            if (Files.notExists(root.resolve(JOURNAL)))
                return result(ids, "BLOCKED", "任务在途、清单变化或无法持久化，请核对后重新预览");
            return result(ids, "RETRY", "尚未完成，请核对 qB、文件身份和备份后续办");
        } finally { executing.set(false); }
    }

    public void recover(boolean normal) throws IOException {
        var journal = read();
        if (journal == null) return;
        DeletionGate.freeze(journal.plan.ids(), journal.plan.hashes());
        if (normal) confirm(journal.plan.ids(), token(journal.plan), true);
    }

    private void verify(DeletionPlan plan, Map<String,DeletionClient.Task> inventory, Set<String> removed)
            throws IOException {
        for (String hash : plan.hashes()) {
            var actual = inventory.get(hash);
            if (actual != null && (removed.contains(hash) || !actual.equals(plan.tasks().get(hash))))
                throw new IOException("qB 任务已变化");
        }
        var conflicts = new ArrayList<String>();
        DeletionPlan.checkReferences(inventory, plan.hashes(), plan.files().keySet(), conflicts);
        if (!conflicts.isEmpty()) throw new IOException("共享引用变化");
        var batch = Settings.load(root, new HashSet<>());
        if (!batch.config().getBatchId().equals(plan.batch()) || !DeletionPlan.downloader(batch).equals(plan.downloader()))
            throw new IOException("配置批次变化");
    }

    private void finish(Journal journal) throws Exception {
        var p = journal.plan;
        var removed = journal.removed;
        if ("QB".equals(journal.phase)) {
            for (var hash : p.tasks().keySet()) {
                if (removed.contains(hash)) continue;
                var inventory = qb.inventory();
                verify(p, inventory, removed);
                if (inventory.containsKey(hash)) {
                    try { qb.remove(hash); }
                    catch (RuntimeException uncertain) { /* always reconcile, including after timeout */ }
                    inventory = qb.inventory();
                    if (inventory.containsKey(hash)) throw new IOException("qB 任务未消失");
                }
                removed.add(hash);
                write(p, "QB", removed);
            }
            journal = write(p, "FILES", removed);
        }
        if ("FILES".equals(journal.phase)) {
            verify(p, qb.inventory(), removed);
            for (var entry : p.files().values()) {
                synchronized (LocalFiles.class) {
                    if (entry.root().equals(root.toString()) && live) {
                        String path = root.relativize(Path.of(entry.path())).toString();
                        if (AniUtil.ANI_LIST.stream().anyMatch(a -> !p.ids().contains(a.getId())
                                && DeletionFiles.images(a).contains(path))) throw new IOException("封面共享引用变化");
                    }
                    DeletionFiles.remove(entry);
                }
                if (entry.present()) checkpoint.accept("FILE");
            }
            journal = write(p, "COPIES", removed);
        }
        if ("COPIES".equals(journal.phase)) {
            synchronized (ConfigUtil.class) {
                new DeletionCopies(root, p).clean(Settings.load(root, new HashSet<>()));
            }
            journal = write(p, "STATE", removed);
        }
        verify(p, qb.inventory(), removed);
        synchronized (AniUtil.class) {
            synchronized (LocalFiles.class) {
                var batch = Settings.load(root, new HashSet<>());
                for (var file : p.files().values()) {
                    Path base = Path.of(file.root());
                    if (DeletionFiles.inspect(base, base.relativize(Path.of(file.path())).toString()).present())
                        throw new IOException("仍有残留文件");
                }
                if ("STATE".equals(journal.phase)) {
                    DeletionStore.purge(root, p.ids(), p.hashes(), p.caches());
                    checkpoint.accept("DB");
                    journal = write(p, "JSON", removed);
                }
                if (!"JSON".equals(journal.phase)) throw new IOException("未知删除阶段");
                DeletionCopies.save(root, batch, p.ids());
                checkpoint.accept("JSON");
                if (live) {
                    AniUtil.ANI_LIST.removeIf(a -> p.ids().contains(a.getId()));
                    TorrentUtil.invalidate();
                    RssTask.wakeUp();
                }
                Files.delete(root.resolve(JOURNAL));
                DeletionGate.release();
                LocalFiles.force(root);
            }
        }
    }
}
