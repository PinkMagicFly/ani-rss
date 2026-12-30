package ani.rss.state;

import ani.rss.controller.AniController;
import ani.rss.service.DownloadCompletion;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

import static ani.rss.state.Settings.*;
import static org.junit.jupiter.api.Assertions.*;

class DeletionTests {
    static final String A = "sample-series", B = "sample-ova", H = "a".repeat(40), OTHER = "b".repeat(40);
    @TempDir Path root;
    Path media, video, control;
    LocalFiles files;
    StateStore store;
    SubscriptionDeletion deletion;
    final Fake qb = new Fake();
    final LocalFiles.Runtime runtime = new LocalFiles.Runtime() {
        public void pause() {}
        public void resume() {}
        public void reload() {}
    };
    class Fake implements DeletionClient {
        Map<String,Task> tasks = new TreeMap<>();
        int calls;
        boolean offline, fail, timeout, disconnect;
        public Map<String,Task> inventory() {
            if (offline) throw new IllegalStateException();
            return Map.copyOf(tasks);
        }
        public void remove(String hash) {
            assertTrue(Files.exists(root.resolve(SubscriptionDeletion.JOURNAL)));
            assertTrue(DeletionGate.blocked(hash));
            assertEquals(H, hash);
            calls++;
            if (!fail) tasks.remove(hash);
            if (disconnect) offline = true;
            if (timeout) throw new IllegalStateException();
        }
    }
    @BeforeEach void init() throws Exception {
        files = new LocalFiles(root);
        try (var in = Files.newInputStream(RecoveryTests.ZIP)) { files.restore(in, runtime); }
        var batch = batch();
        media = Files.createDirectory(root.resolve("samples"));
        video = Files.writeString(media.resolve("renamed.mkv"), "video");
        control = Files.writeString(media.resolve("unrelated"), "control");
        var cover = Files.writeString(root.resolve("files/both.png"), "shared");
        for (var a : batch.subscriptions().subList(0,2))
            a.setCover(cover.getFileName().toString()).setCustomDownloadPath(true).setDownloadPath(media.toString());
        files.saveSubscriptions(batch.config().getBatchId(), batch.subscriptions());
        store = new StateStore(root);
        qb.tasks.put(OTHER, task(OTHER, Map.of("unrelated",7L)));
        deletion = new SubscriptionDeletion(root, qb, false);
    }
    @AfterEach void close() { DeletionGate.release(); }
    Batch batch() throws Exception { return load(root, new HashSet<>()); }
    DeletionClient.Task task(String hash, Map<String,Long> names) {
        return new DeletionClient.Task(hash, 100, media.toString(), "", names);
    }
    int count(String table) throws Exception {
        return store.transaction(db -> (int) StateStore.id(db, "SELECT count(*) FROM " + table));
    }
    long seed(String owner) throws Exception {
        long episode = store.episode(owner, 2, "TV", BigDecimal.ONE);
        long candidate = store.candidate(episode, "backup", H, H, BigDecimal.TEN, -9, "BOTH", List.of("test-alias"));
        long job = store.enqueue(StateStore.Kind.DOWNLOAD, owner, episode, "v", candidate, null, media.toString());
        var claim = store.claim(job, 10, 5000).orElseThrow();
        assertTrue(store.intent(claim, 11));
        assertTrue(store.accepted(claim, H, 12));
        qb.tasks.put(H, task(H, Map.of("renamed.mkv",5L,"part.bin",300L,"sub.ass",4L)));
        return job;
    }
    long record() throws Exception {
        long job = seed(A);
        String identity = DownloadCompletion.identity(video, 5, Files.readAttributes(video, BasicFileAttributes.class));
        long file = store.registerFile(job, "VIDEO", "renamed.mkv", 5, identity, null, video.toString());
        long ep = store.episode(A, 2, "TV", BigDecimal.ONE);
        store.enqueue(StateStore.Kind.MESSAGE, "message", ep, "v", null, file, null);
        store.enqueue(StateStore.Kind.CLEANUP, "cleanup", ep, "v", null, file, null);
        store.observeTag(H, "tag");
        store.reserveCollection(H);
        return store.enqueue(StateStore.Kind.COPY, "upload", ep, "v", null, file, "/dest/video");
    }
    void controls() throws Exception {
        assertEquals("control", Files.readString(control));
        assertEquals("shared", Files.readString(root.resolve("files/both.png")));
        assertEquals(task(OTHER,Map.of("unrelated",7L)), qb.tasks.get(OTHER));
        assertTrue(batch().ids().contains(B));
        assertFalse(batch().ids().contains(A));
        assertTrue(Files.notExists(root.resolve(SubscriptionDeletion.JOURNAL)));
        assertFalse(DeletionGate.blocked(A));
    }
    String execute(Set<String> ids) throws Exception {
        var p = deletion.preview(ids);
        assertTrue(p.conflicts().isEmpty(), p.conflicts().toString());
        var result = deletion.confirm(ids, p.confirmation(), false);
        assertEquals(ids.size(), result.size());
        return result.get(0).status();
    }
    @Test void cancellationOldClientAndReplay() throws Exception {
        var ids = Set.of(A);
        var api = new AniController();
        assertNotEquals(200, api.deleteAni(ids, false, "old",false).getCode());
        assertNotEquals(200, api.deleteAni(ids, true,null,false).getCode());
        var preview = deletion.preview(ids);
        assertTrue(batch().ids().contains(A));
        assertTrue(Files.exists(video));
        assertEquals("BLOCKED", deletion.confirm(ids,"",false).get(0).status());
        assertEquals("DONE", deletion.confirm(ids,preview.confirmation(),false).get(0).status());
        assertEquals("BLOCKED", deletion.confirm(ids,preview.confirmation(),false).get(0).status());
        assertEquals(0, qb.calls);
        controls();
    }
    @Test void exclusiveGraphBackupAndTwoRestarts() throws Exception {
        record();
        assertEquals(4, count("work"));
        assertTrue(count("audit") > 0);
        Files.writeString(media.resolve("part.bin.!qB"),"part");
        Files.writeString(media.resolve("sub.ass"),"subs");
        Path backup = Files.createDirectory(root.resolve("backup")).resolve("yesterday.zip");
        try (var out = Files.newOutputStream(backup)) { files.snapshot(out); }
        Path log = Files.createDirectory(root.resolve("logs")).resolve("ani-rss.log");
        Files.writeString(log, A + " " + H + "\ncontrol");
        var p = deletion.preview(Set.of(A));
        assertEquals(3,p.files());
        assertEquals(13,p.bytes());
        assertEquals(1,p.risk());
        assertTrue(p.protectedFiles().contains(control.toString()));
        assertEquals("DONE",execute(Set.of(A)));
        assertEquals(1,qb.calls);
        assertTrue(Files.notExists(video));
        assertTrue(Files.notExists(media.resolve("sub.ass")));
        assertTrue(Files.notExists(media.resolve("part.bin.!qB")));
        assertFalse(Files.readString(log).contains(H));
        for (String table : List.of("audit","work","media_file","alias","candidate","episode")) assertEquals(0,count(table),table);
        assertEquals(3,count("history"));
        files.startup();
        files.startup();
        controls();
        try (var in = Files.newInputStream(backup)) { files.restore(in,runtime); }
        controls();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        files.snapshot(out);
        files.restore(new ByteArrayInputStream(out.toByteArray()),runtime);
        controls();
        System.out.println("target tables=6 residual rows=0, unrelated history=3, controls unchanged, qB deletes=1");
    }
    @Test void sharedHashRequiresAllOwners() throws Exception {
        seed(A);
        seed(B);
        assertFalse(deletion.preview(Set.of(A)).conflicts().isEmpty());
        assertEquals(0,qb.calls);
        assertEquals("DONE",execute(Set.of(A,B)));
        assertEquals(1,qb.calls);
        assertTrue(Files.notExists(root.resolve("files/both.png")));
        assertEquals(1,batch().ids().size());
    }
    @Test void unownedQbReferenceAndLinkBlock() throws Exception {
        seed(A);
        qb.tasks.put(OTHER,task(OTHER, Map.of("renamed.mkv",5L)));
        assertFalse(deletion.preview(Set.of(A)).conflicts().isEmpty());
        qb.tasks.remove(OTHER);
        Files.createSymbolicLink(media.resolve("sub.ass"),control);
        assertFalse(deletion.preview(Set.of(A)).conflicts().isEmpty());
        assertEquals(0,qb.calls);
        assertEquals("control",Files.readString(control));
    }
    @Test void fileChangedOrVersionChanged() throws Exception {
        record();
        var before = deletion.preview(Set.of(A));
        var batch = batch();
        batch.subscriptions().get(0).setEnable(true);
        files.saveSubscriptions(batch.config().getBatchId(),batch.subscriptions());
        assertEquals("BLOCKED",deletion.confirm(Set.of(A),before.confirmation(),false).get(0).status());
        Files.writeString(video,"other");
        assertFalse(deletion.preview(Set.of(A)).conflicts().isEmpty());
        assertEquals(0,qb.calls);
    }
    @Test void copyUnknownBlocksButExplicitReceiptDoesNotWait() throws Exception {
        var claim = store.claim(record(),100,300).orElseThrow();
        assertTrue(store.intent(claim,110));
        assertTrue(store.uncertain(claim,"提交结果未知"));
        assertFalse(deletion.preview(Set.of(A)).conflicts().isEmpty());
        assertTrue(store.reconcile(claim.id(),"remote","known"));
        assertFalse(deletion.preview(Set.of(A)).conflicts().isEmpty());
        assertTrue(store.completeAccepted(claim.id(),"remote","success",130,7200130L));
        qb.tasks.remove(H);
        assertEquals("DONE",execute(Set.of(A)));
        assertTrue(Files.notExists(video));
        assertEquals(0,qb.calls);
        controls();
    }
    @Test void disabledOrOfflineNeverMeansEmpty() throws Exception {
        record();
        var p = deletion.preview(Set.of(A));
        qb.offline = true;
        assertFalse(deletion.preview(Set.of(A)).conflicts().isEmpty());
        assertEquals("BLOCKED",deletion.confirm(Set.of(A),p.confirmation(),false).get(0).status());
        assertTrue(Files.exists(video));
        assertEquals(4,count("work"));
    }
    @Test void timeoutReconciledByFreshInventory() throws Exception {
        record();
        qb.timeout = true;
        assertEquals("DONE",execute(Set.of(A)));
        assertEquals(1,qb.calls);
        controls();
    }
    @Test void interruptedAfterQbAndRecoveryMode() throws Exception {
        record();
        qb.disconnect = true;
        assertEquals("RETRY",execute(Set.of(A)));
        assertTrue(Files.exists(video));
        assertTrue(DeletionGate.blocked(A));
        assertFalse(DeletionGate.blocked(B));
        assertThrows(IOException.class, () -> files.snapshot(new ByteArrayOutputStream()));
        assertThrows(IOException.class, () -> files.restore(InputStream.nullInputStream(),runtime));
        DeletionGate.release();
        files.startup();
        deletion.recover(false);
        assertTrue(DeletionGate.blocked(A));
        DeletionGate.release();
        qb.offline = false;
        deletion.recover(true);
        assertEquals(1,qb.calls);
        controls();
    }
    @Test void failedQbRetryAndBusyWorker() throws Exception {
        record();
        try (var lease = DeletionGate.enter(A)) { assertEquals("BLOCKED",execute(Set.of(A))); }
        qb.fail = true;
        assertEquals("RETRY",execute(Set.of(A)));
        assertTrue(Files.exists(video));
        qb.fail = false;
        var pending = deletion.pending();
        assertEquals("DONE",deletion.confirm(pending.ids(),pending.confirmation(),true).get(0).status());
        controls();
    }
    @Test void invalidBackupRequiresRepair() throws Exception {
        record();
        Path broken = Files.createDirectory(root.resolve("backup")).resolve("test.zip");
        Files.writeString(broken,"broken");
        assertEquals("RETRY",execute(Set.of(A)));
        assertEquals("COPIES",deletion.pending().phase());
        assertEquals(4,count("work"));
        Files.copy(RecoveryTests.ZIP,broken,StandardCopyOption.REPLACE_EXISTING);
        DeletionGate.release();
        deletion.recover(true);
        assertEquals(1,qb.calls);
        controls();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"FILE","DB","JSON"})
    void interruptedLocalWriteResumes(String phase) throws Exception {
        record();
        Files.writeString(media.resolve("sub.ass"),"subs");
        var interrupted = new SubscriptionDeletion(root, qb, false, step -> {
            if (phase.equals(step)) throw new UncheckedIOException(new IOException("synthetic disk failure"));
        });
        var p = deletion.preview(Set.of(A));
        assertEquals("RETRY",interrupted.confirm(p.ids(),p.confirmation(),false).get(0).status());
        assertTrue(DeletionGate.blocked(A));
        DeletionGate.release();
        files.startup();
        deletion.recover(true);
        files.startup();
        assertEquals(1,qb.calls);
        assertEquals(0,count("work"));
        assertTrue(Files.notExists(media.resolve("sub.ass")));
        controls();
    }
    @Test void retiredIsNotAutomaticPermission() throws Exception {
        var batch = batch();
        var list = batch.subscriptions();
        list.remove(0);
        LocalFiles.atomicWrite(root.resolve(ANI),aniJson(batch.config().getBatchId(),list,Set.of(A)));
        files.startup();
        deletion.recover(true);
        assertEquals(Set.of(A),deletion.pending().retired());
        assertEquals(0,qb.calls);
        assertTrue(Files.exists(video));
        assertEquals("DONE",execute(Set.of(A)));
        assertTrue(batch().retired().isEmpty());
        controls();
    }
    @Test void legacyCacheRemovedAndOriginalZipRebuilt() throws Exception {
        var id = "sample-late";
        assertEquals("DONE",execute(Set.of(id)));
        assertEquals(0,count("history"));
        assertTrue(Files.notExists(root.resolve(RecoveryTests.MARKER)));
        Path original;
        try (var list = Files.list(root.resolve(".batches"))) {
            original = list.findFirst().orElseThrow().resolve("input.zip");
        }
        try (var in = Files.newInputStream(original)) { files.restore(in, runtime); }
        assertFalse(batch().ids().contains(id));
        assertEquals(0,count("history"));
    }

    @Test void importAndDeletionCannotOverlap() throws Exception {
        record();
        DeletionGate.startImport();
        try { assertEquals("BLOCKED",execute(Set.of(A))); }
        finally { DeletionGate.finishImport(); }
        assertEquals(0,qb.calls);
        assertEquals("DONE",execute(Set.of(A)));
    }

    @Test void standaloneHistoryAndLegacyRenameCacheAreScoped() throws Exception {
        record();
        store.observeTag(OTHER, "protected");
        try (var db = StateStore.connect(root.resolve("database.db"))) {
            StateStore.update(db, "CREATE TABLE RENAME_CACHES(K TEXT PRIMARY KEY, V TEXT)");
            StateStore.update(db, "INSERT INTO RENAME_CACHES VALUES(?, 'renamed'),(?, 'unrelated')", H, OTHER);
        }
        assertEquals("DONE",execute(Set.of(A)));
        assertEquals(1, count("history WHERE kind='QB_TAG'"));
        try (var db = StateStore.connect(root.resolve("database.db"))) {
            assertEquals(1, StateStore.id(db,"SELECT count(*) FROM RENAME_CACHES"));
            assertEquals(1, StateStore.id(db,"SELECT count(*) FROM RENAME_CACHES WHERE K=?", OTHER));
        }
    }

    @Test void manualHoldAndSameTitleDifferentSeason() throws Exception {
        var batch = batch();
        batch.subscriptions().get(1).setTitle("Orbit").setOva(false).setSeason(3);
        files.saveSubscriptions(batch.config().getBatchId(),batch.subscriptions());
        record();
        store.transaction(db -> StateStore.update(db,
                "UPDATE work SET status='UNKNOWN',error_kind='人工保留' WHERE kind='CLEANUP'"));
        assertEquals("DONE",execute(Set.of(A)));
        assertFalse(Files.exists(video));
        controls();
    }

    @Test void pausedRemoteReadStillBlocksWhenUploadsAreDisabled() throws Exception {
        long copy = record();
        store.transaction(db -> StateStore.update(db,
                "UPDATE work SET status='UNKNOWN',external_id='remote',error_kind='UPLOAD_DISABLED' WHERE id=?", copy));
        assertFalse(deletion.preview(Set.of(A)).conflicts().isEmpty());
        assertTrue(Files.exists(video));
        assertEquals(0,qb.calls);
    }
}
