package ani.rss.baseline;

import ani.rss.commons.CacheUtils;
import ani.rss.auth.fun.Playback;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import ani.rss.config.CronConfig;
import ani.rss.config.RecoveryMode;
import ani.rss.controller.*;
import ani.rss.download.qBittorrent;
import ani.rss.entity.*;
import ani.rss.service.AniService;
import ani.rss.service.DownloadService;
import ani.rss.state.LocalFiles;
import ani.rss.task.BgmTask;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.other.*;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.extra.spring.SpringUtil;
import cn.hutool.http.HttpRequest;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static ani.rss.commons.GsonStatic.GSON;
import static ani.rss.util.other.ConfigUtil.CONFIG;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Isolated
class BackendScopeTests {
    private final Config original = BeanUtil.copyProperties(CONFIG, Config.class);
    private final List<Ani> previous = List.copyOf(AniUtil.ANI_LIST);
    private LocalServices local;
    @TempDir Path root;

    @BeforeEach void setup() throws Exception {
        local = new LocalServices();
        BeanUtil.copyProperties(ConfigUtil.defaults(), CONFIG);
        AniUtil.ANI_LIST.clear();
    }

    @AfterEach void restore() {
        local.close();
        CacheUtils.remove("bgm.subject.90901");
        CacheUtils.remove("bgm.subject.90902");
        BeanUtil.copyProperties(original, CONFIG);
        AniUtil.ANI_LIST.clear();
        AniUtil.ANI_LIST.addAll(previous);
    }

    @Test void listPreferencesDoNotReturnConnectionOrLoginSettings() {
        CONFIG.setApiKey("sample").setProxyPassword("sample").setDownloadToolPassword("sample");
        var preferences = new ConfigController(null).config(true).getData();
        assertEquals(CONFIG.getShowPlaylist(), preferences.getShowPlaylist());
        assertNull(preferences.getLogin());
        assertNull(preferences.getUploadSettings());
        assertNull(preferences.getMessageSettings());
        assertFalse(GSON.toJson(preferences).contains("sample"));
    }

    @Test void videoRangesAreInclusiveAndBounded() throws Exception {
        Path video = Files.writeString(root.resolve("test.mp4"), "0123456789");
        checkRange(video, null, 200, null, "0123456789");
        checkRange(video, "bytes=0-0", 206, "bytes 0-0/10", "0");
        checkRange(video, "bytes=3-6", 206, "bytes 3-6/10", "3456");
        checkRange(video, "bytes=7-", 206, "bytes 7-9/10", "789");
        checkRange(video, "bytes=-2", 206, "bytes 8-9/10", "89");
        checkRange(video, "bytes=9-999", 206, "bytes 9-9/10", "9");
        checkRange(video, "bytes=10-", 416, "bytes */10", "");
        checkRange(video, "bytes=3-1", 416, "bytes */10", "");
        checkRange(video, "bytes=bad", 416, "bytes */10", "");
        checkRange(video, "bytes=0-0,4-6", 200, null, "0123456789");
    }

    private void checkRange(Path video, String range, int status, String contentRange, String body) throws Exception {
        var request = new MockHttpServletRequest();
        if (range != null) request.addHeader("Range", range);
        var response = new MockHttpServletResponse();
        Global.REQUEST.set(request);
        Global.RESPONSE.set(response);
        try {
            new FileController().file(cn.hutool.core.codec.Base64.encode(video.toString()));
            assertEquals(status, response.getStatus(), range);
            assertEquals(contentRange, response.getHeader("Content-Range"), range);
            assertEquals(body.length(), response.getContentLengthLong(), range);
            assertEquals(body, response.getContentAsString(), range);
        } finally {
            Global.REQUEST.remove();
            Global.RESPONSE.remove();
        }
    }

    @Test void nativePlaybackGrantIsLimitedToTheAuthenticatedList() {
        CONFIG.setVerifyLoginIp(false);
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        var item = new PlayItem().setFilename("video").setSubtitles(List.of(new PlayItem.Subtitles().setUrl("subtitle")));
        Playback.allow(request, response, List.of(item));
        assertEquals(0, response.getCookies().length);
        request.addHeader("Authorization", AuthUtil.getAuth(AuthUtil.getLogin()));
        Playback.allow(request, response, List.of(item));
        var cookie = response.getCookies()[0];
        assertTrue(cookie.isHttpOnly());
        assertEquals("/api/file", cookie.getPath());
        assertEquals("Strict", cookie.getAttribute("SameSite"));
        request.setCookies(cookie);
        request.setParameter("filename", "video");
        var check = new Playback();
        request.addHeader("Sec-Fetch-Site", "cross-site");
        assertFalse(check.apply(request));
        request.removeHeader("Sec-Fetch-Site");
        request.addHeader("Sec-Fetch-Site", "same-origin");
        assertTrue(check.apply(request));
        request.setParameter("filename", "subtitle");
        assertTrue(check.apply(request));
        request.setParameter("filename", "other");
        assertFalse(check.apply(request));
        request.setParameter("filename", "video", "other");
        assertFalse(check.apply(request));
        request.setParameter("filename", "video");
        var logout = new MockHttpServletResponse();
        Playback.clear(request, logout);
        assertEquals(0, logout.getCookies()[0].getMaxAge());
        CONFIG.getLogin().setPassword("changed");
        assertFalse(check.apply(request));
    }

    @Test void oneScheduledRoundUsesOnlyPublicSubjectsAndQbTrackers() throws Exception {
        var mode = RecoveryMode.current();
        String old = """
                {"downloadToolType":"qBittorrent","downloadToolHost":"%s","downloadToolUsername":"test",
                 "downloadToolPassword":"test","autoTrackersUpdate":true,"trackersUpdateUrls":"%s/trackers",
                 "autoUpdate":true,"customGithub":true,"customGithubUrl":"%s/update","bgmTokenType":"AUTO",
                 "bgmToken":"old","bgmRefreshToken":"old","updateTotalEpisodeNumber":true,
                 "forceUpdateTotalEpisodeNumber":true,"notificationConfigList":[
                   {"notificationType":"WEB_HOOK","enable":true,"webHookUrl":"%s/old"}]}
                """.formatted(local.base, local.base, local.base, local.base);
        Files.writeString(root.resolve("config.v2.json"), old);
        Files.writeString(root.resolve("ani.v2.json"), "[]");
        new LocalFiles(root).startup();
        var loaded = ani.rss.state.Settings.load(root, new HashSet<>());
        BeanUtil.copyProperties(loaded.config(), CONFIG);
        assertTrue(CONFIG.getMessageSettings().isEmpty());
        var locked = AniUtil.createAni().setSeason(1).setUrl(local.base + "/feed").setTitle("Orbit")
                .setBgmUrl("https://bgm.tv/subject/90901").setScore(6.1)
                .setTotalEpisodeNumber(12).setTotalEpisodeNumberLocked(true);
        var failed = AniUtil.createAni().setSeason(1).setUrl(local.base + "/other").setTitle("Other")
                .setBgmUrl("https://bgm.tv/subject/90902").setScore(7.3).setTotalEpisodeNumber(15);
        AniUtil.ANI_LIST.addAll(List.of(locked, failed));
        local.script("GET /v0/subjects/90901", """
                {"id":90901,"name":"Orbit","rating":{"score":8.4},"eps":24}
                """);
        local.script("GET /v0/subjects/90902", "HTTP 403");
        local.script("GET /trackers", "udp://tracker.invalid:80\nudp://tracker.invalid:80\ninvalid");
        local.script("GET /api/v2/app/preferences", "{}");
        local.script("POST /api/v2/app/setPreferences", "Ok.");
        var qb = new qBittorrent(new DownloadService());
        try (var config = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS);
             var spring = mockStatic(SpringUtil.class);
             var http = mockStatic(HttpReq.class, CALLS_REAL_METHODS)) {
            config.when(ConfigUtil::getConfigDir).thenReturn(root.toFile());
            spring.when(() -> SpringUtil.getBean(qBittorrent.class)).thenReturn(qb);
            for (String id : List.of("90901", "90902")) {
                String path = "/v0/subjects/" + id;
                http.when(() -> HttpReq.get("https://api.bgm.tv" + path))
                        .thenAnswer(call -> HttpRequest.get(local.base + path));
            }
            ReflectionTestUtils.invokeMethod(RecoveryMode.class, "setCurrent", RecoveryMode.NORMAL);
            CronConfig cron = new CronConfig();
            Set<String> scheduled = new HashSet<>();
            for (var method : CronConfig.class.getDeclaredMethods()) {
                if (method.isAnnotationPresent(Scheduled.class)) {
                    scheduled.add(method.getName());
                    method.invoke(cron);
                }
            }
            assertEquals(Set.of("scheduledBackup", "autoTrackersUpdate"), scheduled);
            var task = new BgmTask();
            ReflectionTestUtils.setField(task, "aniService", new AniService());
            ReflectionTestUtils.invokeMethod(task, "refresh", new AtomicBoolean(true));
            assertEquals(8.4, locked.getScore());
            assertEquals(12, locked.getTotalEpisodeNumber());
            assertEquals(7.3, failed.getScore());
            assertEquals(15, failed.getTotalEpisodeNumber());
            assertEquals(8.4, BgmUtil.score(BgmUtil.getBgmInfo("90901", true)));
            assertTrue(new AboutController().about().getData().version().matches("v1[.][0-9]+"));
            assertEquals(Set.of("version"), GSON.toJsonTree(new AboutController().about().getData()).getAsJsonObject().keySet());
            assertEquals(Map.of("GET /trackers", 1, "POST /api/v2/app/version", 1, "POST /api/v2/auth/login", 1,
                    "GET /api/v2/app/preferences", 1, "POST /api/v2/app/setPreferences", 1,
                    "GET /v0/subjects/90901", 1, "GET /v0/subjects/90902", 1), local.calls());
        } finally {
            ReflectionTestUtils.invokeMethod(RecoveryMode.class, "setCurrent", mode);
        }
    }

    @Test void publicEpisodesUseFilteredTotalAndPaginateTitles() {
        String first = "{\"total\":201,\"data\":[" + "{\"type\":0},".repeat(199) + "{\"type\":0}]}";
        String last = "{\"total\":201,\"data\":[{\"type\":0,\"ep\":201}]}";
        local.script("GET /v0/episodes", last, first, last, first, "HTTP 503");
        try (var http = mockStatic(HttpReq.class, CALLS_REAL_METHODS)) {
            http.when(() -> HttpReq.get("https://api.bgm.tv/v0/episodes"))
                    .thenAnswer(call -> HttpRequest.get(local.base + "/v0/episodes"));
            assertEquals(201, BgmUtil.getEps(new BgmInfo().setId("90903").setEps(200)));
            var episodes = BgmUtil.getEpisodes("90903", 0);
            assertEquals(201, episodes.size());
            assertEquals(201, episodes.get(200).get("ep").getAsInt());
            assertThrows(RuntimeException.class, () -> BgmUtil.getEpisodes("90903", 0));
            assertEquals(Map.of("GET /v0/episodes", 5), local.calls());
            assertTrue(local.timeline.get(0).query().contains("limit=1"));
            assertTrue(local.timeline.get(1).query().contains("limit=200"));
            assertTrue(local.timeline.get(2).query().contains("offset=200"));
        }
    }

    @Test void zeroAndMissingValuesCannotEraseKnownMetadata() {
        var ani = AniUtil.createAni().setTotalEpisodeNumber(12);
        for (Integer eps : Arrays.asList(0, null)) {
            BgmInfo info = new BgmInfo().setEps(eps).setRating(new BgmInfo.Rating().setScore(0.0));
            assertNull(BgmUtil.score(info));
            assertFalse(new AniService().updateTotalEpisodeNumber(ani, info, true));
            assertEquals(12, ani.getTotalEpisodeNumber());
        }
        assertTrue(new AniService().updateTotalEpisodeNumber(ani, new BgmInfo().setEps(13), true));
        assertEquals(13, ani.getTotalEpisodeNumber());
    }

    @Test void mikanUsesExactBangumiLinksWithoutFetchingIndividualRatings() {
        var ani = AniUtil.createAni().setType("mikan").setUrl(local.base + "/RSS/Bangumi?bangumiId=101")
                .setBgmUrl("https://bgm.tv/subject/90901").setScore(7.8);
        AniUtil.ANI_LIST.add(ani);
        var linked = new MikanInfo().setBangumiId("101");
        var sameNumber = new MikanInfo().setBangumiId("90901");
        var direct = new MikanInfo().setBgmUrl("https://bangumi.tv/subject/90901");
        var result = new Mikan().setItems(List.of(new Mikan.Item()
                .setItems(new ArrayList<>(List.of(sameNumber, direct, linked)))));
        MikanUtil.applyScores(result, AniUtil.ANI_LIST);
        assertEquals(7.8, linked.getScore());
        assertEquals(7.8, direct.getScore());
        assertNull(sameNumber.getScore());
        AniUtil.ANI_LIST.add(AniUtil.createAni().setType("mikan").setUrl(ani.getUrl())
                .setBgmUrl("https://bgm.tv/subject/90902").setScore(6.2));
        MikanUtil.applyScores(result, AniUtil.ANI_LIST);
        assertNull(linked.getScore());
        assertTrue(local.calls().isEmpty());
    }

    @Test void serverChanTestUsesLocalSampleAndOnlyContactsSelectedService() {
        var channel = NotificationConfig.createNotificationConfig()
                .setServerChanType(ani.rss.enums.ServerChanTypeEnum.SERVER_CHAN_3)
                .setServerChan3ApiUrl(local.base + "/send/sample.send");
        var body = GSON.toJsonTree(channel).getAsJsonObject();
        body.addProperty("notificationType", "SERVER_CHAN");
        try (var spring = mockStatic(SpringUtil.class)) {
            spring.when(() -> SpringUtil.getBean(DownloadService.class)).thenReturn(new DownloadService());
            assertEquals(200, new NotificationController().testNotification(body).getCode());
        }
        assertEquals(Map.of(LocalServices.PUSH, 1), local.calls());
        assertTrue(local.timeline.get(0).body().contains("ani-rss 测试"));
    }

    @Test void oldConnectionTestsNeverSendRequests() {
        for (String type : List.of("Aria2", "Transmission", "OpenList", "unknown")) {
            CONFIG.setDownloadToolType(type).setDownloadToolHost(local.base);
            assertNotEquals(200, new ConfigController(new CronConfig()).downloadLoginTest(CONFIG).getCode());
            assertThrows(IllegalArgumentException.class, () -> new CronConfig().updateTrackers(CONFIG));
        }
        for (String type : List.of("MAIL", "TELEGRAM", "SYSTEM", "SHELL", "EMBY_REFRESH", "WEB_HOOK", "FILE_MOVE")) {
            var body = new JsonObject();
            body.addProperty("notificationType", type);
            assertNotEquals(200, new NotificationController().testNotification(body).getCode());
        }
        assertTrue(local.calls().isEmpty());
    }

    @Test void tmdbLookupStillUsesConfiguredApiAndMapsSeriesId() {
        CONFIG.setTmdbApi(local.base).setTmdbApiKey("fixture").setTmdbAnime(false).setTmdbRomaji(false);
        String detail = """
                {"id":123,"name":"Orbit","original_name":"Orbit","first_air_date":"2022-01-01",
                 "genre_ids":[16],"genres":[{"id":16,"name":"Animation"}],"seasons":[]}
                """;
        String result = "{\"page\":1,\"total_results\":1,\"results\":[" + detail + "]}";
        local.script("GET /3/search/tv", result, result, result);
        local.script("GET /3/tv/123", detail, detail);
        var series = AniUtil.createAni().setTitle("Orbit").setSeason(1);
        var response = new ThemoviedbController().getThemoviedbName(series);
        assertEquals(200, response.getCode(), local.calls().toString());
        assertEquals("123", response.getData().getTmdb().getId());
        assertTrue(local.calls().containsKey("GET /3/search/tv"));
    }

    @Test void playSubtitleCoverAndTmdbNamingRemainAvailable() throws Exception {
        try (var file = new RandomAccessFile(root.resolve("Orbit S02E03.mkv").toFile(), "rw")) {
            file.setLength(21 * 1024 * 1024);
        }
        Files.writeString(root.resolve("Orbit S02E03.zh.srt"), "fixture");
        var item = new PlayController().getPlayItem(root.toFile()).get(0);
        assertEquals(3.0, item.getEpisode());
        assertEquals("srt", item.getSubtitles().get(0).getType());
        CONFIG.setTmdbId(true);
        assertEquals("Orbit [tmdbid=123]", TmdbUtils.getFinalName("Orbit",
                new wushuo.tmdb.api.entity.Tmdb().setId("123")));
        local.script("GET /cover.png", "COVER_PNG", "HTTP 503");
        try (var config = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS)) {
            config.when(ConfigUtil::getConfigDir).thenReturn(root.toFile());
            String cover = AniUtil.saveJpg(local.base + "/cover.png");
            assertEquals(cover, AniUtil.saveJpg(local.base + "/cover.png", true));
            assertNotEquals("cover.png", cover);
            assertArrayEquals(Files.readAllBytes(Path.of("src/main/resources/image/cover.png")),
                    Files.readAllBytes(root.resolve("files").resolve(cover)));
        }
    }
}
