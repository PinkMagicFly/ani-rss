package ani.rss.baseline;

import ani.rss.commons.GsonStatic;
import ani.rss.controller.AniController;
import ani.rss.download.BaseDownload;
import ani.rss.download.qBittorrent;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.Item;
import ani.rss.entity.TorrentsInfo;
import ani.rss.service.DownloadService;
import ani.rss.service.PreviewService.Source;
import ani.rss.state.DownloadJournal;
import ani.rss.state.StateStore;
import ani.rss.state.Activity;
import ani.rss.state.DownloadRules.*;
import ani.rss.state.TorrentIdentity;
import ani.rss.controller.CollectionController;
import ani.rss.dto.IdDTO;
import ani.rss.task.RssTask;
import cn.hutool.extra.spring.SpringUtil;
import ani.rss.entity.CollectionInfo;
import java.util.concurrent.*;
import java.util.Base64;
import ani.rss.entity.TorrentBan;
import ani.rss.entity.RssDownloadRuleTemplate;
import ani.rss.controller.TorrentController;
import cn.hutool.core.util.ObjectUtil;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.ItemsUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.bean.copier.CopyOptions;
import cn.hutool.core.util.ZipUtil;
import cn.hutool.http.HttpResponse;
import org.eclipse.bittorrent.TorrentFile;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static ani.rss.baseline.LocalServices.*;
import static ani.rss.util.other.ConfigUtil.CONFIG;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/** Characterization tests for v1.8. Update expectations when the corresponding behavior changes. */
@Isolated
class LegacyBaselineTests {
    @TempDir Path temp;
    private final Config originalConfig = BeanUtil.copyProperties(CONFIG, Config.class);
    private final List<Ani> originalAnis = List.copyOf(AniUtil.ANI_LIST);
    private final BaseDownload originalDownloader = TorrentUtil.DOWNLOAD;
    private final DownloadService downloads = new DownloadService();
    private MockedStatic<ConfigUtil> paths;
    private LocalServices local;
    private Ani series;

    @BeforeEach
    void loadBackup() throws IOException {
        local = new LocalServices();
        paths = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS);
        paths.when(ConfigUtil::getConfigDir).thenReturn(temp.toFile());
        ZipUtil.unzip(FIXTURES.resolve("backup.zip").toFile(), temp.toFile(), UTF_8);
        for (String file : List.of(ConfigUtil.FILE_NAME, AniUtil.FILE_NAME)) {
            assertEquals(-1, Files.mismatch(FIXTURES.resolve(file), temp.resolve(file)));
        }

        Config fixture = GsonStatic.fromJson(Files.readString(ConfigUtil.getConfigFile().toPath()), Config.class);
        BeanUtil.copyProperties(fixture, CONFIG, CopyOptions.create().setIgnoreNullValue(true));
        CONFIG.setDownloadToolHost(local.base)
                .setDownloadToolUsername("sample").setDownloadToolPassword("sample")
                .setDownloadPathTemplate(temp.resolve(fixture.getDownloadPathTemplate()).toString())
                .setOvaDownloadPathTemplate(temp.resolve(fixture.getOvaDownloadPathTemplate()).toString());
        AniUtil.load();
        for (Ani ani : AniUtil.ANI_LIST) {
            ani.setUrl(ani.getUrl().replace(ORIGIN, local.base));
            ani.getStandbyRssList().forEach(rss -> rss.setUrl(rss.getUrl().replace(ORIGIN, local.base)));
        }
        series = AniUtil.ANI_LIST.get(0);
        TorrentUtil.DOWNLOAD = new qBittorrent(downloads);
    }

    @AfterEach
    void restore() {
        if (paths != null) paths.close();
        if (local != null) local.close();
        BeanUtil.copyProperties(originalConfig, CONFIG);
        AniUtil.ANI_LIST.clear();
        AniUtil.ANI_LIST.addAll(originalAnis);
        TorrentUtil.DOWNLOAD = originalDownloader;
    }

    private Map<String, Object> preview(Ani draft, String sourceId) {
        AniController controller = new AniController();
        ReflectionTestUtils.setField(controller, "downloadService", downloads);
        return controller.previewAni(draft, sourceId).getData();
    }

    private static List<Item> rows(Map<String, Object> data) {
        return ((List<?>) data.get("items")).stream().map(Item.class::cast).toList();
    }

    private static List<Source> sources(Map<String, Object> data) {
        return ((List<?>) data.get("sources")).stream().map(Source.class::cast).toList();
    }

    @Test
    void orbitCombinedPreview() throws Exception {
        var before = GsonStatic.toJson(series);
        var data = preview(series, null);
        var items = rows(data);
        assertEquals(Map.of("GET /rss/main", 1, "GET /rss/mirror", 1, "GET /rss/alternate", 1), local.calls());
        assertEquals(List.of(1.0, 1.0, 1.0, 12.5), items.stream().map(Item::getLogicalEpisode).toList());
        assertEquals(List.of(true, false, false, true), items.stream().map(Item::getMaster).toList());
        assertEquals(4, items.stream().map(Item::getRowId).distinct().count());
        assertEquals(2, items.stream().limit(3).map(Item::getInfoHash).distinct().count());
        assertEquals("[Primary] Orbit S02E01", items.get(0).getReName());
        assertEquals("S02E12.5", items.get(3).getEpisodeMarkerToken());
        assertEquals(before, GsonStatic.toJson(series));
        assertFalse(TorrentUtil.torrentDirectory(temp.toFile(), series).exists());
        String sample = GsonStatic.toJson(data).replace(local.base, ORIGIN).replace(temp + "/", "");
        var fixture = Files.readString(FIXTURES.resolveSibling("preview-orbit.json"));
        assertEquals(com.google.gson.JsonParser.parseString(fixture), com.google.gson.JsonParser.parseString(sample));

        CONFIG.setSkip5(true).setStandbyRss(false);
        var second = preview(series, null);
        assertEquals(3, rows(second).size());
        assertTrue(sources(second).stream().noneMatch(s -> !s.master() && s.autoDownload()));
        assertEquals(items.stream().limit(3).map(Item::getRowId).toList(),
                rows(second).stream().map(Item::getRowId).toList());
        assertEquals(Map.of("GET /rss/main", 2, "GET /rss/mirror", 2, "GET /rss/alternate", 2), local.calls());
    }

    @Test
    void partialFailuresAndRetry() {
        CONFIG.setRssTimeout(1);
        var draft = ObjectUtil.clone(series).setUrl(local.base + "/rss/slow?token=secret");
        draft.getStandbyRssList().get(0).setUrl(local.base + "/rss/empty");
        var data = preview(draft, null);
        assertEquals(List.of("ERROR", "EMPTY", "SUCCESS"), sources(data).stream().map(Source::status).toList());
        assertEquals("请求超时", sources(data).get(0).error());
        assertEquals("Alternate", rows(data).get(0).getSubgroup());
        draft.setUrl(series.getUrl());
        assertEquals(2, rows(preview(draft, sources(data).get(0).sourceId())).size());
        draft.setUrl(local.base + "/rss/bad?secret");
        draft.getStandbyRssList().get(0).setUrl(local.base + "/rss/bad");
        var bad = preview(draft, null);
        assertEquals(List.of("HTTP 502", "HTTP 502", ""), sources(bad).stream().map(Source::error).toList());
        assertEquals(1, rows(bad).size());
        draft.setUrl(local.base + "/rss/empty");
        assertEquals(1, rows(preview(draft, null)).size());
        assertEquals(Map.of("GET /rss/slow", 1, "GET /rss/main", 1, "GET /rss/bad", 3,
                "GET /rss/empty", 2, "GET /rss/alternate", 3), local.calls());
    }

    @Test
    void draftUsesIndependentRulesAndNumbers() {
        CONFIG.setRssDownloadRuleTemplates(List.of(new RssDownloadRuleTemplate()
                .setEnable(true).setName("filter").setMustContain("missing")));
        var draft = ObjectUtil.clone(series).setId("").setSourceId(null).setOffsetScope("EPISODE");
        var mirror = draft.getStandbyRssList().get(0).setLabel("Draft").setOffset(2).setSourceId(null);
        draft.getStandbyRssList().get(1).setRssDownloadRuleName("filter");
        var data = preview(draft, null);
        assertEquals("FILTERED", sources(data).get(2).status());
        assertEquals(List.of(1.0, 3.0, 12.5), rows(data).stream().map(Item::getLogicalEpisode).toList());
        assertEquals(28.0, rows(data).get(0).getEpisode());
        assertEquals(3.0, rows(data).get(1).getMarkerEpisode());
        assertEquals("[Draft] Orbit S02E01", rows(data).get(1).getReName());
        assertNull(rows(data).get(0).getCached());
        assertNull(mirror.getSourceId());
        assertEquals(-27, draft.getOffset());
        java.util.Collections.reverse(draft.getStandbyRssList());
        assertEquals(rows(data), rows(preview(draft, null)));
        assertEquals(Map.of("GET /rss/main", 2, "GET /rss/mirror", 2, "GET /rss/alternate", 2), local.calls());
    }

    @Test
    void diskEvidenceNeverSavesATorrentOrMutatesBans() throws Exception {
        CONFIG.setRename(true).setFileExist(true);
        String hash = "3fb6ba0cff9ed82a689347f8d604f6dc63434fb6";
        series.setTorrentBans(List.of(new TorrentBan(hash, List.of())));
        Path dir = TorrentUtil.getTorrentDir(series).toPath();
        Path cache = Files.createFile(dir.resolve(hash + ".torrent"));
        Path marker = Files.createFile(dir.resolve("S02E01.episode"));
        Files.createFile(Files.createDirectories(Path.of(downloads.getDownloadPath(series))).resolve("Orbit S02E12.5.mkv"));
        var items = rows(preview(series, null));
        assertEquals(2, items.stream().filter(Item::getTorrentBanned).count());
        assertEquals(2, items.stream().filter(Item::getCached).count());
        assertEquals(3, items.stream().filter(Item::getEpisodeBanned).count());
        assertEquals(3, items.stream().filter(Item::getHistoryMarker).count());
        assertEquals(1, items.stream().filter(Item::getDiskFile).count());
        assertTrue(items.get(3).getDiskFile());
        assertEquals(2, dir.toFile().list().length);
        new TorrentController().deleteTorrent(series.getId(), hash + ",S02E01");
        assertFalse(Files.exists(cache));
        assertTrue(Files.exists(marker));
        assertEquals(hash, series.getTorrentBans().get(0).infoHash());
        assertEquals(List.of(1.0), series.getNotDownload());
        assertEquals(Map.of("GET /rss/main", 1, "GET /rss/mirror", 1, "GET /rss/alternate", 1), local.calls());
    }

    @Test
    void receiptsApplyOnlyToMatchingEpisodeAndHash() throws Exception {
        StateStore store = DownloadJournal.store();
        String hash = "3fb6ba0cff9ed82a689347f8d604f6dc63434fb6";
        long episode = store.episode(series.getId(), 2, "TV", java.math.BigDecimal.ONE);
        long candidate = store.candidate(episode, series.getSourceId(), hash, hash,
                java.math.BigDecimal.valueOf(28), -27, "BOTH", List.of());
        long download = store.enqueue(StateStore.Kind.DOWNLOAD, "d", episode, "v1", candidate, null, null);
        var claim = store.claim(download, 0, 30).orElseThrow();
        assertTrue(store.intent(claim, 1));
        assertTrue(store.accepted(claim, hash, 2));
        long video = store.registerFile(download, "VIDEO", "1.mkv", 42, "v", null, "/downloads/1.mkv");
        long copy = store.enqueue(StateStore.Kind.COPY, "v", episode, "v1", null, video, "/cloud");
        var upload = store.claim(copy, 3, 30).orElseThrow();
        assertTrue(store.intent(upload, 4));
        assertTrue(store.complete(upload, "ok", 5, 30L));
        var items = rows(preview(series, null));
        assertEquals(List.of("ACCEPTED", "ACCEPTED", "NONE", "NONE"), items.stream().map(Item::getQbStatus).toList());
        assertEquals(List.of("SUCCEEDED", "SUCCEEDED", "NONE", "NONE"), items.stream().map(Item::getUploadStatus).toList());
        assertTrue(items.stream().noneMatch(Item::getLocal));
        assertEquals(Map.of("GET /rss/main", 1, "GET /rss/mirror", 1, "GET /rss/alternate", 1), local.calls());
    }

    @Test
    void incompleteFeedsAndMissingMetadataStayLocal() {
        var draft = ObjectUtil.clone(series).setUrl("").setBgmUrl("").setJpTitle("")
                .setCustomRenameTemplateEnable(true).setCustomRenameTemplate("${title} ${episodeTitle} ${jpTitle}");
        draft.getStandbyRssList().get(0).setUrl("");
        var data = preview(draft, null);
        assertEquals(List.of("ERROR", "ERROR", "SUCCESS"), sources(data).stream().map(Source::status).toList());
        assertEquals("Orbit ${episodeTitle} ${jpTitle}", rows(data).get(0).getReName());
        assertEquals(Map.of("GET /rss/alternate", 1), local.calls());
    }

    @Test
    void negativeOffsetCanAffectFilenameOrMarkerIndependently() {
        series.setOffsetScope(Ani.OFFSET_SCOPE_RENAME);
        Item renameOnly = ItemsUtil.getItems(series).get(0);
        assertEquals(1.0, renameOnly.getEpisode());
        assertEquals("S02E28", renameOnly.getEpisodeMarkerToken());

        series.setOffsetScope(Ani.OFFSET_SCOPE_EPISODE);
        Item markerOnly = ItemsUtil.getItems(series).get(0);
        assertEquals(28.0, markerOnly.getEpisode());
        assertEquals("S02E01", markerOnly.getEpisodeMarkerToken());
        assertEquals(Map.of("GET /rss/main", 2), local.calls());
    }

    @Test
    void oldBanBlocksEveryHashForFileEpisodeOne() {
        CONFIG.setSkip5(true);
        assertTrue(TorrentUtil.DOWNLOAD.login(true, CONFIG));
        assertEquals(new DownloadService.DownloadAniResult(3, 0), downloads.downloadAni(series));
        assertEquals(Map.of("POST /api/v2/auth/login", 1, INFO, 1,
                "GET /rss/main", 1, "GET /rss/mirror", 1, "GET /rss/alternate", 1), local.calls());
        assertTrue(ItemsUtil.episodeMarkerNumbers(series).isEmpty());
    }

    @Test
    void markerOnlyAfterConfirmedAddWhileQbIsStillDownloading() throws IOException {
        CONFIG.setSkip5(true);
        series.getNotDownload().clear();
        assertTrue(TorrentUtil.DOWNLOAD.login(true, CONFIG));
        Item first = ItemsUtil.getItems(series).get(0);
        Path marker = TorrentUtil.getEpisodeMarker(series, first).toPath();
        assertFalse(Files.exists(marker));
        AtomicBoolean seenAtAdd = new AtomicBoolean();
        local.onAdd = () -> {
            seenAtAdd.set(Files.isRegularFile(marker));
            local.torrents = """
                    [{"tags":"ani-rss","hash":"%s","name":"Orbit","save_path":"/downloads",
                      "state":"downloading","completed":0,"size":7}]
                    """.formatted(first.getInfoHash());
        };

        assertEquals(new DownloadService.DownloadAniResult(1, 1), downloads.downloadAni(series));
        assertFalse(seenAtAdd.get());
        assertEquals(0, Files.size(marker));
        var task = TorrentUtil.DOWNLOAD.getTorrentsInfos().get(0);
        assertEquals(TorrentsInfo.State.downloading, task.getState());
        assertEquals(0.0, task.getProgress());
        assertEquals(1, series.getCurrentEpisodeNumber());
        assertFalse(Files.exists(Path.of(downloads.getDownloadPath(series))));
        var torrent = new TorrentFile(TorrentUtil.getTorrent(series, first));
        assertEquals(first.getInfoHash(), torrent.getHexHash().toLowerCase());
        assertEquals(Map.of("POST /api/v2/auth/login", 1, INFO, 5, ADD, 1,
                "GET /rss/main", 2, "GET /main/" + first.getInfoHash() + ".torrent", 1), local.calls());
    }

    private Snapshot update(long revision, Change... changes) throws Exception {
        var request = new Request(series.getId(), series.getFormBatch(), revision, List.of(changes));
        return new AniController().downloadRules(request).getData();
    }

    private Change torrent(Item item, Action action) {
        return new Change(Scope.TORRENT, action, null, null, item.getInfoHash(), TorrentIdentity.aliases(item));
    }

    private Change episode(double logical, Action action) {
        return new Change(Scope.EPISODE, action, logical, logical, null, List.of());
    }

    private String receipt(Item item) {
        return """
                [{"tags":"ani-rss","hash":"%s","name":"Orbit","save_path":"/downloads",
                  "state":"downloading","completed":0,"size":7}]
                """.formatted(item.getInfoHash());
    }

    @Test
    void twoScopesStaleBatchAndReload() throws Exception {
        var first = rows(preview(series, null));
        assertEquals(3, first.stream().filter(Item::getEpisodeBanned).count());
        update(0, episode(1, Action.ALLOW));
        Ani stale = ObjectUtil.clone(series);
        Change ban = torrent(first.get(0), Action.BAN);
        assertEquals(2, update(1, ban).ruleRevision());
        assertFalse(update(1, ban).conflict());
        var conflict = update(1, ban, episode(12.5, Action.BAN));
        assertTrue(conflict.conflict());
        assertTrue(conflict.episodeBans().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new AniController().setAni(stale));
        var state = rows(preview(stale, null));
        assertEquals(List.of(true, true, false, false), state.stream().map(Item::getTorrentBanned).toList());
        update(2, episode(1, Action.BAN), episode(12.5, Action.BAN));
        assertEquals(4, rows(preview(series, null)).stream().filter(Item::getEpisodeBanned).count());
        update(3, episode(1, Action.ALLOW));
        assertEquals(List.of(true, true, false, true), rows(preview(series, null)).stream()
                .map(i -> i.getTorrentBanned() || i.getEpisodeBanned()).toList());
        String hash = first.get(0).getInfoHash();
        Files.createFile(TorrentUtil.getTorrentDir(series).toPath().resolve(hash + ".torrent"));
        new TorrentController().deleteTorrent(series.getId(), hash);
        series.setTitle("Renamed").setOffset(-26);
        java.util.Collections.reverse(series.getStandbyRssList());
        AniUtil.sync();
        AniUtil.load();
        series = AniUtil.ANI_LIST.get(0);
        assertEquals(2, rows(preview(series, null)).stream().filter(Item::getTorrentBanned).count());
        assertTrue(update(4, torrent(first.get(1), Action.ALLOW)).torrentBans().isEmpty());
        assertFalse(local.calls().containsKey(ADD));
    }

    @Test
    void missingHashResolvesAndBlocksAliasesBeforeCaching() throws Exception {
        update(0, episode(1, Action.ALLOW));
        var items = rows(preview(series, null));
        var item = items.get(0);
        String hash = item.getInfoHash();
        assertEquals(hash, TorrentIdentity.hash("MAGNET:?dn=name&xt=urn%3Abtih%3A" + hash.toUpperCase()));
        assertEquals(hash, TorrentIdentity.hash("https://mirror.invalid/" + hash.toUpperCase() + ".torrent?x=1"));
        assertNull(TorrentIdentity.hash("guess.torrent"));
        var provisional = new Change(Scope.TORRENT, Action.BAN, null, null, null, List.of("entry:abc", "old-link"));
        update(1, provisional);
        assertEquals(DownloadJournal.Reason.IDENTITY_UNKNOWN, DownloadJournal.reason(series, items.get(2)));
        item.setInfoHash(null).setEntryId("entry:abc");
        assertNull(TorrentUtil.saveTorrent(series, item));
        assertEquals(hash, series.getTorrentBans().get(0).infoHash());
        assertFalse(TorrentUtil.getTorrent(series, item).exists());
        assertEquals(DownloadJournal.Reason.TORRENT_BANNED, DownloadJournal.reason(series, items.get(1)));
        assertEquals(DownloadJournal.Reason.ALLOW, DownloadJournal.reason(series, items.get(2)));
        assertFalse(local.calls().containsKey(ADD));
    }

    @Test
    void blockedMainAndMirrorAllowOnlyAlternate() throws Exception {
        CONFIG.setSkip5(true);
        var items = rows(preview(series, null));
        update(0, episode(1, Action.ALLOW), torrent(items.get(0), Action.BAN));
        assertTrue(TorrentUtil.DOWNLOAD.login(true, CONFIG));
        local.onAdd = () -> local.torrents = receipt(items.get(2));
        assertEquals(1, downloads.downloadAni(series).addedCount());
        assertEquals(1, local.calls().get(ADD));
        assertTrue(local.calls().keySet().stream().noneMatch(k -> k.contains("/main/") || k.contains("/mirror/")));
        assertEquals(items.get(2).getInfoHash(), update(1).submitted().get(0).infoHash());
    }

    @Test
    void disableAfterClaimBeforePostCancelsEvenWithOldCache() throws Exception {
        update(0, episode(1, Action.ALLOW));
        Item item = ItemsUtil.getItems(series).get(0);
        var cached = TorrentUtil.saveTorrent(series, item);
        assertNotNull(cached);
        assertTrue(TorrentUtil.DOWNLOAD.login(true, CONFIG));
        CountDownLatch atLookup = new CountDownLatch(1), resume = new CountDownLatch(1);
        local.onLookup = () -> {
            atLookup.countDown();
            try { assertTrue(resume.await(10, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        };
        var worker = CompletableFuture.supplyAsync(() -> {
            try (var mock = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS)) {
                mock.when(ConfigUtil::getConfigDir).thenReturn(temp.toFile());
                return TorrentUtil.DOWNLOAD.download(ObjectUtil.clone(series), item, "/downloads", cached, false);
            }
        });
        try {
            assertTrue(atLookup.await(10, TimeUnit.SECONDS));
            assertEquals("CLAIMED", rows(preview(series, null)).get(0).getQbStatus());
            assertTrue(update(1, torrent(item, Action.BAN)).submitted().isEmpty());
            assertEquals("CANCELLED", rows(preview(series, null)).get(0).getQbStatus());
        } finally {
            resume.countDown();
        }
        assertFalse(worker.get(10, TimeUnit.SECONDS));
        assertFalse(TorrentUtil.DOWNLOAD.download(series, item, "/downloads", cached, false));
        assertFalse(local.calls().containsKey(ADD));
        assertFalse(TorrentUtil.getEpisodeMarker(series, item).exists());
        update(2, torrent(item, Action.ALLOW));
        assertFalse(local.calls().containsKey(ADD));
        local.onAdd = () -> local.torrents = receipt(item);
        assertTrue(downloads.download(series, item, "/downloads", cached));
        assertEquals("ACCEPTED", update(3, torrent(item, Action.BAN)).submitted().get(0).status());
        assertEquals(1, local.calls().get(ADD));
        assertTrue(local.calls().keySet().stream().noneMatch(k -> k.contains("delete")));
    }

    @Test
    void rejectedAndUnconfirmedAddsDoNotAdvanceOrResend() throws Exception {
        update(0, episode(1, Action.ALLOW));
        Item item = ItemsUtil.getItems(series).get(0);
        var cached = TorrentUtil.saveTorrent(series, item);
        assertTrue(TorrentUtil.DOWNLOAD.login(true, CONFIG));
        local.addResponse = "Fails.";
        assertFalse(downloads.download(series, item, "/downloads", cached));
        assertTrue(update(1).submitted().isEmpty());
        local.addResponse = "Ok.";
        assertFalse(downloads.download(series, item, "/downloads", cached));
        assertEquals("UNKNOWN", update(1).submitted().get(0).status());
        assertFalse(downloads.download(series, item, "/downloads", cached));
        assertEquals(2, local.calls().get(ADD));
        assertFalse(TorrentUtil.getEpisodeMarker(series, item).exists());
        local.torrents = receipt(item);
        DownloadJournal.reconcile(series, TorrentUtil.DOWNLOAD.getTorrentsInfos());
        assertEquals("ACCEPTED", update(1).submitted().get(0).status());
        assertTrue(TorrentUtil.getEpisodeMarker(series, item).exists());
    }

    @Test
    void startupBindsInterruptedQbOnlyByHashAndPath() throws Exception {
        update(0, episode(1, Action.ALLOW));
        Item item = ItemsUtil.getItems(series).get(0);
        assertNotNull(TorrentUtil.saveTorrent(series, item));
        var store = DownloadJournal.store();
        var claim = DownloadJournal.begin(store, series, item, "/downloads").orElseThrow();
        assertTrue(store.intent(claim, System.currentTimeMillis()));
        var rename = new ani.rss.task.RenameTask();
        ReflectionTestUtils.setField(rename, "downloadService", downloads);
        local.torrents = receipt(item).replace("/downloads", "/elsewhere");
        store.restart();
        rename.recover();
        assertEquals("UNKNOWN", update(1).submitted().get(0).status());
        assertFalse(TorrentUtil.getEpisodeMarker(series, item).exists());
        local.torrents = receipt(item);
        for (int i=0; i<2; i++) {
            store.restart();
            rename.recover();
            assertEquals("ACCEPTED", update(1).submitted().get(0).status());
            assertTrue(TorrentUtil.getEpisodeMarker(series, item).exists());
        }
        assertFalse(local.calls().containsKey(ADD));
        assertFalse(local.calls().containsKey(COPY));
    }

    @Test
    void legacyZipHasNoDeletionAuthority() throws Exception {
        Path video = Files.writeString(Files.createDirectories(temp.resolve("downloads")).resolve("Orbit S02E01.mkv"), "content");
        var cleanup = new ani.rss.state.CleanupJournal(DownloadJournal.store());
        cleanup.restore();
        new ani.rss.task.FileCleanupTask(downloads).run(cleanup, java.time.Clock.systemUTC(), new AtomicBoolean(true));
        assertTrue(Files.exists(video));
        assertTrue(cleanup.files().isEmpty());
        assertTrue(local.calls().isEmpty());
    }

    @Test
    void creationManualRefreshAndScheduledEntryPointsRespectTheSameBan() throws Exception {
        CONFIG.setSkip5(true);
        var first = ItemsUtil.getItems(series).get(0);
        var draft = ObjectUtil.clone(series).setId("added").setTitle("New Orbit").setFormBatch(null)
                .setEnable(true).setNotDownload(List.of()).setStandbyRssList(List.of(series.getStandbyRssList().get(0)))
                .setTorrentBans(List.of(new TorrentBan(first.getInfoHash(), List.of())));
        var controller = new AniController();
        ReflectionTestUtils.setField(controller, "downloadService", downloads);
        try (var activity = mockStatic(Activity.class);
             var spring = mockStatic(SpringUtil.class)) {
            activity.when(() -> Activity.submit(org.mockito.ArgumentMatchers.any(Runnable.class)))
                    .thenAnswer(invocation -> {
                        invocation.getArgument(0, Runnable.class).run();
                        return null;
                    });
            spring.when(() -> SpringUtil.getBean(DownloadService.class)).thenReturn(downloads);
            assertEquals(200, controller.addAni(draft).getCode());
            assertEquals(200, controller.refreshAni(new IdDTO().setId("added")).getCode());
            assertEquals(200, controller.refreshAll().getCode());
            draft.setLastRssCheckTime(0L);
            RssTask.download(new AtomicBoolean(true));
        }
        assertEquals(4, local.calls().get("GET /rss/mirror"));
        assertEquals(5, local.calls().get("GET /rss/main"));
        assertFalse(local.calls().containsKey(ADD));
        assertTrue(ItemsUtil.episodeMarkerNumbers(draft).isEmpty());
    }

    @Test
    void pendingConfirmationIsVisibleAndNeverCancelled() throws Exception {
        update(0, episode(1, Action.ALLOW));
        Item item = ItemsUtil.getItems(series).get(0);
        var cached = TorrentUtil.saveTorrent(series, item);
        assertTrue(TorrentUtil.DOWNLOAD.login(true, CONFIG));
        CountDownLatch pending = new CountDownLatch(1), release = new CountDownLatch(1);
        local.onAdd = () -> {
            local.torrents = receipt(item);
            local.onLookup = () -> {
                pending.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            };
        };
        var worker = CompletableFuture.supplyAsync(() -> {
            try (var mock = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS)) {
                mock.when(ConfigUtil::getConfigDir).thenReturn(temp.toFile());
                return downloads.download(series, item, "/downloads", cached);
            }
        });
        try {
            assertTrue(pending.await(10, TimeUnit.SECONDS));
            var snapshot = update(1, torrent(item, Action.BAN));
            assertEquals("INTENT", snapshot.submitted().get(0).status());
            assertFalse(TorrentUtil.getEpisodeMarker(series, item).exists());
        } finally {
            release.countDown();
        }
        assertTrue(worker.get(10, TimeUnit.SECONDS));
        assertEquals("ACCEPTED", update(2).submitted().get(0).status());
        assertTrue(TorrentUtil.getEpisodeMarker(series, item).exists());
        assertEquals(1, local.calls().get(ADD));
        assertTrue(local.calls().keySet().stream().noneMatch(k -> k.contains("delete")));
    }

    @Test
    void draftHasNoOrphanRulesAndPersistsWithSubscription() throws Exception {
        var draft = ObjectUtil.clone(series).setId("new-series").setSourceId(null).setFormBatch(null)
                .setTitle("Draft Orbit").setNotDownload(List.of()).setEpisodeBans(List.of(12.5));
        var item = rows(preview(draft, null)).get(0);
        draft.setTorrentBans(List.of(new TorrentBan(item.getInfoHash().toUpperCase(), List.of(item.getTorrent()))));
        assertEquals(2, rows(preview(draft, null)).stream().filter(Item::getTorrentBanned).count());
        assertFalse(Files.readString(temp.resolve(AniUtil.FILE_NAME)).contains("new-series"));
        try (var activity = mockStatic(Activity.class)) {
            assertEquals(200, new AniController().addAni(draft).getCode());
        }
        AniUtil.load();
        var saved = AniUtil.ANI_LIST.stream().filter(a -> "new-series".equals(a.getId())).findFirst().orElseThrow();
        assertEquals(item.getInfoHash(), saved.getTorrentBans().get(0).infoHash());
        assertEquals(List.of(12.5), saved.getEpisodeBans());
        assertTrue(AniUtil.ANI_LIST.get(0).getTorrentBans().isEmpty());
        assertFalse(local.calls().containsKey(ADD));
    }

    @Test
    void failedSaveKeepsRulesAndRevision() throws Exception {
        var before = Files.readString(temp.resolve(AniUtil.FILE_NAME));
        Files.createFile(temp.resolve(".switch"));
        assertThrows(java.io.UncheckedIOException.class, () -> update(0, episode(1, Action.ALLOW)));
        assertEquals(0, series.getRuleRevision());
        assertEquals(List.of(1.0), series.getNotDownload());
        assertEquals(before, Files.readString(temp.resolve(AniUtil.FILE_NAME)));
    }

    @Test
    void hashlessGuidSurvivesChangedLinkAndCannotHideBehindCache() throws Exception {
        update(0, episode(1, Action.ALLOW));
        var first = ItemsUtil.getItems(series).get(0);
        String xml = """
                <rss><channel><item><title>Orbit - 28</title><guid>entry-123</guid>
                <enclosure url="http://fixture.invalid/opaque?token=one"/></item></channel></rss>
                """;
        Item item = ItemsUtil.getItems(series, xml, new Item()).get(0);
        assertNull(item.getInfoHash());
        update(1, torrent(item, Action.BAN));
        Item changed = ItemsUtil.getItems(series, xml.replace("token=one", "token=two"), new Item()).get(0);
        assertEquals(item.getEntryId(), changed.getEntryId());
        assertEquals(DownloadJournal.Reason.TORRENT_BANNED, DownloadJournal.reason(series, changed));
        var cached = TorrentUtil.getTorrent(series, first);
        Files.copy(FIXTURES.resolve(first.getInfoHash() + ".torrent"), cached.toPath());
        assertNull(TorrentUtil.saveTorrent(series, changed.setInfoHash(first.getInfoHash())));
        assertEquals(first.getInfoHash(), series.getTorrentBans().get(0).infoHash());
        assertFalse(TorrentUtil.getEpisodeMarker(series, first).exists());
        assertFalse(local.calls().containsKey(ADD));
    }

    @Test
    void collectionCannotBypassHashOrEpisode() throws Exception {
        var item = ItemsUtil.getItems(series).get(0);
        var draft = ObjectUtil.clone(series).setCustomEpisode(true).setCustomEpisodeStr("orbit([0-9]+)")
                .setCustomEpisodeGroupIndex(1).setDownloadPath("/downloads");
        var info = new CollectionInfo().setAni(draft).setTorrent(Base64.getEncoder().encodeToString(
                Files.readAllBytes(FIXTURES.resolve(item.getInfoHash() + ".torrent"))));
        var controller = new CollectionController();
        ReflectionTestUtils.setField(controller, "downloadService", downloads);
        assertEquals(1, CollectionController.preview(info).size());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> controller.startCollection(info))
                .getMessage().contains("受禁集"));
        draft.setOffset(0);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> controller.startCollection(info))
                .getMessage().contains("受禁集"));
        update(0, episode(1, Action.ALLOW), torrent(item, Action.BAN));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> controller.startCollection(info))
                .getMessage().contains("种子已禁止"));
        assertFalse(local.calls().containsKey(ADD));
    }

    @Test
    void ovaHasNoSeasonTokenAndLateStartOnlyReportsInternalGap() throws IOException {
        Ani ova = AniUtil.ANI_LIST.get(1);
        Item special = ItemsUtil.getItems(ova).get(0);
        assertEquals(ova.getTitle(), special.getReName());
        assertNull(TorrentUtil.getEpisodeMarker(ova, special));
        assertEquals(temp.resolve("movies/Orbit Special").toString(), downloads.getDownloadPath(ova));

        Ani late = AniUtil.ANI_LIST.get(2);
        assertTrue(late.getDownloadNew());
        assertEquals(List.of(7, 9), List.copyOf(ItemsUtil.episodeMarkerNumbers(late)));
        assertEquals(List.of(8), ItemsUtil.omitList(late));
        Item last = ItemsUtil.getItems(late).get(0);
        Path cached = TorrentUtil.getTorrent(late, last).toPath();
        assertEquals(-1, Files.mismatch(FIXTURES.resolve(temp.relativize(cached)), cached));
        assertEquals(last.getInfoHash(), new TorrentFile(cached.toFile()).getHexHash().toLowerCase());
        assertEquals(Map.of("GET /rss/ova", 1, "GET /rss/late", 1), local.calls());
    }

    @Test
    void onlyLocalServiceProbesAreAllowed() {
        assertThrows(AssertionError.class, () -> ProxySelector.getDefault().select(URI.create(ORIGIN)));
        assertThrows(AssertionError.class, () -> ProxySelector.getDefault().select(URI.create("http://127.0.0.1:1")));
        assertTrue(probe(PUSH).contains("\"code\":0"));
        assertTrue(probe(COPY).contains("\"id\":\"copy-1\""));
        assertTrue(probe(LIST).contains("\"name\":\"sample.mkv\""));
        assertEquals(Map.of(PUSH, 1, COPY, 1, LIST, 1), local.calls());
    }

    private String probe(String route) {
        return HttpReq.post(local.base + route.substring("POST ".length())).body("{}").thenFunction(HttpResponse::body);
    }
}
