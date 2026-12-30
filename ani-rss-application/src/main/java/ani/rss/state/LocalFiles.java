package ani.rss.state;

import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.util.basic.RenameCacheUtil;
import ani.rss.util.other.ConfigUtil;
import com.google.gson.JsonElement;
import lombok.extern.slf4j.Slf4j;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

import static ani.rss.state.Settings.*;
import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.StandardOpenOption.*;

/** One writer per config directory. All disk mutations and snapshots share this monitor. */
@Slf4j
public final class LocalFiles {
    private static final String JOURNAL = ".switch";
    private static final String BATCHES = ".batches";
    private static final List<String> MEMBERS = List.of(CONFIG, ANI, StateStore.FILE, "state.db-wal", "state.db-shm",
            "state.db-journal", "database.db", "database.db-wal", "database.db-shm", "database.db-journal",
            "torrents", "files", "img");
    private final Path root;

    public LocalFiles(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public static LocalFiles live() {
        return new LocalFiles(ConfigUtil.getConfigDir().toPath());
    }

    public interface Runtime {
        void pause();
        void reload() throws Exception;
        void resume();
        default void halt() {}
    }

    public static void atomicWrite(Path dest, String content) throws IOException {
        Path temp = Files.createTempFile(dest.getParent(), ".write-", ".tmp");
        try {
            Files.writeString(temp, content, TRUNCATE_EXISTING, SYNC);
            Files.move(temp, dest, ATOMIC_MOVE, REPLACE_EXISTING);
            force(dest.getParent());
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void force(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, Files.isDirectory(path) ? READ : WRITE)) {
            channel.force(true);
        }
    }

    static void discard(Path dir) {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException e) {
            log.warn("临时目录未清理 {}", dir.getFileName());
        }
    }

    private void ensureWritable(String batch) throws IOException {
        if (Files.exists(root.resolve(JOURNAL))) throw new IOException("配置切换尚未完成");
        try {
            new StateStore(root).checkBatch(batch);
        } catch (SQLException e) {
            throw new IOException("任务库版本或批次错误，停止写入", e);
        }
    }

    public void saveConfig(Config config) {
        synchronized (LocalFiles.class) {
            try {
                ensureWritable(config.getBatchId());
                checkDeletion();
                checkBatch(root.resolve(CONFIG), config.getBatchId());
                atomicWrite(root.resolve(CONFIG), configJson(config));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    public void saveSubscriptions(String batch, List<Ani> subscriptions) {
        synchronized (LocalFiles.class) {
            try {
                ensureWritable(batch);
                Path path = root.resolve(ANI);
                var old = checkBatch(path, batch);
                Set<String> retired = new TreeSet<>();
                for (JsonElement id : old.getAsJsonArray("retiredIds")) retired.add(id.getAsString());
                Map<String,Long> active = new HashMap<>();
                for (Ani ani : subscriptions) {
                    SubscriptionRules.initialize(ani);
                    ani.setFormBatch(batch);
                    if (active.put(ani.getId(), ani.getRuleRevision()) != null || retired.contains(ani.getId())) {
                        throw new IOException("订阅 ID 冲突");
                    }
                    if (ani.getUpload() == null || ani.getMessage() == null) throw new IOException("订阅缺少上传或消息开关");
                }
                for (JsonElement item : old.getAsJsonArray("subscriptions")) {
                    String id = item.getAsJsonObject().get("id").getAsString();
                    if (!active.containsKey(id)) throw new IOException("移除订阅需要明确确认");
                    else if (active.get(id) < item.getAsJsonObject().get("ruleRevision").getAsLong()) {
                        throw new IOException("禁止覆盖新版本订阅规则");
                    }
                }
                atomicWrite(path, aniJson(batch, subscriptions, retired));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private void checkDeletion() throws IOException {
        if (!Files.notExists(root.resolve(SubscriptionDeletion.JOURNAL)))
            throw new IOException("请先续办删除");
    }

    private Path staging() throws IOException {
        Path folder = root.resolve(BATCHES).resolve(UUID.randomUUID().toString());
        Files.createDirectories(folder.resolve("before"));
        if (folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(folder, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
        return Files.createDirectory(folder.resolve("new"));
    }

    public void startup() throws Exception {
        synchronized (LocalFiles.class) {
            Files.createDirectories(root);
            recover();
            Set<String> report = new LinkedHashSet<>();
            if (Files.exists(root.resolve(StateStore.FILE))) {
                Batch batch = load(root, report);
                if (batch.legacy()) throw new IOException("旧 JSON 与已有 state.db 不匹配");
                StateStore store = new StateStore(root);
                store.validate(batch.config().getBatchId(), batch.ids());
                store.restart();
                return;
            }
            for (String suffix : List.of("-shm", "-wal", "-journal")) {
                if (Files.exists(root.resolve(StateStore.FILE + suffix))) throw new IOException("发现孤立的 state.db 附属文件");
            }
            Path stage = staging();
            try {
                if (Files.exists(root.resolve(CONFIG))) {
                    Files.copy(root.resolve(CONFIG), stage.resolve(CONFIG));
                } else {
                    if (Files.exists(root.resolve(ANI))) throw new IOException("缺少 config.v2.json");
                    Files.writeString(stage.resolve(CONFIG), ani.rss.commons.GsonStatic.toJson(ConfigUtil.defaults().setUploadSettings(null).setMessageSettings(null)));
                }
                if (Files.exists(root.resolve(ANI))) Files.copy(root.resolve(ANI), stage.resolve(ANI));
                else {
                    if (Files.exists(root.resolve("torrents"))) throw new IOException("已有种子缓存但缺少 ani.v2.json");
                    Files.writeString(stage.resolve(ANI), "[]");
                }
                prepare(stage, root, report);
                install(stage, List.of(CONFIG, ANI, StateStore.FILE), null);
                log.info("配置升级 {}", report);
            } finally {
                cleanup(stage);
            }
        }
    }

    private void cleanup(Path stage) {
        if (Files.exists(root.resolve(JOURNAL))) return;
        Path folder = stage.getParent();
        if (!Files.exists(folder.resolve("committed"))) discard(folder);
        else {
            discard(stage);
            Path zip = folder.resolve("input.zip");
            if (Files.exists(zip)) zip.toFile().setReadOnly();
        }
    }

    private void prepare(Path stage, Path evidence, Set<String> report) throws Exception {
        Batch batch = load(stage, report);
        StateStore store = new StateStore(stage);
        String batchId = batch.config().getBatchId();
        if (batch.legacy()) {
            if (Files.exists(stage.resolve(StateStore.FILE))) throw new IOException("旧 JSON 与 state.db 不匹配");
            store.create(batchId);
            int count = History.collect(evidence, batch.subscriptions(), store);
            report.add("缺少 state.db，历史待确认 " + count + " 条，不生成任务");
        } else {
            store.validate(batchId, batch.ids());
            String newId = UUID.randomUUID().toString();
            store.transaction(db -> StateStore.update(db, "UPDATE metadata SET batch_id=?", newId));
            batch.config().setBatchId(newId);
            store.restart();
        }
        Path cache = stage.resolve("database.db");
        if (Files.exists(cache)) {
            try (Connection db = StateStore.connect(cache); Statement stmt = db.createStatement()) {
                StateStore.integrity(db);
                stmt.executeQuery("SELECT K,V FROM RENAME_CACHES LIMIT 0").close();
            }
        }
        Files.writeString(stage.resolve(CONFIG), configJson(batch.config()));
        Files.writeString(stage.resolve(ANI), aniJson(batch.config().getBatchId(), batch.subscriptions(), batch.retired()));
        Batch verify = load(stage, report);
        store.validate(verify.config().getBatchId(), verify.ids());
        report.add("订阅 " + verify.subscriptions().size() + " 条");
        Files.write(stage.resolveSibling("report.txt"), report);
    }

    public String restore(InputStream input, Runtime runtime) throws Exception {
        DeletionGate.startImport();
        try {
            return restoreBatch(input, runtime);
        } finally {
            DeletionGate.finishImport();
        }
    }

    private String restoreBatch(InputStream input, Runtime runtime) throws Exception {
        checkDeletion();
        Path stage = staging();
        Set<String> report = new LinkedHashSet<>();
        try {
            Archive.extract(input, stage, report);
            prepare(stage, stage, report);
            runtime.pause();
            try {
                synchronized (LocalFiles.class) {
                    if (Files.exists(root.resolve(JOURNAL))) throw new IOException("存在未恢复的切换日志");
                    checkDeletion();
                    RenameCacheUtil.close();
                    install(stage, MEMBERS, runtime);
                }
            } finally {
                if (Files.exists(root.resolve(JOURNAL))) runtime.halt();
                else runtime.resume();
            }
            return String.join("，", report);
        } finally {
            cleanup(stage);
        }
    }

    private void install(Path stage, List<String> members, Runtime runtime) throws Exception {
        Path folder = stage.getParent();
        Path before = folder.resolve("before");
        Path journal = root.resolve(JOURNAL);
        List<String> plan = new ArrayList<>();
        for (String name : members) {
            if (Files.isSymbolicLink(root.resolve(name))) throw new IOException("配置目录含符号链接");
            plan.add((Files.exists(root.resolve(name)) ? "+" : "-") + name);
        }
        Files.write(folder.resolve("plan"), plan);
        try (var paths = Files.walk(folder)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) force(path);
        }
        force(folder.getParent());
        atomicWrite(journal, folder.getFileName().toString());
        boolean reloading = false;
        try {
            for (String name : members) {
                Path live = root.resolve(name);
                if (Files.exists(live)) {
                    Files.move(live, before.resolve(name), ATOMIC_MOVE);
                    force(before);
                    force(root);
                }
                if (Files.exists(stage.resolve(name))) {
                    Files.move(stage.resolve(name), live, ATOMIC_MOVE);
                    force(root);
                    force(stage);
                }
            }
            if (runtime != null) {
                reloading = true;
                runtime.reload();
            }
            Files.move(journal, folder.resolve("committed"), ATOMIC_MOVE);
        } catch (Exception failed) {
            recover();
            if (reloading) runtime.reload();
            throw failed;
        }
        force(root);
        force(folder);
        for (String name : List.of(CONFIG, ANI, StateStore.FILE, "database.db")) {
            Path original = before.resolve(name);
            if (Files.isRegularFile(original)) original.toFile().setReadOnly();
        }
    }

    // Rollback is itself restartable. A consumed "before" entry is already back in place.
    void recover() throws IOException {
        Path journal = root.resolve(JOURNAL);
        if (!Files.exists(journal)) return;
        Path folder = root.resolve(BATCHES).resolve(UUID.fromString(Files.readString(journal)).toString());
        for (String row : Files.readAllLines(folder.resolve("plan"))) {
            String name = row.substring(1);
            if (!MEMBERS.contains(name)) throw new IOException("恢复清单无效");
            Path old = folder.resolve("before").resolve(name);
            Path live = root.resolve(name);
            if (!Files.exists(old) && row.startsWith("+")) continue;
            if (Files.exists(live)) {
                Files.move(live, folder.resolve("new").resolve(name), ATOMIC_MOVE);
                force(root);
            }
            if (Files.exists(old)) {
                Files.move(old, live, ATOMIC_MOVE);
                force(root);
                force(old.getParent());
            }
        }
        Files.delete(journal);
        force(root);
    }

    public void snapshot(OutputStream output) throws IOException {
        synchronized (LocalFiles.class) {
            synchronized (RenameCacheUtil.class) {
                try {
                    checkDeletion();
                    Archive.snapshot(root, output);
                } catch (SQLException e) {
                    throw new IOException("备份数据库失败", e);
                }
            }
        }
    }
}
