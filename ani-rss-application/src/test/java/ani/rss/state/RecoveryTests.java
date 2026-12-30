package ani.rss.state;

import ani.rss.entity.TorrentBan;
import ani.rss.entity.RssDownloadRuleTemplate;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

import static ani.rss.state.Settings.*;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryTests {
    static final Path FIXTURES = Path.of("src/test/resources/v18");
    static final Path ZIP = FIXTURES.resolve("backup.zip");
    static final String MARKER = "torrents/L/Late/Season 1/S01E07.episode";
    @TempDir Path root;
    LocalFiles files;
    final List<String> calls = new ArrayList<>();
    final LocalFiles.Runtime runtime = new LocalFiles.Runtime() {
        public void pause() { calls.add("pause"); }
        public void reload() throws Exception { calls.add("load"); load(root, new HashSet<>()); }
        public void resume() { calls.add("resume"); }
    };

    @BeforeEach
    void setup() throws Exception {
        files = new LocalFiles(root);
        try (var in = Files.newInputStream(ZIP)) {
            assertTrue(files.restore(in, runtime).contains("缺少 img"));
        }
        calls.clear();
    }

    Settings.Batch batch() throws IOException { return load(root, new HashSet<>()); }

    String sql(String query) throws Exception {
        try (var db = StateStore.connect(root.resolve(StateStore.FILE)); var stmt = db.createStatement();
             var rows = stmt.executeQuery(query)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    @Test void savedSettingsCannotCarryAnOldReleaseIdentity() throws Exception {
        var config = batch().config().setVersion("3.0.24").setBuildInfo("68cb7f51");
        files.saveConfig(config);
        var json = read(root.resolve(CONFIG)).getAsJsonObject();
        assertFalse(json.has("version"));
        assertFalse(json.has("buildInfo"));
        assertEquals(1, json.get("schemaVersion").getAsInt());
        assertEquals(config.getBatchId(), batch().config().getBatchId());
    }

    @Test void templateAndOverrideRoundTrip() throws Exception {
        var before = batch();
        var config = before.config();
        var templates = new ArrayList<RssDownloadRuleTemplate>();
        for (int i = 1; i <= 17; i++) templates.add(new RssDownloadRuleTemplate().setName("Orbit " + i)
                .setEnable(i != 2).setUseRegex(true).setMustContain("1080[Pp]").setMustNotContain("合集" + i));
        config.setRssDownloadRuleTemplates(templates).setProxy(true).setProxyHost("localhost").setProxyPort(8080)
                .setCustomTags(List.of("global")).setRenameTemplate("Orbit S${season}E${episode}");
        var ani = before.subscriptions().get(0);
        ani.setRssDownloadRuleName("Orbit 17").setOffset(-27).setOffsetScope("RENAME")
                .setCustomDownloadPath(true).setDownloadPath("/downloads/Orbit")
                .setCustomUploadEnable(true).setCustomUploadPathTarget("/cloud/Orbit")
                .setCustomTagsEnable(true).setCustomTags(List.of("sample"))
                .setCustomRenameTemplateEnable(true).setCustomRenameTemplate("[test] S${season}E${episode}");
        ani.getStandbyRssList().get(0).setRssDownloadRuleName("Orbit 4").setOffset(-3);
        files.saveConfig(config);
        files.saveSubscriptions(config.getBatchId(), before.subscriptions());
        var zip = new ByteArrayOutputStream();
        files.snapshot(zip);
        files.restore(new ByteArrayInputStream(zip.toByteArray()), runtime);
        files.startup();
        var after = batch();
        var restored = after.subscriptions().get(0);
        assertEquals(templates, after.config().getRssDownloadRuleTemplates());
        assertTrue(after.config().getProxy());
        assertEquals(config.getProxyHost(), after.config().getProxyHost());
        assertEquals(config.getCustomTags(), after.config().getCustomTags());
        assertEquals(config.getRenameTemplate(), after.config().getRenameTemplate());
        assertEquals(ani.getStandbyRssList(), restored.getStandbyRssList());
        assertEquals(ani.getOffset(), restored.getOffset());
        assertEquals(ani.getOffsetScope(), restored.getOffsetScope());
        assertEquals(ani.getRssDownloadRuleName(), restored.getRssDownloadRuleName());
        assertTrue(restored.getCustomDownloadPath() && restored.getCustomUploadEnable()
                && restored.getCustomTagsEnable() && restored.getCustomRenameTemplateEnable());
        assertEquals(ani.getCustomTags(), restored.getCustomTags());
        assertEquals(ani.getDownloadPath(), restored.getDownloadPath());
        assertEquals(ani.getCustomUploadPathTarget(), restored.getCustomUploadPathTarget());
        assertEquals(ani.getCustomRenameTemplate(), restored.getCustomRenameTemplate());
    }

    @Test
    void legacyTwiceHasOnlyUnconfirmedHistory() throws Exception {
        var first = batch();
        Files.writeString(root.resolve("img/other"), "old");
        new StateStore(root).observeTag("hash", "tag");
        try (var in = Files.newInputStream(ZIP)) { files.restore(in, runtime); }
        assertEquals(List.of("pause", "load", "resume"), calls);
        assertFalse(Files.exists(root.resolve("img/other")));
        files.startup();
        assertEquals(3, batch().subscriptions().size());
        assertEquals(first.subscriptions().get(0).getSourceId(), batch().subscriptions().get(0).getSourceId());
        assertFalse(batch().subscriptions().get(0).getMessage());
        assertFalse(batch().subscriptions().get(0).getUpload());
        assertEquals("3", sql("SELECT count(*) FROM history WHERE subscription_id='sample-late' AND status='UNCONFIRMED'"));
        assertEquals("2", sql("SELECT count(*) FROM history WHERE kind='MARKER'"));
        assertEquals("0", sql("SELECT count(*) FROM work"));
        assertEquals(0, Files.size(root.resolve(MARKER)));
    }

    @Test
    void simultaneousWalExportsOpenIndependently() throws Exception {
        Files.writeString(root.resolve("img/cover"), "image");
        Files.writeString(root.resolve("files/attachment"), "file");
        Files.writeString(root.resolve(MARKER), "original");
        try (var db = StateStore.connect(root.resolve(StateStore.FILE)); var stmt = db.createStatement()) {
            stmt.execute("PRAGMA journal_mode=WAL");
            stmt.execute("INSERT INTO history(kind,location) VALUES('QB_TAG','hash/tag')");
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Callable<byte[]> export = () -> {
                    var out = new ByteArrayOutputStream();
                    files.snapshot(out);
                    return out.toByteArray();
                };
                for (var future : pool.invokeAll(List.of(export, export))) {
                    Path copy = Files.createTempDirectory(root, "copy");
                    Path dir = Files.createDirectory(copy.resolve("unpacked"));
                    Archive.extract(new ByteArrayInputStream(future.get()), dir, new HashSet<>());
                    new LocalFiles(dir).startup();
                    assertEquals("original", Files.readString(dir.resolve(MARKER)));
                    assertEquals("image", Files.readString(dir.resolve("img/cover")));
                    assertEquals("file", Files.readString(dir.resolve("files/attachment")));
                    try (var conn = StateStore.connect(dir.resolve(StateStore.FILE)); var st = conn.createStatement();
                         var rows = st.executeQuery("SELECT count(*) FROM history")) {
                        assertEquals(4, rows.getInt(1));
                    }
                }
            } finally { pool.shutdownNow(); }
        }
        var out = new ByteArrayOutputStream();
        files.snapshot(out);
        String id = batch().config().getBatchId();
        files.restore(new ByteArrayInputStream(out.toByteArray()), runtime);
        assertNotEquals(id, batch().config().getBatchId());
        assertEquals("4", sql("SELECT count(*) FROM history"));
        assertEquals("original", Files.readString(root.resolve(MARKER)));
        assertEquals(List.of(1.0), batch().subscriptions().get(0).getNotDownload());
    }

    static byte[] archive(Map<String,byte[]> extra) throws IOException {
        var out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            Map<String,byte[]> entries = new HashMap<>(extra);
            for (String file : List.of(CONFIG, ANI)) entries.putIfAbsent(file, Files.readAllBytes(FIXTURES.resolve(file)));
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    @Test
    void invalidInputNeverPausesOrChangesLiveFiles() throws Exception {
        byte[] data = Files.readAllBytes(ZIP);
        String initial = Files.readString(root.resolve(CONFIG));
        String ani = Files.readString(root.resolve(ANI));
        Files.writeString(root.resolve(MARKER), "untouched");
        for (byte[] bytes : List.of(Arrays.copyOf(data, data.length - 8),
                archive(Map.of("torrents/../img/path", data)), archive(Map.of("/abs", data)),
                archive(Map.of("database.db", data)), archive(Map.of(CONFIG, "{".getBytes())),
                archive(Map.of(ANI, "{\"schemaVersion\":2}".getBytes())),
                archive(Map.of(CONFIG, "{\"schemaVersion\":2}".getBytes())),
                archive(Map.of("state.db", data)), archive(Map.of("unexpected", data)))) {
            assertThrows(Exception.class, () -> files.restore(new ByteArrayInputStream(bytes), runtime));
            assertEquals(initial, Files.readString(root.resolve(CONFIG)));
            assertEquals(ani, Files.readString(root.resolve(ANI)));
            assertEquals("untouched", Files.readString(root.resolve(MARKER)));
        }
        assertTrue(calls.isEmpty());
    }

    @Test
    void reloadFailureRollsBackAndRestoresScheduling() throws Exception {
        Files.writeString(root.resolve(MARKER), "unchanged");
        String id = batch().config().getBatchId();
        try (var in = Files.newInputStream(ZIP)) {
            assertThrows(IOException.class, () -> files.restore(in, new LocalFiles.Runtime() {
                public void pause() { runtime.pause(); }
                public void resume() { runtime.resume(); }
                public void reload() throws Exception {
                    runtime.reload();
                    if (calls.size() == 2) throw new IOException("injected failure");
                }
            }));
        }
        assertEquals(List.of("pause", "load", "load", "resume"), calls);
        assertEquals("unchanged", Files.readString(root.resolve(MARKER)));
        assertEquals(id, batch().config().getBatchId());
        files.startup();
    }

    @Test
    void restartAfterPartialSwitchAndFutureVersions() throws Exception {
        String id = batch().config().getBatchId();
        String run = UUID.randomUUID().toString();
        Path dir = root.resolve(".batches").resolve(run);
        Files.createDirectories(dir.resolve("new"));
        Files.createDirectories(dir.resolve("before"));
        Files.write(dir.resolve("plan"), List.of("+" + CONFIG, "+" + ANI, "+state.db", "+torrents"));
        Files.writeString(root.resolve(".switch"), run);
        Files.move(root.resolve(CONFIG), dir.resolve("before").resolve(CONFIG));
        Files.copy(FIXTURES.resolve(CONFIG), root.resolve(CONFIG));
        Files.move(root.resolve(ANI), dir.resolve("before").resolve(ANI));
        files.startup();
        files.startup();
        assertEquals(id, batch().config().getBatchId());
        var loaded = batch();
        try (var db = StateStore.connect(root.resolve(StateStore.FILE)); var stmt = db.createStatement()) {
            stmt.execute("PRAGMA user_version=99");
        }
        assertThrows(Exception.class, files::startup);
        assertEquals("99", sql("PRAGMA user_version"));
        assertThrows(UncheckedIOException.class, () -> files.saveConfig(loaded.config()));
        assertThrows(UncheckedIOException.class, () -> files.saveSubscriptions(id, loaded.subscriptions()));
        JsonObject json = read(root.resolve(CONFIG)).getAsJsonObject();
        json.addProperty("schemaVersion", 99);
        Files.writeString(root.resolve(CONFIG), json.toString());
        assertThrows(Exception.class, files::startup);
        assertEquals(json, read(root.resolve(CONFIG)));
    }

    @Test
    void channelsSecretsAdvancedSettingsAndStaleForms() throws Exception {
        String channels = """
                {"downloadToolType":"qBittorrent","bgmToken":"removed","rssSleepMinutes":34,"notificationConfigList":[
                 {"notificationType":"OPEN_LIST_UPLOAD","enable":true,"retry":7,"openListUploadHost":"http://fixture.invalid",
                  "openListUploadApiKey":"test","openListUploadPath":"/dest","openListUploadLocalPathPrefix":"/src",
                  "openListUploadLocalOpenListPathPrefix":"/mapped","mailPassword":"removed","statusList":["DOWNLOAD_END"]},
                 {"notificationType":"SERVER_CHAN","enable":true,"serverChanType":"SERVER_CHAN_3",
                  "serverChanSendKey":"dummy","statusList":["ERROR","OMIT"]},
                 {"notificationType":"MAIL","mailPassword":"removed"}]}
                """;
        files.restore(new ByteArrayInputStream(archive(Map.of(CONFIG, channels.getBytes()))), runtime);
        String json = Files.readString(root.resolve(CONFIG));
        assertFalse(json.contains("removed"));
        assertFalse(json.contains("notificationConfigList"));
        var batch = batch();
        assertEquals(34, batch.config().getRssSleepMinutes());
        var upload = batch.config().getUploadSettings().get(0);
        var message = batch.config().getMessageSettings().get(0);
        assertEquals(7, upload.getRetry());
        assertEquals("/mapped", upload.getOpenListUploadLocalOpenListPathPrefix());
        assertEquals("test", upload.getOpenListUploadApiKey());
        assertEquals("SERVER_CHAN_3", message.getServerChanType().name());
        assertEquals("[ERROR, OMIT]", message.getStatusList().toString());
        assertFalse(message.getEnable());
        assertNull(message.getServerChanSendKey());
        var current = batch.subscriptions().get(0);
        var stale = batch().subscriptions().get(0);
        var edited = batch().subscriptions().get(0);
        String first = current.getStandbyRssList().get(0).getSourceId();
        Collections.reverse(edited.getStandbyRssList());
        edited.setTorrentBans(List.of(new TorrentBan("ABC", List.of("alias"))));
        edited.getNotDownload().add(12.5);
        // Simulate a versioned rule write. General form edits cannot modify rules anymore.
        edited.setRuleRevision(current.getRuleRevision() + 1);
        SubscriptionRules.initialize(edited);
        batch.subscriptions().set(0, edited);
        files.saveSubscriptions(batch.config().getBatchId(), batch.subscriptions());
        files.startup();
        var latest = batch().subscriptions().get(0);
        assertThrows(UncheckedIOException.class, () -> files.saveSubscriptions(batch.config().getBatchId(), List.of(stale)));
        assertEquals(1, latest.getRuleRevision());
        assertEquals(first, latest.getStandbyRssList().get(1).getSourceId());
        assertEquals("abc", latest.getTorrentBans().get(0).infoHash());
        assertEquals(List.of(1.0, 12.5), latest.getNotDownload());
        assertThrows(IllegalArgumentException.class, () -> SubscriptionRules.edit(latest, stale));
        String conflict = channels.replace("SERVER_CHAN\"", "OPEN_LIST_UPLOAD\"");
        assertThrows(IllegalArgumentException.class, () -> files.restore(new ByteArrayInputStream(archive(Map.of(CONFIG, conflict.getBytes()))), runtime));
    }
    @Test
    void legacyDisabledChannelsUnknownEnumsAndNullSwitchesStayInactive() throws Exception {
        String old = """
                {"downloadToolType":"Transmission","downloadToolPassword":"retired-key",
                 "bgmTokenType":"AUTO","bgmRefreshToken":"retired-key","githubToken":"retired-key",
                 "outTradeNo":"retired-key","customJs":"retired-key","upload":null,
                 "notificationConfigList":[null,{"notificationType":"OLD","enable":true,"shell":"retired-key"},
                   {"notificationType":"SERVER_CHAN","enable":null,"serverChanType":"SERVER_CHAN",
                    "serverChanSendKey":"retired-key","statusList":["DOWNLOAD_START"]},
                   {"notificationType":"OPEN_LIST_UPLOAD","enable":false,"openListUploadApiKey":"retired-key"},
                   {"notificationType":"SERVER_CHAN","enable":true,"serverChanType":"UNKNOWN",
                    "serverChanSendKey":"retired-key","statusList":[null,"OLD"]}]}
                """;
        var list = read(FIXTURES.resolve(ANI)).getAsJsonArray();
        var first = list.get(0).getAsJsonObject();
        for (String name : List.of("enable", "upload", "message")) first.add(name, com.google.gson.JsonNull.INSTANCE);
        first.addProperty("customCompletedPathTemplate", "retired-key");
        first.addProperty("totalEpisodeNumberLocked", true);
        byte[] input = archive(Map.of(CONFIG, old.getBytes(), ANI, list.toString().getBytes()));
        String report = files.restore(new ByteArrayInputStream(input), runtime);
        assertTrue(report.contains("暂停自动投递"));
        assertFalse((report + Files.readString(root.resolve(CONFIG)) + Files.readString(root.resolve(ANI))).contains("retired-key"));
        var data = batch();
        var config = data.config();
        assertEquals("", config.getDownloadToolType());
        assertFalse(config.getUpload());
        assertTrue(config.getUploadSettings().stream().noneMatch(n -> n.getEnable()));
        assertTrue(config.getMessageSettings().stream().noneMatch(n -> n.getEnable()));
        var ani = data.subscriptions().get(0);
        assertTrue(ani.getTotalEpisodeNumberLocked());
        assertFalse(ani.getEnable() || ani.getUpload() || ani.getMessage());
        assertEquals("0", sql("SELECT count(*) FROM work"));
    }

    @Test
    void nullOrMissingDownloadTypeDoesNotInheritDefaultAndExportDropsStaleSecrets() throws Exception {
        for (String old : List.of("{}", "{\"downloadToolType\":null}", "{\"downloadToolType\":\"other\"}")) {
            files.restore(new ByteArrayInputStream(archive(Map.of(CONFIG, old.getBytes()))), runtime);
            assertEquals("", batch().config().getDownloadToolType());
        }
        var json = read(root.resolve(CONFIG)).getAsJsonObject();
        json.addProperty("githubToken", "retired-key");
        json.addProperty("bgmToken", "retired-key");
        Files.writeString(root.resolve(CONFIG), json.toString());
        var output = new ByteArrayOutputStream();
        files.snapshot(output);
        Path dir = Files.createTempDirectory(root, "export");
        Archive.extract(new ByteArrayInputStream(output.toByteArray()), dir, new HashSet<>());
        assertFalse(Files.readString(dir.resolve(CONFIG)).contains("retired-key"));
        assertTrue(Files.readString(root.resolve(CONFIG)).contains("retired-key"));
    }

    @Test
    void validServerChanVariantsPreserveOnlyTheirOwnCredentials() throws Exception {
        for (boolean v3 : List.of(false, true)) {
            String old = """
                    {"downloadToolType":"qBittorrent","notificationConfigList":[{"notificationType":"SERVER_CHAN",
                     "enable":true,"serverChanType":"%s","retry":4,"statusList":["DOWNLOAD_END","old"],
                     "serverChanSendKey":"example-key","serverChan3ApiUrl":"https://example.invalid/send",
                     "openListUploadApiKey":"retired-key","telegramBotToken":"retired-key"}]}
                    """.formatted(v3 ? "SERVER_CHAN_3" : "SERVER_CHAN");
            files.restore(new ByteArrayInputStream(archive(Map.of(CONFIG, old.getBytes()))), runtime);
            var n = batch().config().getMessageSettings().get(0);
            assertTrue(n.getEnable());
            assertEquals(4, n.getRetry());
            assertEquals("[DOWNLOAD_END]", n.getStatusList().toString());
            String saved = Files.readString(root.resolve(CONFIG));
            assertFalse(saved.contains("retired-key"));
            assertEquals(v3, saved.contains("example.invalid/send"));
            assertEquals(!v3, saved.contains("example-key"));
        }
    }

    @Test
    void noSpaceDuringStagingOrWriteLeavesOldBatchIntact() throws Exception {
        String config = Files.readString(root.resolve(CONFIG));
        String ani = Files.readString(root.resolve(ANI));
        Files.writeString(root.resolve(MARKER), "present");
        try (var input = new FilterInputStream(Files.newInputStream(ZIP)) {
            @Override
            public int read(byte[] bytes, int offset, int len) throws IOException {
                throw new FileSystemException("input.zip", null, "No space left on device");
            }
        }) {
            assertThrows(FileSystemException.class, () -> files.restore(input, runtime));
        }
        assertTrue(calls.isEmpty());
        assertEquals(config, Files.readString(root.resolve(CONFIG)));
        assertEquals(ani, Files.readString(root.resolve(ANI)));
        assertEquals("present", Files.readString(root.resolve(MARKER)));
    }

    @Test
    void originalsRemainAvailableAndRetiredReferencesRemainValid() throws Exception {
        Path legacy = Files.createDirectory(root.resolve("legacy"));
        for (String file : List.of(CONFIG, ANI)) Files.copy(FIXTURES.resolve(file), legacy.resolve(file));
        LocalFiles instance = new LocalFiles(legacy);
        instance.startup();
        try (var entries = Files.list(legacy.resolve(".batches"))) {
            var before = entries.findFirst().orElseThrow().resolve("before");
            for (String file : List.of(CONFIG, ANI)) {
                assertEquals(-1, Files.mismatch(FIXTURES.resolve(file), before.resolve(file)));
            }
        }
        var batch = batch();
        batch.subscriptions().remove(2);
        assertThrows(UncheckedIOException.class, () ->
                files.saveSubscriptions(batch.config().getBatchId(), batch.subscriptions()));
        files.startup();
        assertTrue(batch().retired().isEmpty());
        assertEquals(3, batch().subscriptions().size());
    }

    private byte[] withDatabase(byte[] db) throws Exception {
        Map<String, byte[]> pack = new HashMap<>();
        pack.put(CONFIG, Files.readAllBytes(root.resolve(CONFIG)));
        pack.put(ANI, Files.readAllBytes(root.resolve(ANI)));
        pack.put("state.db", db);
        var manifest = new JsonObject();
        for (var member : pack.entrySet()) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(member.getValue());
            manifest.addProperty(member.getKey(), HexFormat.of().formatHex(digest));
        }
        pack.put("manifest.json", manifest.toString().getBytes());
        return archive(pack);
    }

    @Test
    void validManifestCannotHideDamagedDatabaseOrBadReferences() throws Exception {
        String initial = batch().config().getBatchId();
        Path db = root.resolve(StateStore.FILE);
        byte[] damaged = Files.readAllBytes(db);
        Arrays.fill(damaged, 0, 100, (byte) 0);
        byte[] invalid = withDatabase(damaged);
        assertThrows(SQLException.class, () -> files.restore(new ByteArrayInputStream(invalid), runtime));
        Path copy = Files.createTempDirectory(root, "other");
        Path dbCopy = Files.copy(db, copy.resolve(StateStore.FILE));
        new StateStore(copy).episode("nonexistent", 1, "TV", java.math.BigDecimal.ONE);
        byte[] stale = withDatabase(Files.readAllBytes(dbCopy));
        assertThrows(SQLException.class, () -> files.restore(new ByteArrayInputStream(stale), runtime));
        try (var conn = StateStore.connect(dbCopy); var statement = conn.createStatement()) {
            statement.execute("PRAGMA user_version=5");
        }
        byte[] future = withDatabase(Files.readAllBytes(dbCopy));
        var failure = assertThrows(SQLException.class, () -> files.restore(new ByteArrayInputStream(future), runtime));
        assertTrue(failure.getMessage().contains("版本不支持"));
        assertTrue(calls.isEmpty());
        assertEquals(initial, batch().config().getBatchId());
        assertEquals("0", sql("SELECT count(*) FROM episode"));
        assertTrue(Files.exists(root.resolve(MARKER)));
    }

}
