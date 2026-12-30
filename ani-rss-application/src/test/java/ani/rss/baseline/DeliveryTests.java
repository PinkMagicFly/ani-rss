package ani.rss.baseline;

import ani.rss.entity.*;
import ani.rss.controller.LogsController;
import ani.rss.config.RecoveryMode;
import ani.rss.download.qBittorrent;
import ani.rss.task.FileCleanupTask;
import ani.rss.util.other.TorrentUtil;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.Mockito.*;
import ani.rss.enums.*;
import ani.rss.service.*;
import ani.rss.state.*;
import ani.rss.state.DeliveryJournal.Row;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.bean.BeanUtil;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static ani.rss.baseline.LocalServices.*;
import static ani.rss.util.other.ConfigUtil.CONFIG;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class DeliveryTests {
    private static final String HASH = "a".repeat(40);
    private static final String VIDEO = "Orbit S02E01.mkv";
    private static final String SUB = "Orbit S02E01.zh.ass";
    private static final String ID = QUERY + "?tid=copy-1";
    private static final String OK = "{\"code\":0,\"data\":{\"errno\":0}}";
    private static final String FILE = "{\"priority\":1,\"progress\":1,\"size\":7,\"name\":\"%s\"}";
    @TempDir Path temp;
    private final Config original = BeanUtil.copyProperties(CONFIG, Config.class);
    private final List<Ani> subscriptions = List.copyOf(AniUtil.ANI_LIST);
    private LocalServices local;
    private Ani ani;
    private UploadConfig upload;
    private NotificationConfig channel;
    private DeliveryJournal journal;
    private DownloadCompletion completion;
    private TorrentsInfo info;
    private long now = 1_800_000_000_000L;
    private Path dir;

    @BeforeEach void setup() throws Exception {
        local = new LocalServices();
        local.now = () -> now;
        local.script(COPY, accepted("copy-1", VIDEO));
        new LocalFiles(temp).startup();
        dir = Files.createDirectories(temp.resolve("downloads/Orbit"));
        Files.writeString(dir.resolve(VIDEO), "content");
        Files.writeString(dir.resolve("Orbit S02E02.mkv"), "ignored");
        local.script(FILES, "[" + FILE.formatted(VIDEO) + "]");
        ani = AniUtil.createAni().setTitle("Orbit").setSeason(2).setUpload(true).setMessage(true);
        AniUtil.ANI_LIST.clear();
        AniUtil.ANI_LIST.add(ani);
        upload = new UploadConfig().setEnable(true).setOpenListUploadLocalOpenListPathPrefix("/local")
                .setOpenListUploadHost(local.base)
                .setOpenListUploadApiKey("sample").setOpenListUploadNoOverwriteConfirmed(true)
                .setOpenListUploadLocalPathPrefix(dir.getParent().toString()).setOpenListUploadPath("/115/${title}/Season ${season}");
        channel = NotificationConfig.createNotificationConfig().setEnable(true)
                .setServerChanType(ServerChanTypeEnum.SERVER_CHAN_3)
                .setServerChan3ApiUrl(local.base + "/send/sample.send").setRetry(1)
                .setNotificationTemplate("${action} ${text}").setStatusList(List.of(NotificationStatusEnum.DOWNLOAD_END));
        CONFIG.setDownloadToolHost(local.base).setUploadSettings(List.of(upload)).setMessageSettings(List.of(channel));
        info = new TorrentsInfo().setHash(HASH).setName("Orbit S02E01").setDownloadDir(dir.toString())
                .setTags(List.of("RENAME")).setState(TorrentsInfo.State.stalledUP);
        StateStore store = new StateStore(temp);
        long episode = store.episode(ani.getId(), 2, "TV", BigDecimal.ONE);
        long candidate = store.candidate(episode, "feed", HASH, HASH, BigDecimal.ONE, 0, "BOTH", List.of());
        var claim = store.claimDownload(episode, candidate, HASH, dir.toString(), "default").orElseThrow();
        assertTrue(store.intent(claim, System.currentTimeMillis()));
        assertTrue(store.accepted(claim, HASH, System.currentTimeMillis()));
        journal = new DeliveryJournal(store);
        completion = new DownloadCompletion(new DownloadService(), journal);
    }

    @Test void taskViewIncludesActiveDownloadsAndLocalTransitions() throws Exception {
        var task = journal.tasks().get(0);
        assertEquals("DOWNLOAD", task.kind());
        assertEquals("ACCEPTED", task.status());
        assertEquals("1", task.episode());
        assertEquals("feed", task.sourceId());
        assertEquals("ACCEPTED", journal.transitions(task.id()).get(0).status());
        assertTrue(local.calls().isEmpty());
    }

    @Test void webLogsHideCredentialsAndResponsesBeforeSerialization() {
        for (String value : List.of("https://example.invalid/?sign=sample", "Authorization: sample",
                "response=sample", "{\"key\":\"sample\"}", "apiKey=sample", "password sample")) {
            assertFalse(LogsController.displayMessage("INFO - " + value).contains("sample"));
        }
        assertEquals("RSS 结果=EMPTY", LogsController.displayMessage("RSS 结果=EMPTY"));
    }

    @AfterEach void restore() {
        local.close();
        BeanUtil.copyProperties(original, CONFIG);
        AniUtil.ANI_LIST.clear();
        AniUtil.ANI_LIST.addAll(subscriptions);
        for (String route : local.calls().keySet()) assertTrue(Set.of(COPY, QUERY, FILES, PUSH, INFO).contains(route), route);
    }

    private static String accepted(String id, String file) {
        return """
                {"code":200,"data":{"tasks":[{"id":"%s","name":"copy [/local](/Orbit/%s) to [/115](/Orbit/Season 2)","state":0,"progress":0,"total_bytes":0}]}}
                """.formatted(id, file);
    }

    private static String task(String id, int state) {
        return """
                {"code":200,"data":{"id":"%s","name":"copy [/local](/Orbit/%s) to [/115](/Orbit/Season 2)",
                "state":%d,"progress":100,"total_bytes":7,"status":"uploading","error":""}}
                """.formatted(id, id.equals("s") ? SUB : VIDEO, state);
    }

    private void register() throws Exception {
        assertTrue(completion.register(info));
        assertFalse(completion.register(info));
        assertEquals(Map.of(FILES, 1), local.calls());
    }

    private boolean run(StateStore.Kind kind) throws Exception {
        var clock = Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC);
        return new DeliveryWorker(new DeliveryJournal(new StateStore(temp)), clock, 500).runOne(kind);
    }

    private boolean copy() throws Exception { return run(StateStore.Kind.COPY); }
    private boolean push() throws Exception { return run(StateStore.Kind.MESSAGE); }
    private Row row(String kind) throws Exception {
        return journal.list().stream().filter(w -> w.kind().equals(kind)).findFirst().orElseThrow();
    }
    private int count(String route) { return local.calls().getOrDefault(route, 0); }

    @Test void selectingAMessageDoesNotBypassJournal() {
        assertSame(channel, DownloadCompletion.selected(ani, NotificationStatusEnum.DOWNLOAD_END));
        assertSame(upload, DownloadCompletion.uploadConfig());
        assertEquals(0, count(PUSH));
    }
    private void poll() throws Exception {
        long next = row("COPY").next();
        assertTrue(next > now);
        now = next;
        assertTrue(copy());
    }

    @ParameterizedTest
    @CsvSource({"true,true","true,false","false,true","false,false"})
    void switches(boolean uploading, boolean messaging) throws Exception {
        ani.setUpload(uploading).setMessage(messaging);
        register();
        assertEquals(uploading, copy(), journal.list().toString());
        assertEquals(messaging, push());
        assertEquals(uploading ? 1 : 0, count(COPY));
        assertEquals(messaging ? 1 : 0, count(PUSH));
        if (messaging) {
            assertEquals("SUCCEEDED", row("MESSAGE").status());
            String body = local.timeline.stream().filter(c -> c.route().equals(PUSH)).findFirst().orElseThrow().body();
            assertTrue(body.contains("下载完成") && !body.contains("已上传"));
        }
        assertFalse(push());
        assertFalse(copy());
        assertTrue(Files.exists(dir.resolve(VIDEO)));
    }

    @Test void runningTimeoutSuccessAndLateVisibility() throws Exception {
        local.script(COPY, """
                {"code":200,"data":{"tasks":[{"id":"copy-1","name":"copy [/local](/Orbit/Orbit S02E01.mkv) to [/115](/Orbit/Season 2)","state":0}]}}
                """);
        local.script(ID, task("copy-1",1), "TIMEOUT", task("copy-1",2), task("copy-1",2));
        register();
        assertTrue(copy());
        assertTrue(push());
        String body = local.timeline.get(1).body();
        assertTrue(body.contains("/local/Orbit") && body.contains(VIDEO) && body.contains("\"overwrite\": false"));
        for (int delay : List.of(10, 30, 60)) {
            assertNull(row("COPY").succeeded());
            assertFalse(copy());
            long before = now;
            poll();
            long gap = local.timeline.get(local.timeline.size() - 1).at() - before;
            assertTrue(gap >= delay * 1000L && gap < delay * 1000L + 1000);
        }
        Row success = row("COPY");
        assertEquals(now, success.succeeded());
        assertEquals(now + 7_200_000, success.retainUntil());
        now += 9_000_000;
        assertFalse(copy());
        assertFalse(push());
        assertEquals(0, journal.resume("retryUpload", HASH, null, now));
        assertEquals(success, row("COPY"));
        assertEquals(Map.of(FILES,1, COPY,1, QUERY,3, PUSH,1), local.calls());
    }

    @ParameterizedTest
    @ValueSource(strings={"DROP","TIMEOUT","HTTP 500","{\"code\":500}",
            "{\"code\":200,\"data\":{\"tasks\":[{\"id\":\"\"}]}}",
            "{\"code\":200,\"data\":{\"tasks\":[{\"id\":\"a\"},{\"id\":\"b\"}]}}",
            "{\"code\":200,\"data\":{\"tasks\":[{\"id\":\"a\",\"name\":\"other\"}]}}"})
    void ambiguousSubmissionNeverReplayed(String response) throws Exception {
        local.script(COPY, response);
        register();
        assertTrue(copy());
        assertEquals("UNKNOWN", row("COPY").status());
        assertNull(row("COPY").action());
        now += 8_000_000;
        assertFalse(copy());
        assertEquals(0, journal.resume("retryUpload", HASH, null, now));
        assertEquals(1, count(COPY));
        assertEquals(0, count(QUERY));
    }

    @ParameterizedTest @ValueSource(strings={"HTTP 401","{\"code\":401}","HTTP 404","HTTP 503"})
    void resumeOnlyOriginalId(String error) throws Exception {
        boolean auth = error.contains("401");
        local.script(ID, auth ? new String[]{error,task("copy-1",2)} :
                new String[]{error,error,error,task("copy-1",2)});
        register();
        assertTrue(copy());
        for (int i = 0; i < (auth ? 1 : 3); i++) poll();
        Row paused = row("COPY");
        assertEquals("continueUpload", paused.action());
        assertFalse(copy());
        assertEquals(0, journal.resume("retryUpload", HASH, null, now));
        assertEquals(1, journal.resume("continueUpload", HASH, paused.id(), now));
        assertTrue(copy());
        assertEquals(now, row("COPY").succeeded());
        assertEquals(1, count(COPY));
        assertEquals(0, count(PUSH));
    }

    @Test void noProgressSlowsThenStops() throws Exception {
        register();
        String[] replies = new String[32];
        Arrays.fill(replies, task("copy-1", 1));
        local.script(ID, replies);
        assertTrue(copy());
        poll();
        long started = now;
        while ("ACCEPTED".equals(row("COPY").status())) {
            if (now - started > 1_100_000 && now - started < 3_000_000)
                assertTrue(row("COPY").next() - now >= 600_000);
            poll();
        }
        assertEquals(3_600_000, now - started);
        assertEquals("一小时无进展", row("COPY").error());
        assertTrue(count(QUERY) < 18);
        assertEquals(1, count(COPY));
    }

    @ParameterizedTest @ValueSource(ints={0,3,4,5,6,7,8,9,55})
    void stateMapping(int state) throws Exception {
        local.script(ID, task("copy-1",state));
        register();
        assertTrue(copy());
        poll();
        Row result = row("COPY");
        assertNull(result.succeeded());
        assertNull(result.retainUntil());
        if (state == 4 || state == 7) {
            assertNull(result.action());
            assertEquals(state == 4 ? "CANCELLED" : "FAILED", result.status());
            var preview = new StateStore(temp).preview(ani.getId(), 2, "TV");
            assertEquals(result.status(), preview.get(new StateStore.PreviewKey(1, HASH)).upload());
            assertEquals(0, journal.resume("continueUpload", HASH, result.id(), now));
            assertTrue(result.error().contains(state == 4 ? "取消" : "失败"));
        } else if (state == 55) assertEquals("continueUpload", result.action());
        else assertEquals("ACCEPTED", result.status());
        assertEquals(1, count(COPY));
    }

    @Test void failedMessageCannotAlterReceipt() throws Exception {
        local.script(ID, task("copy-1",2));
        local.script(PUSH, "{\"code\":0,\"data\":{\"errno\":1}}", "{\"code\":2}", OK);
        register();
        assertTrue(copy());
        poll();
        Row receipt = row("COPY");
        assertTrue(push());
        now = row("MESSAGE").next();
        assertTrue(push());
        assertEquals("resendMessage", row("MESSAGE").action());
        assertFalse(push());
        assertEquals(1, journal.resume("resendMessage", HASH, row("MESSAGE").id(), now));
        assertTrue(push());
        assertFalse(push());
        assertEquals("SUCCEEDED", row("MESSAGE").status());
        assertEquals(receipt, row("COPY"));
        assertEquals(Map.of(FILES,1,COPY,1,QUERY,1,PUSH,3), local.calls());
    }

    @Test void manualRetryOnlyForRejectedFile() throws Exception {
        local.script(COPY, "HTTP 401", accepted("ok", VIDEO));
        register();
        assertTrue(copy());
        upload.setOpenListUploadPath("/115/changed");
        assertEquals(1, journal.resume("retryUpload", HASH, null, now));
        assertTrue(copy());
        assertEquals("ACCEPTED", row("COPY").status());
        assertEquals(local.timeline.get(1).body(), local.timeline.get(2).body());
        assertEquals(0, count(PUSH));
        assertEquals(0, journal.resume("retryUpload", HASH, null, now));
    }

    @Test void onlyExplicitRateLimitsGetThreeRetries() throws Exception {
        local.script(COPY, "HTTP 429", "HTTP 429", "HTTP 429", "HTTP 429");
        register();
        assertTrue(copy());
        for (int minutes : List.of(2,10,30)) {
            assertEquals(now + minutes * 60_000, row("COPY").next());
            poll();
        }
        assertFalse(copy());
        assertEquals(4, row("COPY").attempts());
        assertEquals(4, count(COPY));
    }

    @ParameterizedTest @ValueSource(ints={2,7})
    void attachmentGatesRetention(int state) throws Exception {
        Files.writeString(dir.resolve(SUB), "content");
        local.script(FILES, "[" + FILE.formatted(VIDEO) + "," + FILE.formatted(SUB) + "]");

        local.script(COPY, accepted("v", VIDEO), accepted("s", SUB));
        local.script(QUERY+"?tid=v", task("v",2));
        local.script(QUERY+"?tid=s", task("s",state));
        register();
        assertTrue(copy());
        now += 2000;
        assertTrue(copy());
        now += 10_000;
        assertTrue(copy());
        assertTrue(journal.list().stream().allMatch(r -> r.retainUntil() == null));
        now += 720_000;
        assertTrue(copy());
        for (Row r : journal.list()) {
            if (!r.kind().equals("COPY")) continue;
            if (state == 2) assertEquals(now + 7_200_000, r.retainUntil());
            else assertNull(r.retainUntil());
        }
        assertEquals(2, count(COPY));
        assertEquals(2, count(QUERY));
        assertTrue(Files.exists(dir.resolve(SUB)));
    }

    @ParameterizedTest @ValueSource(strings={"symlink","replaced","mount","remote","policy","rename","escape","traversal"})
    void unsafeUploadsNeverBlockMessage(String reason) throws Exception {
        switch (reason) {
            case "symlink" -> {
                Files.delete(dir.resolve(VIDEO));
                Files.createSymbolicLink(dir.resolve(VIDEO), dir.resolve("Orbit S02E02.mkv"));
            }
            case "mount" -> upload.setOpenListUploadLocalPathPrefix(temp.resolve("down").toString());
            case "remote" -> upload.setOpenListUploadHost("http://fixture.invalid");
            case "policy" -> upload.setOpenListUploadNoOverwriteConfirmed(false);
            case "rename" -> info.setName("Orbit S02E02");
            case "escape" -> ani.setTitle("../../outside");
            case "traversal" -> local.script(FILES, "[" + FILE.formatted("../" + VIDEO) + "]");
        }
        register();
        if ("replaced".equals(reason)) Files.writeString(dir.resolve(VIDEO), "new version");
        copy();
        assertTrue(push());
        assertEquals(0, count(COPY));
        assertEquals(1, count(PUSH));
        assertTrue(journal.list().stream().anyMatch(r -> r.error() != null));
    }
    @ParameterizedTest @ValueSource(strings={"id","name","size","error"})
    void mismatchedSuccessCannotStartRetention(String problem) throws Exception {
        String success = task("copy-1", 2);
        String reply = switch (problem) {
            case "id" -> task("different", 2);
            case "name" -> success.replace(VIDEO, SUB);
            case "size" -> success.replace("total_bytes\":7", "total_bytes\":8");
            default -> success.replace("error\":\"\"", "error\":\"conflict\"");
        };
        local.script(ID, reply, reply, reply);
        register();
        assertTrue(copy());
        for (int i = 0; i < 3; i++) poll();
        assertNull(row("COPY").succeeded());
        assertNull(row("COPY").retainUntil());
        assertEquals("continueUpload", row("COPY").action());
        assertFalse(copy());
        assertEquals(Map.of(FILES,1, COPY,1, QUERY,3), local.calls());
    }

    @Test void duplicateExternalIdNeverConfirmsTwoFiles() throws Exception {
        Files.writeString(dir.resolve(SUB), "content");
        local.script(FILES, "[" + FILE.formatted(VIDEO) + "," + FILE.formatted(SUB) + "]");
        local.script(COPY, accepted("copy-1", VIDEO), accepted("copy-1", SUB));
        local.script(ID, task("copy-1", 2));
        register();
        assertTrue(copy());
        assertTrue(copy());
        now += 11_000;
        assertTrue(copy());
        assertFalse(copy());
        var files = journal.list().stream().filter(row -> "COPY".equals(row.kind())).toList();
        assertEquals(1, files.stream().filter(row -> row.succeeded() != null).count());
        assertTrue(files.stream().allMatch(row -> row.retainUntil() == null && row.action() == null));
        assertEquals(1, count(QUERY));
    }

    @Test void eventsDeduplicateAndRetryIndependently() throws Exception {
        channel.setStatusList(List.of(NotificationStatusEnum.DOWNLOAD_START, NotificationStatusEnum.DOWNLOAD_END));
        var d = journal.download(HASH, dir.toString()).orElseThrow();
        for (int i = 0; i < 2; i++)
            journal.message(d, new DeliveryJournal.Message(NotificationStatusEnum.DOWNLOAD_START, "开始", "Orbit"));
        local.script(PUSH, "HTTP 500", OK, OK);
        register();
        assertTrue(push());
        assertTrue(push());
        assertFalse(push());
        now += 120_000;
        assertTrue(push());
        assertFalse(push());
        var messages = journal.list().stream().filter(row -> "MESSAGE".equals(row.kind())).toList();
        assertEquals(2, messages.size());
        assertTrue(messages.stream().allMatch(row -> row.status().equals("SUCCEEDED")));
        assertEquals(3, count(PUSH));
        assertEquals(0, count(COPY));
    }

    @ParameterizedTest @ValueSource(strings={"HTTP 502","invalid-json","{}","{\"errno\":2}","{\"code\":0,\"data\":{\"code\":3}}"})
    void invalidServerChanResultCanBeRetried(String reply) throws Exception {
        local.script(PUSH, reply, OK);
        register();
        assertTrue(push());
        assertEquals("READY", row("MESSAGE").status());
        assertFalse(push());
        now += 120_000;
        assertTrue(push());
        assertEquals("SUCCEEDED", row("MESSAGE").status());
        assertEquals(Map.of(FILES,1, PUSH,2), local.calls());
    }

    @Test void incompleteOrUnselectedFilesCannotBeSubmitted() throws Exception {
        local.script(FILES, "[" + FILE.formatted(VIDEO).replace("progress\":1", "progress\":0.9") + "]",
                "[" + FILE.formatted(VIDEO).replace("priority\":1", "priority\":0") + "]");
        assertFalse(completion.register(info));
        assertFalse(completion.register(info));
        assertTrue(journal.list().isEmpty());
        assertEquals(Map.of(FILES,2), local.calls());
    }

    @Test void reminderGroupsOnlyNewEpisodesAndSurvivesRestart() throws Exception {
        var event = NotificationStatusEnum.OMIT;
        channel.setStatusList(List.of(event)).setRetry(0);
        local.script(PUSH, "HTTP 500", OK, OK, OK);
        journal.remind(ani.getId(), 2, event, "Orbit", Map.of(1, "ep-one", 2, "ep-two"), now);
        assertTrue(push());
        Row failed = row("MESSAGE");
        assertNull(failed.hash());
        assertEquals("resendMessage", failed.action());
        assertEquals(1, journal.resume("resendMessage", null, failed.id(), now));
        assertTrue(push());
        var reopened = new DeliveryJournal(new StateStore(temp));
        reopened.remind(ani.getId(), 2, event, "Orbit", Map.of(2, "ep-two", 3, "ep-three"), now + 1);
        now += 2;
        assertTrue(push());
        String body = local.timeline.get(2).body();
        assertTrue(body.contains("ep-three") && !body.contains("ep-two"));
        reopened.remind(ani.getId(), 2, event, "Orbit", Map.of(1, "ep-one"), now);
        assertFalse(push());
        now += 86_400_000;
        reopened.remind(ani.getId(), 2, event, "Orbit", Map.of(1, "ep-one"), now);
        assertTrue(push());
        assertEquals(Map.of(PUSH,4), local.calls());
    }

    @Test void lostReplyAfterRateLimitCannotBeResubmitted() throws Exception {
        local.script(COPY, "HTTP 429");
        register();
        assertTrue(copy());
        now = row("COPY").next();
        var job = journal.take(StateStore.Kind.COPY, now).orElseThrow();
        assertTrue(journal.intent(job, now));
        now += 150_000;
        new StateStore(temp).recover(now);
        assertEquals("提交结果未知", row("COPY").error());
        assertNull(row("COPY").action());
        assertEquals(0, journal.resume("retryUpload", HASH, null, now));
        assertFalse(copy());
    }

    @Test void queryLeaseAndDuplicateSuccessDoNotShiftRetention() throws Exception {
        register();
        assertTrue(copy());
        now = row("COPY").next();
        var job = journal.take(StateStore.Kind.COPY, now).orElseThrow();
        assertFalse(copy());
        journal.result(job, StateStore.Status.SUCCEEDED, "copy-1", null, null, 0, now);
        Row first = row("COPY");
        now += 600_000;
        journal.result(job, StateStore.Status.SUCCEEDED, "copy-1", null, null, 0, now);
        assertEquals(first, row("COPY"));
        assertFalse(copy());
    }

    @Test void signedCoverAndMessageParametersStayPrivate() throws Exception {
        ani.setImage("https://fixture.invalid/cover?sign=sample-secret");
        channel.setNotificationTemplate("${text} token=other-secret");
        register();
        assertTrue(push());
        String body = local.timeline.get(1).body();
        assertFalse(body.contains("secret"));
        assertTrue(body.contains("下载完成"));
    }

    @Test void policyMustBeConfirmedBeforeFirstSubmission() throws Exception {
        upload.setOpenListUploadNoOverwriteConfirmed(false);
        register();
        assertFalse(copy());
        assertEquals("retryUpload", row("COPY").action());
        upload.setOpenListUploadNoOverwriteConfirmed(true);
        assertEquals(1, journal.resume("retryUpload", HASH, row("COPY").id(), now));
        assertTrue(copy());
        assertEquals("ACCEPTED", row("COPY").status());
        assertEquals(Map.of(FILES,1, COPY,1), local.calls());
    }

    @Test void serverChanFalseWithoutHttpDoesNotAffectCopy() throws Exception {
        channel.setServerChan3ApiUrl("").setRetry(0);
        register();
        assertTrue(push());
        assertEquals("resendMessage", row("MESSAGE").action());
        assertTrue(copy());
        assertEquals("ACCEPTED", row("COPY").status());
        assertEquals(Map.of(FILES,1, COPY,1), local.calls());
    }

    @Test void duplicateBasenamesNeverStartCopy() throws Exception {
        Files.createDirectories(dir.resolve("disc"));
        Files.writeString(dir.resolve("disc").resolve(VIDEO), "content");
        local.script(FILES, "[" + FILE.formatted(VIDEO) + "," + FILE.formatted("disc/" + VIDEO) + "]");
        register();
        assertFalse(copy());
        assertTrue(row("DOWNLOAD").error().contains("同名"));
        assertTrue(push());
        assertEquals(Map.of(FILES,1, PUSH,1), local.calls());
    }
    @Nested
    class Restart {
        private final ani.rss.download.BaseDownload originalQb = TorrentUtil.DOWNLOAD;
        private final qBittorrent qb = mock(qBittorrent.class);
        private final DownloadService downloads = new DownloadService();
        private Path video;
        private CleanupJournal cleanup;
        private String tag = "";

        @BeforeEach void configure() {
            video = dir.resolve(VIDEO);
            CONFIG.setDownloadToolType("qBittorrent").setDownloadPathTemplate(dir.toString());
            ani.setAutoDeleteLocalFilesEnable(true).setAutoDeleteLocalFilesHours(2);
            cleanup = new CleanupJournal(journal.store());
            TorrentUtil.DOWNLOAD = qb;
            when(qb.addTags(any(), anyString())).thenAnswer(call -> {
                tag = call.getArgument(1);
                snapshot("uploading");
                return true;
            });
            when(qb.pause(any())).thenAnswer(call -> { snapshot("pausedUP"); return true; });
            when(qb.resume(any())).thenAnswer(call -> { snapshot("stalledUP"); return true; });
        }

        @AfterEach void restoreTool() { TorrentUtil.DOWNLOAD = originalQb; }

        private void snapshot(String state) {
            local.torrents = """
                    [{"hash":"%s","added_on":1234,"save_path":"%s","state":"%s","tags":"%s"}]
                    """.formatted(HASH, dir, state, tag);
        }

        private Clock clock() { return Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC); }

        private void restartTwice() throws Exception {
            for (int i = 0; i < 2; i++) {
                var store = new StateStore(temp);
                store.restart();
                cleanup = new CleanupJournal(store);
                cleanup.restore();
                journal = new DeliveryJournal(store);
                new SeedingManager(store, clock()).recover();
            }
        }

        private void sweep() throws Exception {
            int calls = count(COPY) + count(QUERY) + count(PUSH);
            try (var util = mockStatic(TorrentUtil.class)) {
                util.when(TorrentUtil::login).thenReturn(true);
                new FileCleanupTask(downloads).run(cleanup, clock(), new AtomicBoolean(true));
            }
            assertEquals(calls, count(COPY) + count(QUERY) + count(PUSH));
        }

        private void success() throws Exception {
            register();
            local.script(ID, task("copy-1", 2));
            assertTrue(copy());
            poll();
            now += 7_200_000;
        }

        private void attachments() throws Exception {
            Files.writeString(dir.resolve(SUB), "content");
            local.script(FILES, "[" + FILE.formatted(VIDEO) + "," + FILE.formatted(SUB) + "]");
            local.script(COPY, accepted("v", VIDEO), accepted("s", SUB));
            local.script(QUERY + "?tid=v", task("v",2));
            local.script(QUERY + "?tid=s", task("s",2));
            register();
        }

        @Test void attachmentsSharePauseAndLastReceiptSetsDeadline() throws Exception {
            attachments();
            snapshot("stalledUP");
            assertTrue(copy());
            restartTwice();
            assertTrue(copy());
            assertEquals(2, new SeedingJournal(journal.store()).entries(null).get(0).users());
            now += 12_000;
            assertTrue(copy());
            restartTwice();
            verify(qb, never()).resume(any());
            assertTrue(cleanup.due(now + 9_000_000).isEmpty());
            now += 720_000;
            assertTrue(copy());
            restartTwice();
            verify(qb, times(1)).pause(any());
            verify(qb, times(1)).resume(any());
            assertTrue(push());
            restartTwice();
            assertFalse(push());
            assertFalse(copy());
            assertEquals(1, count(PUSH));
            assertEquals(2, count(COPY));
            assertEquals(2, count(QUERY));
            local.torrents = "[]";
            now += 119 * 60_000;
            sweep();
            assertTrue(Files.exists(video));
            assertTrue(Files.exists(dir.resolve(SUB)));
            now += 60_000;
            sweep();
            assertFalse(Files.exists(video), cleanup.files().toString());
            assertFalse(Files.exists(dir.resolve(SUB)));
            assertTrue(Files.exists(dir.resolve("Orbit S02E02.mkv")));
            assertEquals("SUCCEEDED", journal.store().preview(ani.getId(),2,"TV")
                    .get(new StateStore.PreviewKey(1,HASH)).upload());
            now += 300_000;
            restartTwice();
            sweep();
            assertTrue(cleanup.files().stream().allMatch(f -> "SUCCEEDED".equals(f.status())));
        }

        @ParameterizedTest @ValueSource(strings={"pausedUP", "stoppedUP", "changed", "removed", "timeout"})
        void onlyOwnPauseCanResume(String scenario) throws Exception {
            register();
            boolean manual = scenario.endsWith("UP");
            snapshot(manual ? scenario : "stalledUP");
            assertTrue(copy());
            if (scenario.equals("changed")) snapshot("uploading");
            if (scenario.equals("removed")) { tag = ""; snapshot("pausedUP"); }
            now += 3_600_000;
            restartTwice();
            assertTrue(copy());
            restartTwice();
            verify(qb, times(manual ? 0 : 1)).pause(any());
            verify(qb, times(scenario.equals("timeout") ? 1 : 0)).resume(any());
        }

        @ParameterizedTest @ValueSource(strings={"claimed", "intent", "accepted", "poll", "receipt"})
        void recoverEachSubmissionBoundary(String stage) throws Exception {
            register();
            local.script(ID, task("copy-1",2));
            if (stage.equals("claimed") || stage.equals("intent")) {
                var job = journal.take(StateStore.Kind.COPY, now).orElseThrow();
                if (stage.equals("intent")) assertTrue(journal.intent(job, now));
            } else {
                assertTrue(copy());
                now = row("COPY").next();
                if (stage.equals("poll")) journal.take(StateStore.Kind.COPY, now).orElseThrow();
                if (stage.equals("receipt")) assertTrue(copy());
            }
            restartTwice();
            if (stage.equals("intent")) {
                assertEquals("UNKNOWN", row("COPY").status());
                assertTrue(Files.exists(video));
            } else {
                if (stage.equals("claimed")) { assertTrue(copy()); now = row("COPY").next(); }
                if (!stage.equals("receipt")) assertTrue(copy());
                assertEquals("SUCCEEDED", row("COPY").status());
            }
            assertTrue(push());
            restartTwice();
            assertFalse(copy());
            assertFalse(push());
            assertEquals(1, count(PUSH));
            assertEquals(stage.equals("intent") ? 0 : 1, count(COPY));
            assertEquals(count(COPY), count(QUERY));
        }

        @ParameterizedTest @ValueSource(strings={"replaced","symlink","root","upload","channel","off","hold",
                "busy","other","unavailable","malformed","longer","database"})
        void unsafeCleanupNeverUnlinks(String scenario) throws Exception {
            success();
            Path outside = Files.writeString(temp.resolve("outside"), "content");
            switch (scenario) {
                case "replaced" -> Files.move(outside, video, StandardCopyOption.REPLACE_EXISTING);
                case "symlink" -> { Files.delete(video); Files.createSymbolicLink(video, outside); }
                case "root" -> CONFIG.setDownloadPathTemplate(temp.toString());
                case "upload" -> ani.setUpload(false);
                case "channel" -> upload.setEnable(false);
                case "off" -> ani.setAutoDeleteLocalFilesEnable(false);
                case "hold" -> decide("HOLD");
                case "busy" -> snapshot("uploading");
                case "other" -> {
                    snapshot("downloading");
                    local.torrents = local.torrents.replace(HASH, "b".repeat(40));
                    local.script(FILES, "[" + FILE.formatted(VIDEO) + "]");
                }
                case "unavailable" -> local.script(INFO, "HTTP 503");
                case "malformed" -> local.torrents = "[{}]";
                case "longer" -> ani.setAutoDeleteLocalFilesHours(3);
                case "database" -> Files.writeString(temp.resolve(StateStore.FILE), "invalid database");
            }
            if (scenario.equals("database")) assertThrows(java.sql.SQLException.class, this::sweep);
            else {
                sweep();
                var file = cleanup.files().get(0);
                assertNotNull(file.reason(), file.toString());
                if (file.status().equals("READY")) assertEquals(now + 300_000, file.next());
            }
            assertTrue(Files.exists(video));
        }

        private CleanupJournal.FileRow decide(String action) throws Exception {
            var file = cleanup.files().get(0);
            return cleanup.decide(new CleanupJournal.Decision(file.copy(), file.identity(), file.destination(), action), now);
        }

        @Test void manualDecisionIsSpecificAndHasOneDeadline() throws Exception {
            register();
            local.script(COPY, "HTTP 500");
            assertTrue(copy());
            var file = cleanup.files().get(0);
            assertThrows(IllegalArgumentException.class, () -> cleanup.decide(new CleanupJournal.Decision(
                    file.copy(), "other", file.destination(), "CONFIRM_UPLOADED"), now));
            assertEquals(now + 7_200_000, decide("CONFIRM_UPLOADED").earliest());
            now += 7_200_000;
            restartTwice();
            assertThrows(IllegalArgumentException.class, () -> decide("CONFIRM_UPLOADED"));
            sweep();
            assertFalse(Files.exists(video), cleanup.files().toString());
            assertEquals(0, count(QUERY));
        }

        @ParameterizedTest @ValueSource(strings={"deleted", "same", "replaced"})
        void interruptedUnlinkRechecksIdentity(String stage) throws Exception {
            success();
            var claim = journal.store().claim(cleanup.files().get(0).cleanup(), now, 60_000).orElseThrow();
            assertTrue(journal.store().intent(claim, now));
            if (stage.equals("deleted")) Files.delete(video);
            if (stage.equals("replaced")) Files.move(Files.writeString(dir.resolve("new"),"content"), video,
                    StandardCopyOption.REPLACE_EXISTING);
            restartTwice();
            sweep();
            restartTwice();
            assertEquals(stage.equals("replaced"), Files.exists(video));
            assertEquals(stage.equals("replaced") ? "UNKNOWN" : "SUCCEEDED", cleanup.files().get(0).status());
        }

        @Test void currentManifestCanRecoverDespiteCompletionTag() throws Exception {
            info.setTags(List.of("下载完成", "RENAME"));
            for (int i = 0; i < 2; i++) {
                restartTwice();
                downloads.registerCompletion(info, journal);
            }
            assertEquals(1, count(FILES));
            assertEquals("READY", row("COPY").status());
            assertNull(row("COPY").succeeded());
            assertTrue(cleanup.due(Long.MAX_VALUE).isEmpty());
            assertTrue(copy());
            assertTrue(push());
            restartTwice();
            assertFalse(copy());
            assertFalse(push());
            assertEquals(1, count(COPY));
            assertEquals(1, count(PUSH));
        }

        @Test void transientQbErrorDelaysOneCycle() throws Exception {
            success();
            local.script(INFO, "HTTP 503", "[]");
            sweep();
            assertTrue(Files.exists(video));
            now += 299_999;
            sweep();
            assertTrue(Files.exists(video));
            now++;
            sweep();
            assertFalse(Files.exists(video), cleanup.files().toString());
        }

        @Test void delayedQbStopBecomesOwnedOnlyAfterTheSameTaskShowsTheTag() throws Exception {
            register();
            local.torrents = "[]";
            var states = new java.util.concurrent.ConcurrentLinkedQueue<>(List.of(
                    "stalledUP", "uploading", "uploading", "uploading", "stoppedUP", "stoppedUP"));
            local.onInventory = () -> {
                String state = states.poll();
                if (state != null) snapshot(state);
            };
            local.script(ID, task("copy-1", 2));
            assertTrue(copy());
            poll();
            assertEquals(1, count(COPY));
            verify(qb, times(1)).pause(any());
            verify(qb, times(1)).resume(any());
            assertTrue(cleanup.files().get(0).pause().contains("RELEASED"));
        }

        @ParameterizedTest @ValueSource(strings={"stoppedUP", "lostTag", "replaced"})
        void delayedPauseOnlyResumesTheSameTask(String scenario) throws Exception {
            register();
            snapshot("stalledUP");
            doAnswer(call -> {
                String old = local.torrents;
                if (scenario.equals("lostTag")) tag = "";
                snapshot("stoppedUP");
                if (scenario.equals("replaced")) local.torrents = local.torrents.replace("1234,", "2345,");
                local.script(INFO, old, local.torrents, local.torrents, local.torrents);
                return true;
            }).when(qb).pause(any());
            local.script(ID, task("copy-1", 2));
            assertTrue(copy());
            poll();
            boolean owned = scenario.equals("stoppedUP");
            verify(qb, times(1)).pause(any());
            verify(qb, times(owned ? 1 : 0)).resume(any());
            assertTrue(cleanup.files().get(0).pause().contains(owned ? "RELEASED" : "REVIEW"));
            assertEquals(1, count(COPY));
        }

        @Test void interruptedPauseWithUnknownOwnerRequiresReview() throws Exception {
            register();
            snapshot("uploading");
            doThrow(new IllegalStateException()).when(qb).pause(any());
            assertTrue(copy());
            snapshot("pausedUP");
            now += 7_200_000;
            restartTwice();
            verify(qb, never()).resume(any());
            assertTrue(cleanup.files().get(0).pause().contains("REVIEW"));
        }

        @Test void unknownVideoDoesNotBlockSubtitleOrAuthorizeCleanup() throws Exception {
            attachments();
            var job = journal.take(StateStore.Kind.COPY, now).orElseThrow();
            assertTrue(journal.intent(job, now));
            restartTwice();
            local.script(COPY, accepted("s", SUB));
            assertTrue(copy());
            poll();
            assertEquals(1, count(COPY));
            assertEquals(1, count(QUERY));
            now += 8_000_000;
            sweep();
            assertTrue(Files.exists(video));
            assertTrue(Files.exists(dir.resolve(SUB)));
        }

        @Test void legacyTagCannotScheduleEvenWithIdenticalLocalNames() throws Exception {
            info.setHash("b".repeat(40)).setTags(List.of("下载完成", "RENAME"));
            downloads.registerCompletion(info, journal);
            restartTwice();
            sweep();
            assertEquals(1, cleanup.history().size());
            assertTrue(cleanup.files().isEmpty());
            assertTrue(local.calls().isEmpty());
            assertTrue(Files.exists(video));
        }

        @Test void prebootModePersistsAndBlocksManualDispatch() throws Exception {
            assertEquals(RecoveryMode.NORMAL, RecoveryMode.read(temp));
            Path mode = Files.writeString(temp.resolve("recovery.mode"), "LOCAL\n");
            for (int i=0; i<2; i++) {
                var value = RecoveryMode.read(temp);
                assertTrue(value.allows("login"));
                assertTrue(value.allows("recoveryFiles"));
                assertFalse(value.allows("refreshAll"));
                assertFalse(value.allows("retryUpload"));
                new TaskService().start(value);
                assertFalse(TaskService.LOOP.get());
                assertTrue(local.calls().isEmpty());
            }
            Files.writeString(mode, "typo");
            assertThrows(java.io.IOException.class, () -> RecoveryMode.read(temp));
        }
    }
    @Test void progressBackfillsOnlyVerifiedFilesAndRetriesOnlyFailedCopies() throws Exception {
        try (var paths = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS)) {
            paths.when(ConfigUtil::getConfigDir).thenReturn(temp.toFile());
            String batch = Settings.load(temp, new ArrayList<>()).config().getBatchId();
            CONFIG.setBatchId(batch).setDownloadPathTemplate(dir.toString()).setAutoDisabled(true);
            ani.setFormBatch(batch).setUrl(local.base + "/rss/main").setUpload(false)
                    .setMessage(false).setTotalEpisodeNumber(1);
            SubscriptionRules.initialize(ani);
            register();
            DownloadService downloads = new DownloadService();
            var preview = new DownloadService.Operation(ani.getId(), "PREVIEW", null, null, null, null);
            var view = downloads.progress(preview);
            assertTrue(view.review());
            view = downloads.progress(new DownloadService.Operation(ani.getId(), "CONFIRM", view.range(),
                    view.revision(), null, null));
            assertTrue(view.ended());
            ani.setUpload(true);
            view = downloads.progress(preview);
            assertFalse(view.ended());
            assertEquals(EpisodePlan.Status.UPLOAD, view.rows().get(0).status());
            assertEquals(Map.of(FILES, 1), local.calls());
            view = downloads.progress(new DownloadService.Operation(ani.getId(), "RUN", null, view.revision(), null, null));
            assertEquals(Map.of(FILES, 1), local.calls());
            local.script(COPY, accepted("copy-1", VIDEO), accepted("copy-2", VIDEO));
            local.script(ID, task("copy-1", 7));
            assertTrue(copy());
            poll();
            view = downloads.progress(preview);
            assertTrue(view.rows().get(0).retry());
            assertFalse(view.rows().get(0).selectable());
            downloads.progress(new DownloadService.Operation(ani.getId(), "UPLOAD", null, view.revision(), null, 1d));
            local.script(QUERY + "?tid=copy-2", task("copy-2", 2));
            assertTrue(copy());
            poll();
            assertTrue(downloads.progress(preview).stopped());
            Files.delete(dir.resolve(VIDEO));
            assertTrue(downloads.progress(preview).ended());
            var calls = local.calls();
            new FileCleanupTask(downloads).run(new CleanupJournal(journal.store()), Clock.systemUTC(), new AtomicBoolean(true));
            assertEquals(calls, local.calls());
            assertEquals(Map.of(FILES, 1, COPY, 2, QUERY, 2), calls);
            System.out.println("08 判缺 OpenList=0，补传登记=0，上传 copy=2 info=2，清理 OpenList=0，qB add=0");
        }
    }
}
