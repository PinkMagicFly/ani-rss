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
import ani.rss.service.EpisodePlan;
import java.util.Set;
import ani.rss.service.RssSchedule;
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
        series = AniUtil.ANI_LIST.get(0).setEnable(true);
        TorrentUtil.DOWNLOAD = new qBittorrent(downloads);
        confirmRange(series);
    }

    private void confirmRange(Ani ani) {
        try {
            var view = downloads.progress(new DownloadService.Operation(ani.getId(), "PREVIEW", null, null, null, null));
            downloads.progress(new DownloadService.Operation(ani.getId(), "CONFIRM", view.range(), view.revision(), null, null));
        } catch (java.sql.SQLException e) {
            throw new AssertionError(e);
        }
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

    private static final long SUNDAY = java.time.Instant.parse("2026-04-05T15:32:00Z").toEpochMilli();
    private static final String EMPTY = "<rss><channel/></rss>";

    private DownloadService.DownloadAniResult check(long time, boolean manual) {
        var clock = java.time.Clock.fixed(java.time.Instant.ofEpochMilli(time), java.time.ZoneOffset.UTC);
        var service = new DownloadService(clock, () -> 0);
        return service.downloadAni(new RssSchedule.Request(series, manual), () -> TorrentUtil.DOWNLOAD.login(true, CONFIG));
    }

    private void scheduledPair() {
        CONFIG.setSkip5(true).setRssSleepMinutes(30);
        series.setStandbyRssList(List.of(series.getStandbyRssList().get(0)))
                .setCustomRssScheduleEnable(true).setRssScheduleWeeks(List.of(1)).setRssScheduleTime("23:32");
        confirmRange(series);
    }

    @Test
    void sundayPartialFailureRetriesOnlyMainAndCompletesOnce() throws Exception {
        scheduledPair();
        series.getNotDownload().clear();
        String main = series.getSourceId(), mirror = series.getStandbyRssList().get(0).getSourceId();
        String xml = Files.readString(FIXTURES.resolve("main.xml")).replace(ORIGIN, local.base);
        local.script("GET /rss/main", EMPTY, "HTTP 502", "HTTP 502", xml);
        local.script("GET /rss/mirror", EMPTY, EMPTY);
        local.onAdd = () -> local.torrents = receipt(new Item().setInfoHash("3fb6ba0cff9ed82a689347f8d604f6dc63434fb6"));

        assertEquals("SUCCESS", check(SUNDAY - 60_000, true).status());
        assertEquals(0, series.getRssChecks().get(main).completedSlot());
        var partial = check(SUNDAY, false);
        assertEquals("PARTIAL", partial.status());
        assertEquals("HTTP 502", partial.sources().get(0).check().error());
        assertEquals("EMPTY", partial.sources().get(1).status());
        assertEquals(SUNDAY, series.getRssChecks().get(mirror).completedSlot());
        assertEquals(SUNDAY - 60_000, series.getRssChecks().get(main).lastSuccess());
        assertEquals(SUNDAY + 60_000, series.getRssChecks().get(main).nextRetryAt());
        assertEquals("SKIPPED", check(SUNDAY + 30_000, false).status());
        assertEquals("FAILED", check(SUNDAY + 60_000, false).status());
        assertEquals(SUNDAY + 360_000, series.getRssChecks().get(main).nextRetryAt());
        var retry = check(SUNDAY + 360_000, false);
        assertEquals(1, retry.addedCount());
        assertEquals(1, retry.sources().size());
        assertEquals(main, retry.sources().get(0).sourceId());
        assertEquals(0, series.getRssChecks().get(main).failures());
        assertEquals(SUNDAY, series.getRssChecks().get(main).completedSlot());
        assertEquals("SKIPPED", check(SUNDAY + 360_001, false).status());
        assertEquals(4, local.calls().get("GET /rss/main"));
        assertEquals(2, local.calls().get("GET /rss/mirror"));
        assertEquals(1, local.calls().get(ADD));
        assertTrue(local.calls().keySet().stream().noneMatch(k -> k.contains("/api/fs/") || k.contains("/api/task/")));
    }

    @Test
    void invalidPagesStayFailedAcrossReloadAndPreviewNeverConsumesRetry() throws Exception {
        scheduledPair();
        series.setLastRssCheckTime(SUNDAY - 1_800_000);
        local.script("GET /rss/main", "<html><channel/></html>", EMPTY, EMPTY);
        local.script("GET /rss/mirror", "<rss><channel>", "<rss><channel><item/></channel></rss>");
        var failure = check(SUNDAY, false);
        assertEquals("FAILED", failure.status());
        for (var source : failure.sources()) {
            assertEquals("PARSE", source.check().error());
            assertEquals(2, source.triggers().size());
            assertEquals(SUNDAY, source.check().pendingSlot());
            assertEquals(SUNDAY - 1_800_000, source.check().lastSuccess());
        }
        var before = series.getRssChecks();
        AniUtil.load();
        series = AniUtil.ANI_LIST.get(0);
        assertEquals(before, series.getRssChecks());
        assertEquals("EMPTY", sources(preview(series, series.getSourceId())).get(0).status());
        assertEquals(before, series.getRssChecks());
        assertEquals("SKIPPED", check(SUNDAY + 59_999, false).status());
        var retry = check(SUNDAY + 60_000, false);
        assertEquals(List.of("EMPTY", "FILTERED"), retry.sources().stream().map(DownloadService.SourceResult::status).toList());
        assertEquals(SUNDAY, series.getLastRssScheduleTriggerTime());
        assertEquals(Map.of("GET /rss/main", 3, "GET /rss/mirror", 2), local.calls());
    }

    @Test
    void backupSuppliesAnotherEpisodeEvenAfterMainAdded() {
        CONFIG.setSkip5(true);
        series.getNotDownload().clear();
        series.getStandbyRssList().get(1).setOffset(1);
        confirmRange(series);
        String main = "3fb6ba0cff9ed82a689347f8d604f6dc63434fb6";
        String alternate = "6f6cf820d1c8ecaa097eea7a0a9858af74b15494";
        local.onAdd = () -> local.torrents = receipt(new Item().setInfoHash(local.timeline.get(local.timeline.size() - 1).body().contains(main) ? main : alternate));
        var result = check(SUNDAY, true);
        assertEquals(3, result.candidates().size());
        assertEquals(2, result.addedCount());
        assertEquals(2, local.calls().get(ADD));
        assertEquals(List.of(1, 2), List.copyOf(ItemsUtil.episodeMarkerNumbers(series)));
        assertFalse(local.calls().containsKey(COPY));
    }

    @Test
    void rejectedAddDoesNotRetryRssOrPostMirror() {
        CONFIG.setSkip5(true);
        series.getNotDownload().clear();
        local.addResponse = "Fails.";
        var result = check(SUNDAY, true);
        assertEquals("SUCCESS", result.status());
        assertEquals(0, result.addedCount());
        assertEquals(1, result.notAddedCount());
        assertEquals("QB_NOT_ADDED", result.deliveryError());
        assertEquals(1, local.calls().get(ADD));
        assertTrue(series.getRssChecks().values().stream().allMatch(s -> s.nextRetryAt() == 0 && s.lastSuccess() == SUNDAY));
        assertEquals("SKIPPED", check(SUNDAY + 60_000, false).status());
        assertTrue(ItemsUtil.episodeMarkerNumbers(series).isEmpty());
    }

    @Test
    void concurrentManualAndTimerShareOneRoundAndOneAdd() throws Exception {
        scheduledPair();
        series.getNotDownload().clear();
        local.onAdd = () -> local.torrents = receipt(new Item().setInfoHash("3fb6ba0cff9ed82a689347f8d604f6dc63434fb6"));
        CountDownLatch fetched = new CountDownLatch(1), release = new CountDownLatch(1);
        var timer = CompletableFuture.supplyAsync(() -> {
            try (var mock = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS)) {
                mock.when(ConfigUtil::getConfigDir).thenReturn(temp.toFile());
                return downloads.downloadAni(new RssSchedule.Request(series, false), () -> {
                    fetched.countDown();
                    try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                    return TorrentUtil.DOWNLOAD.login(true, CONFIG);
                });
            }
        });
        assertTrue(fetched.await(10, TimeUnit.SECONDS));
        var manual = new RssSchedule.Request(series, true);
        release.countDown();
        assertEquals("SKIPPED", downloads.downloadAni(manual, () -> fail("duplicate")).status());
        var round = timer.get(10, TimeUnit.SECONDS);
        assertEquals(2, round.sources().size());
        assertEquals(1, round.addedCount());
        assertEquals(1, local.calls().get("GET /rss/main"));
        assertEquals(1, local.calls().get("GET /rss/mirror"));
        assertEquals(1, local.calls().get(ADD));
    }

    @Test
    void disablingSubscriptionCancelsPendingRetryAndQueuedManual() {
        scheduledPair();
        series.setUrl(local.base + "/rss/bad");
        CONFIG.setStandbyRss(false);
        long now = SUNDAY;
        assertEquals("FAILED", check(now, true).status());
        var queued = new RssSchedule.Request(series, true);
        assertEquals(now, series.getRssChecks().get(series.getSourceId()).pendingSlot());
        new AniController().batchEnable(false, List.of(series.getId()));
        assertEquals(0, series.getRssChecks().get(series.getSourceId()).nextRetryAt());
        assertEquals(0, series.getRssChecks().get(series.getSourceId()).pendingSlot());
        assertEquals("SKIPPED", downloads.downloadAni(queued, () -> fail("disabled")).status());
        assertEquals("SKIPPED", check(now + 60_000, false).status());
        assertEquals(1, local.calls().get("GET /rss/bad"));
        assertFalse(local.calls().containsKey(ADD));
    }

    @Test
    void oldBanBlocksEveryHashForFileEpisodeOne() {
        CONFIG.setSkip5(true);
        assertTrue(TorrentUtil.DOWNLOAD.login(true, CONFIG));
        var result = downloads.downloadAni(new RssSchedule.Request(series, true), () -> true);
        assertEquals(3, result.candidates().size());
        assertEquals(0, result.addedCount());
        assertEquals(Map.of("POST /api/v2/auth/login", 1,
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

        var result = downloads.downloadAni(new RssSchedule.Request(series, true), () -> true);
        assertEquals(3, result.candidates().size());
        assertEquals(1, result.addedCount());
        assertFalse(seenAtAdd.get());
        assertEquals(0, Files.size(marker));
        var task = TorrentUtil.DOWNLOAD.getTorrentsInfos().get(0);
        assertEquals(TorrentsInfo.State.downloading, task.getState());
        assertEquals(0.0, task.getProgress());
        assertEquals(1, series.getCurrentEpisodeNumber());
        assertFalse(Files.exists(Path.of(downloads.getDownloadPath(series))));
        var torrent = new TorrentFile(TorrentUtil.getTorrent(series, first));
        assertEquals(first.getInfoHash(), torrent.getHexHash().toLowerCase());
        assertEquals(Map.of("POST /api/v2/auth/login", 1, INFO, 4, ADD, 1,
                "GET /rss/main", 2, "GET /rss/mirror", 1, "GET /rss/alternate", 1, "GET /main/" + first.getInfoHash() + ".torrent", 1), local.calls());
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
        assertEquals(1, downloads.downloadAni(new RssSchedule.Request(series, true), () -> true).addedCount());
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
        series.setEnable(false);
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
            assertNotEquals("added", draft.getId());
            assertEquals(200, controller.refreshAni(new IdDTO().setId(draft.getId())).getCode());
            assertEquals(200, controller.refreshAll().getCode());
            draft.setRssChecks(Map.of()).setLastRssCheckTime(0L);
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
        var draft = ObjectUtil.clone(series).setId("new-series").setSourceId(null).setFormBatch(null).setOva(null).setScore(null)
                .setTitle("Draft Orbit").setNotDownload(List.of()).setEpisodeBans(List.of(12.5));
        var item = rows(preview(draft, null)).get(0);
        draft.setTorrentBans(List.of(new TorrentBan(item.getInfoHash().toUpperCase(), List.of(item.getTorrent()))));
        assertEquals(2, rows(preview(draft, null)).stream().filter(Item::getTorrentBanned).count());
        assertFalse(Files.readString(temp.resolve(AniUtil.FILE_NAME)).contains("new-series"));
        try (var activity = mockStatic(Activity.class)) {
            assertEquals(200, new AniController().addAni(draft).getCode());
        }
        AniUtil.load();
        var saved = AniUtil.ANI_LIST.stream().filter(a -> draft.getId().equals(a.getId())).findFirst().orElseThrow();
        assertFalse(saved.getOva());
        assertEquals(0.0, draft.getScore());
        assertEquals(0.0, saved.getScore());
        assertNotEquals("new-series", saved.getId());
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
        var plan = ani.rss.service.EpisodePlan.read(late, downloads,
                new ani.rss.service.EpisodePlan.Range(7, 0, java.util.Set.of()), SUNDAY);
        assertEquals(List.of(8d), plan.view().rows().stream().filter(r -> r.status().name().equals("WAIT"))
                .map(ani.rss.service.EpisodePlan.Row::number).toList());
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
    private EpisodePlan.View inspect(EpisodePlan.Range range) throws Exception {
        return downloads.progress(new DownloadService.Operation(series.getId(), "PREVIEW", range, null, null, null));
    }

    private EpisodePlan.View action(EpisodePlan.View view, String action, Double number, Double... history) throws Exception {
        return downloads.progress(new DownloadService.Operation(series.getId(), action, view.range(),
                view.revision(), Set.of(history), number));
    }

    private EpisodePlan.Row episode(EpisodePlan.View view, double number) {
        return view.rows().stream().filter(r -> r.type().equals("TV") && r.number() == number).findFirst().orElseThrow();
    }

    private static String feed(int n, String hash) {
        return "<rss><channel><item><title>Orbit - " + n + "</title><enclosure url=\"magnet:?xt=urn:btih:"
                + hash + "\"/></item></channel></rss>";
    }

    private void stagePair(boolean ban) throws Exception {
        series.setDownloadNew(true).setNotDownload(List.of()).setTotalEpisodeNumber(6)
                .setStandbyRssList(List.of(series.getStandbyRssList().get(0)));
        if (ban) series.setEpisodeBans(List.of(3d));
        action(inspect(new EpisodePlan.Range(1, 4, Set.of())), "CONFIRM", null, 1d, 2d, 4d);
        local.script("GET /rss/main", feed(32, "a".repeat(40)), EMPTY);
        local.script("GET /rss/mirror", feed(3, "b".repeat(40)), EMPTY);
        local.onAdd = () -> {
            String body = local.timeline.get(local.timeline.size() - 1).body();
            String hash = body.contains("a".repeat(40)) ? "a".repeat(40) : "b".repeat(40);
            local.torrents = receipt(new Item().setInfoHash(hash));
        };
    }

    @Test void mainFiveBackupThreeSameRoundNoSix() throws Exception {
        stagePair(false);
        assertEquals(2, check(SUNDAY, true).addedCount());
        assertEquals(List.of(5d, 3d), DownloadJournal.store().submissions(series.getId()).stream()
                .map(StateStore.Submission::logicalEpisode).toList());
        assertEquals("DEFERRED", episode(inspect(null), 6).status().name());
        assertEquals(0, check(SUNDAY + 1, true).addedCount());
        assertEquals(2, local.calls().get(ADD));
        assertFalse(local.calls().containsKey(COPY));
    }

    @Test void manualAndRolledCacheObeyBansAndResumeAfterAllow() throws Exception {
        stagePair(true);
        assertEquals(1, check(SUNDAY, true).addedCount());
        var banned = inspect(null);
        assertEquals("SKIP", episode(banned, 3).status().name());
        assertThrows(IllegalArgumentException.class, () -> action(banned, "DOWNLOAD", 3d));
        update(0, episode(3, Action.ALLOW));
        assertThrows(IllegalArgumentException.class, () -> action(banned, "DOWNLOAD", 3d));
        var allowed = inspect(null);
        assertTrue(episode(allowed, 3).selectable());
        assertEquals(1, check(SUNDAY + 1, true).addedCount());
        assertThrows(IllegalArgumentException.class, () -> action(allowed, "DOWNLOAD", 3d));
        assertEquals(2, local.calls().get(ADD));
        assertEquals(5, inspect(null).high());
    }

    @Test void lateFirstReviewAndHistorySurviveReload() throws Exception {
        series = AniUtil.ANI_LIST.get(2).setEnable(true);
        var range = new EpisodePlan.Range(7, 0, Set.of());
        local.script("GET /rss/late", feed(8, "c".repeat(40)), EMPTY);
        assertEquals(0, check(SUNDAY, true).addedCount());
        var before = inspect(range);
        assertTrue(before.review());
        assertEquals(9, before.high());
        assertEquals("REVIEW", episode(before, 7).status().name());
        assertEquals("DOWNLOAD", episode(before, 8).status().name());
        assertEquals("REVIEW", episode(before, 9).status().name());
        assertFalse(local.calls().containsKey(INFO));
        action(before, "CONFIRM", null, 7d, 9d);
        AniUtil.load();
        series = AniUtil.ANI_LIST.get(2);
        assertEquals(7, inspect(null).range().start());
        assertEquals("HISTORY", episode(inspect(null), 9).status().name());
        assertTrue(new ani.rss.state.CleanupJournal(DownloadJournal.store()).files().isEmpty());
        local.onAdd = () -> local.torrents = receipt(new Item().setInfoHash("c".repeat(40)));
        var ready = inspect(null);
        action(ready, "DOWNLOAD", 8d);
        assertThrows(IllegalArgumentException.class, () -> action(ready, "DOWNLOAD", 8d));
        assertEquals(0, check(SUNDAY + 1, true).addedCount());
        assertEquals(1, local.calls().get(ADD));
        assertFalse(local.calls().containsKey(COPY));
        assertFalse(local.calls().containsKey(QUERY));
    }

    @Test void twoThroughThirteenCannotCompleteOneThroughTwelve() throws Exception {
        series.setTotalEpisodeNumber(12).setNotDownload(List.of());
        var folder = TorrentUtil.getTorrentDir(series).toPath();
        for (int i = 2; i <= 13; i++) Files.createFile(folder.resolve("S02E%02d.episode".formatted(i)));
        var plan = inspect(null);
        assertEquals(12, plan.high());
        assertEquals("WAIT", episode(plan, 1).status().name());
        assertEquals("OUTSIDE", episode(plan, 13).status().name());
        var after = action(plan, "CONFIRM", null, 2d,3d,4d,5d,6d,7d,8d,9d,10d,11d,12d);
        assertFalse(after.ended());
        assertTrue(action(after, "CONFIRM", null, 1d).ended());
        assertTrue(local.calls().isEmpty());
    }

    @Test void finalEpisodeAndTotalCorrectionsNeverTriggerArchive() throws Exception {
        series.setNotDownload(List.of()).setTotalEpisodeNumber(12);
        CONFIG.setAutoDisabled(true);
        var initial = inspect(new EpisodePlan.Range(1, 11, Set.of()));
        assertTrue(initial.review());
        assertEquals("DEFERRED", episode(initial, 12).status().name());
        var eleven = action(initial, "CONFIRM", null, 1d,2d,3d,4d,5d,6d,7d,8d,9d,10d,11d);
        assertFalse(eleven.ended());
        assertFalse(inspect(new EpisodePlan.Range(1, 12, Set.of(12))).ended());
        var released = inspect(new EpisodePlan.Range(1, 12, Set.of()));
        assertEquals("WAIT", episode(released, 12).status().name());
        var full = action(released, "CONFIRM", null, 12d);
        assertTrue(full.stopped());
        assertEquals("SKIPPED", check(SUNDAY, true).status());
        series.setTotalEpisodeNumber(13);
        assertFalse(inspect(null).ended());
        series.setTotalEpisodeNumber(10);
        assertTrue(inspect(null).review());
        series.setTotalEpisodeNumber(0);
        assertFalse(inspect(null).ended());
        assertTrue(local.calls().isEmpty());
    }

    @Test void wholeSkipEndsBySettingsButTorrentSkipDoesNot() throws Exception {
        series.setTotalEpisodeNumber(1);
        CONFIG.setAutoDisabled(true).setSkip5(true);
        confirmRange(series);
        assertEquals(1, inspect(null).excluded());
        assertTrue(inspect(null).stopped());
        update(0, episode(1, Action.ALLOW));
        assertFalse(inspect(null).ended());
        var rows = rows(preview(series, null));
        update(1, torrent(rows.get(0), Action.BAN), torrent(rows.get(2), Action.BAN));
        check(SUNDAY, true);
        assertEquals("SKIP", episode(inspect(null), 1).status().name());
        assertFalse(inspect(null).ended());
        series.setEnable(false);
        update(2, torrent(rows.get(2), Action.ALLOW));
        var paused = inspect(null);
        assertTrue(paused.paused());
        assertThrows(IllegalArgumentException.class, () -> action(paused, "DOWNLOAD", 1d));
        assertFalse(local.calls().containsKey(ADD));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"BOTH","RENAME","EPISODE"})
    void scopeAndSpecialsRemainIndependent(String scope) throws Exception {
        series.setOffsetScope(scope).setExclude(List.of()).setNotDownload(List.of()).setTracking(null);
        String extra = "<item><title>Orbit - 28 SP</title><enclosure url=\"magnet:?xt=urn:btih:" + "a".repeat(40)
                + "\"/></item><item><title>Orbit OVA 12</title><enclosure url=\"magnet:?xt=urn:btih:" + "b".repeat(40)
                + "\"/></item><item><title>Orbit 01-12 合集</title><enclosure url=\"magnet:?xt=urn:btih:" + "c".repeat(40)
                + "\"/></item>";
        String xml = Files.readString(FIXTURES.resolve("main.xml")).replace(ORIGIN, local.base);
        local.script("GET /rss/main", xml.replace("</channel>", extra + "</channel>"));
        var result = check(SUNDAY, true);
        assertEquals(0, result.addedCount());
        var one = result.candidates().stream().filter(i -> i.getMaster() && i.getEpisodeType() == null
                && i.getLogicalEpisode() == 1).findFirst().orElseThrow();
        assertEquals(scope.equals("EPISODE") ? 28d : 1d, one.getEpisode());
        assertEquals(scope.equals("RENAME") ? 28d : 1d, one.getMarkerEpisode());
        var plan = inspect(null);
        assertEquals(1, plan.high());
        assertEquals(1, plan.rows().stream().filter(r -> r.type().equals("TV") && r.number() == 1).count());
        assertEquals("DEFERRED", episode(plan, 12).status().name());
        assertNotNull(episode(plan, 12.5));
        for (String kind : List.of("SP","OVA","PACK"))
            assertTrue(plan.rows().stream().anyMatch(r -> kind.equals(r.type())), kind);
        assertFalse(local.calls().containsKey(ADD));
    }

    @Test void rejectedDownloadOverridesMarkerButDelayedAndIsolatedReleasesWait() throws Exception {
        series.setNotDownload(List.of()).setTotalEpisodeNumber(0).setStandbyRssList(List.of());
        confirmRange(series);
        local.addResponse = "Fails.";
        local.script("GET /rss/main", feed(28,"c".repeat(40)), feed(999,"d".repeat(40)),
                feed(29,"e".repeat(40)).replace("Orbit -", "Orbit 先行 -"));
        assertEquals(1, check(SUNDAY, true).notAddedCount());
        Files.createFile(TorrentUtil.getTorrentDir(series).toPath().resolve("S02E01.episode"));
        local.addResponse = "Ok.";
        local.onAdd = () -> local.torrents = receipt(new Item().setInfoHash("c".repeat(40)));
        assertEquals(1, check(SUNDAY + 1, true).addedCount());
        check(SUNDAY + 2, true);
        assertEquals(1, inspect(null).high());
        assertEquals("DEFERRED", episode(inspect(null), 2).status().name());
        assertEquals(2, local.calls().get(ADD));
    }

    @Test void sixGapsRequireExactPreviewAndTwoAdmissionsAtMost() throws Exception {
        series.setNotDownload(List.of()).setStandbyRssList(List.of()).setTotalEpisodeNumber(7);
        confirmRange(series);
        StringBuilder xml = new StringBuilder("<rss><channel>");
        for (int n = 1; n <= 6; n++) {
            xml.append(feed(27 + n, Integer.toString(n).repeat(40))
                    .replace("<rss><channel>", "").replace("</channel></rss>", ""));
        }
        local.script("GET /rss/main", xml.append("</channel></rss>").toString(), EMPTY);
        assertEquals(0, check(SUNDAY, true).addedCount());
        var large = inspect(null);
        assertTrue(large.review());
        assertThrows(IllegalArgumentException.class, () -> action(large, "RUN", null));
        assertFalse(local.calls().containsKey(INFO));
        var approved = action(large, "CONFIRM", null);
        assertFalse(approved.review());
        local.onAdd = () -> local.torrents = receipt(new Item().setInfoHash(
                (local.calls().get(ADD) == 1 ? "6" : "1").repeat(40)));
        assertEquals(2, check(SUNDAY + 1, true).addedCount());
        assertEquals(2, local.calls().get(ADD));
        assertEquals("DEFERRED", episode(inspect(null), 7).status().name());
    }

    @Test void progressUsesLastQbSnapshotWithoutLoginAndHidesCachedLinks() throws Exception {
        CONFIG.setSkip5(true);
        series.setNotDownload(List.of()).setTracking(null);
        check(SUNDAY, true);
        assertTrue(TorrentUtil.DOWNLOAD.login(true, CONFIG));
        local.torrents = receipt(new Item().setInfoHash("3fb6ba0cff9ed82a689347f8d604f6dc63434fb6"));
        TorrentUtil.getTorrentsInfos();
        var before = local.calls();
        var row = episode(inspect(null), 1);
        assertEquals(EpisodePlan.Status.ACTIVE, row.status());
        assertFalse(row.selectable());
        var controller = new AniController();
        ReflectionTestUtils.setField(controller, "downloadService", downloads);
        var list = controller.listAni().getData();
        assertTrue(list.stream().allMatch(a -> a.has("progressSummary") && !a.has("tracking")));
        assertEquals(before, local.calls());
    }

    @Test void feedAndManualGapShareAdmissionLock() throws Exception {
        stagePair(true);
        assertEquals(1, check(SUNDAY, true).addedCount());
        update(0, episode(3, Action.ALLOW));
        var preview = inspect(null);
        var reached = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var timer = CompletableFuture.supplyAsync(() -> {
            try (var config = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS)) {
                config.when(ConfigUtil::getConfigDir).thenReturn(temp.toFile());
                return downloads.downloadAni(new RssSchedule.Request(series, true), () -> {
                    reached.countDown();
                    try { assertTrue(resume.await(10, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                    return true;
                });
            }
        });
        assertTrue(reached.await(10, TimeUnit.SECONDS));
        resume.countDown();
        assertThrows(IllegalArgumentException.class, () -> action(preview, "DOWNLOAD", 3d));
        assertEquals(1, timer.get(10, TimeUnit.SECONDS).addedCount());
        assertEquals(2, local.calls().get(ADD));
        assertEquals(1, DownloadJournal.store().submissions(series.getId()).stream()
                .filter(d -> d.logicalEpisode() == 3).count());
    }

    @Test void cachedFeedCannotOverrideFiltersOrScopeChange() throws Exception {
        stagePair(true);
        check(SUNDAY, true);
        update(0, episode(3, Action.ALLOW));
        var old = inspect(null);
        assertTrue(episode(old, 3).selectable());
        CONFIG.setStandbyRss(false);
        assertFalse(episode(inspect(null), 3).selectable());
        CONFIG.setStandbyRss(true);
        series.setExclude(List.of("Orbit"));
        assertThrows(IllegalArgumentException.class, () -> action(old, "DOWNLOAD", 3d));
        assertEquals(0, check(SUNDAY + 1, true).addedCount());
        series.setOffsetScope("EPISODE");
        assertTrue(inspect(null).review());
        assertEquals(1, local.calls().get(ADD));
    }

    @Test void newSubscriptionWithKnownTotalCanStartOnEpisodeOne() throws Exception {
        CONFIG.setSkip5(true);
        series.setNotDownload(List.of()).setTracking(new ani.rss.entity.EpisodeTracking()
                .setFirstFeed(true).setSeason(2)).setTotalEpisodeNumber(12);
        local.onAdd = () -> local.torrents = receipt(new Item().setInfoHash("3fb6ba0cff9ed82a689347f8d604f6dc63434fb6"));
        assertEquals(1, check(SUNDAY, true).addedCount());
        assertEquals(1, inspect(null).high());
        assertFalse(inspect(null).review());
        assertEquals(EpisodePlan.Status.DEFERRED, episode(inspect(null), 12).status());
    }
}
