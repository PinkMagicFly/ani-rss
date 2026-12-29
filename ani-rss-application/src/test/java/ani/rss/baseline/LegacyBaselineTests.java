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

    @Test
    void previewOnlyReadsMainEvenWithTwoWorkingStandbys() {
        AniController controller = new AniController();
        ReflectionTestUtils.setField(controller, "downloadService", downloads);
        var data = controller.previewAni(series).getData();
        var items = ((List<?>) data.get("items")).stream().map(Item.class::cast).toList();
        assertEquals(List.of(1.0, 12.5), items.stream().map(Item::getEpisode).toList());
        assertTrue(items.stream().allMatch(Item::getMaster));
        assertEquals(Map.of("GET /rss/main", 1), local.calls());

        var mirror = ItemsUtil.getStandbyItems(series, series.getStandbyRssList().get(0)).get(0);
        var other = ItemsUtil.getStandbyItems(series, series.getStandbyRssList().get(1)).get(0);
        assertEquals(items.get(0).getInfoHash(), mirror.getInfoHash());
        assertNotEquals(items.get(0).getInfoHash(), other.getInfoHash());
        assertEquals(Map.of("GET /rss/main", 1, "GET /rss/mirror", 1, "GET /rss/alternate", 1), local.calls());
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
    void markerAlreadyExistsAtAddAndCountsWhileQbIsStillDownloading() throws IOException {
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
        assertTrue(seenAtAdd.get());
        assertEquals(0, Files.size(marker));
        var task = TorrentUtil.DOWNLOAD.getTorrentsInfos().get(0);
        assertEquals(TorrentsInfo.State.downloading, task.getState());
        assertEquals(0.0, task.getProgress());
        assertEquals(1, series.getCurrentEpisodeNumber());
        assertFalse(Files.exists(Path.of(downloads.getDownloadPath(series))));
        var torrent = new TorrentFile(TorrentUtil.getTorrent(series, first));
        assertEquals(first.getInfoHash(), torrent.getHexHash().toLowerCase());
        assertEquals(Map.of("POST /api/v2/auth/login", 1, INFO, 4, ADD, 1,
                "GET /rss/main", 2, "GET /main/" + first.getInfoHash() + ".torrent", 1), local.calls());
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
