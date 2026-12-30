package ani.rss.baseline;

import ani.rss.commons.CacheUtils;
import ani.rss.controller.AniController;
import ani.rss.controller.ThemoviedbController;
import ani.rss.dto.RssToAniDTO;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.web.Result;
import ani.rss.service.DownloadService;
import ani.rss.state.LocalFiles;
import ani.rss.state.Settings;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.other.*;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.extra.spring.SpringUtil;
import cn.hutool.http.HttpRequest;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static ani.rss.util.other.ConfigUtil.CONFIG;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Isolated
class MetadataTests {
    private static final String BGM = "GET /v0/subjects/99111";
    private static final String TV = "GET /3/tv/411";
    private static final String LINK = "https://www.themoviedb.org/tv/411-orbit?language=zh-CN";
    private static final String SERIES = """
            {"id":411,"name":"星轨","original_name":"Orbit","first_air_date":"2022-03-04",
             "poster_path":"/orbit.jpg","number_of_episodes":94,"seasons":[
              {"season_number":2,"episode_count":12,"air_date":"2025-01-04","poster_path":"/second.jpg"}]}
            """;
    @TempDir Path root;
    private final Config original = BeanUtil.copyProperties(CONFIG, Config.class);
    private LocalServices local;
    private MockedStatic<HttpReq> http;
    private MockedStatic<ConfigUtil> config;
    private MockedStatic<SpringUtil> spring;
    private RssToAniDTO dto;

    @BeforeEach void setup() throws Exception {
        local = new LocalServices();
        BeanUtil.copyProperties(ConfigUtil.defaults(), CONFIG);
        CONFIG.setTmdbApi(local.base).setTmdbApiKey("sample").setTmdb(true);
        config = mockStatic(ConfigUtil.class, CALLS_REAL_METHODS);
        config.when(ConfigUtil::getConfigDir).thenReturn(root.toFile());
        spring = mockStatic(SpringUtil.class);
        spring.when(() -> SpringUtil.getBean(DownloadService.class)).thenReturn(new DownloadService());
        http = mockStatic(HttpReq.class, CALLS_REAL_METHODS);
        http.when(() -> HttpReq.get("https://api.bgm.tv/v0/subjects/99111"))
                .thenAnswer(call -> HttpRequest.get(local.base + "/v0/subjects/99111"));
        http.when(() -> HttpReq.get("https://api.bgm.tv/v0/episodes"))
                .thenAnswer(call -> HttpRequest.get(local.base + "/v0/episodes"));
        for (String image : List.of("orbit.jpg", "second.jpg")) {
            http.when(() -> HttpReq.get("https://image.tmdb.org/t/p/w342/" + image))
                    .thenAnswer(call -> HttpRequest.get(local.base + "/" + image));
            local.script("GET /" + image, "COVER_PNG");
        }
        dto = new RssToAniDTO().setType("other").setUrl("https://fixture.invalid/feed")
                .setBgmUrl("https://bangumi.tv/subject/99111/?from=sample").setTmdbUrl(LINK);
    }

    @AfterEach void restore() {
        http.close();
        spring.close();
        config.close();
        local.close();
        CacheUtils.remove("bgm.subject.99111");
        BeanUtil.copyProperties(original, CONFIG);
    }

    private Result<Ani> draft() {
        return new AniController().rssToAni(dto);
    }

    private Ani success() {
        Result<Ani> result = draft();
        assertEquals(200, result.getCode(), result.getMessage());
        return result.getData();
    }

    private String subject() {
        return """
                {"id":99111,"name":"Orbit","name_cn":"环轨","date":"2025-04-05","platform":"TV",
                 "images":{"common":"%s/bgm.png"},"rating":{"score":8.6,"total":30}}
                """.formatted(local.base);
    }

    @Test void completeBangumiSkipsAllTmdbCallsEvenWithLegacyPreferenceAndLink() throws Exception {
        local.script(BGM, subject());
        local.script("GET /bgm.png", "COVER_PNG");
        Ani a = success();
        assertEquals("环轨", a.getTitle());
        assertEquals("Orbit", a.getJpTitle());
        assertEquals("411", a.getTmdb().getId());
        assertEquals("https://www.themoviedb.org/tv/411", a.getTmdbUrl());
        assertEquals("https://bgm.tv/subject/99111", a.getBgmUrl());
        assertNotEquals("cover.png", a.getCover());
        assertTrue(Files.size(root.resolve("files").resolve(a.getCover())) > 0);
        assertEquals(a.getCover(), success().getCover());
        assertEquals(Map.of(BGM, 1, "GET /bgm.png", 1), local.calls());
        var files = new LocalFiles(root);
        files.startup();
        var batch = Settings.load(root, new HashSet<>());
        files.saveSubscriptions(batch.config().getBatchId(), List.of(a));
        files.startup();
        var saved = Settings.load(root, new HashSet<>()).subscriptions().get(0);
        assertEquals(a.getBgmUrl(), saved.getBgmUrl());
        assertEquals(a.getTmdbUrl(), saved.getTmdbUrl());
        assertEquals(a.getCover(), saved.getCover());
        assertEquals(a.getTitle(), saved.getTitle());
        assertEquals(Map.of(BGM, 1, "GET /bgm.png", 1), local.calls());
    }

    @ParameterizedTest @ValueSource(strings={"HTTP 503", "<html>CDN error</html>", ""})
    void coverFailureUsesOnlyMissingImageAndKeepsBangumiFields(String reply) {
        local.script(BGM, subject().replace("\"platform\"", "\"eps\":13,\"platform\""));
        local.script("GET /v0/episodes", "{\"total\":13}");
        local.script("GET /bgm.png", reply);
        local.script(TV, SERIES);
        Ani a = success();
        assertEquals("环轨", a.getTitle());
        assertEquals("星轨", a.getThemoviedbName());
        assertEquals(13, a.getTotalEpisodeNumber());
        assertEquals(8.6, a.getScore());
        assertEquals("2025-04-05", cn.hutool.core.date.DateUtil.formatDate(a.getReleaseDate()));
        assertTrue(a.getImage().endsWith("/orbit.jpg"));
        assertNotEquals("cover.png", a.getCover());
        assertEquals(List.of(BGM, "GET /v0/episodes", "GET /bgm.png", TV, "GET /orbit.jpg"),
                local.timeline.stream().map(LocalServices.Call::route).toList());
    }

    @Test void missingNameDoesNotDownloadSecondCover() {
        local.script(BGM, "{\"id\":99111,\"images\":{\"large\":\"" + local.base + "/bgm.png\"}}");
        local.script("GET /bgm.png", "COVER_PNG");
        local.script(TV, SERIES);
        Ani a = success();
        assertEquals("星轨", a.getTitle());
        assertEquals(local.base + "/bgm.png", a.getImage());
        assertEquals(Map.of(BGM,1,"GET /bgm.png",1,TV,1), local.calls());
    }

    @ParameterizedTest @ValueSource(strings={"HTTP 403", "METADATA_TIMEOUT", "{\"id\":77,\"name\":\"Wrong\"}"})
    void unavailableOrMismatchedSubjectUsesExplicitSeason(String response) {
        local.script(BGM, response);
        local.script(TV, SERIES);
        dto.setTmdbUrl("https://themoviedb.org/tv/411-orbit/season/2?language=zh-CN");
        var result = draft();
        assertEquals(200, result.getCode(), result.getMessage());
        assertTrue(result.getMessage().contains("Bangumi"));
        Ani a = result.getData();
        assertEquals("星轨", a.getTitle());
        assertEquals(2, a.getSeason());
        assertEquals(12, a.getTotalEpisodeNumber());
        assertEquals("2025-01-04", cn.hutool.core.date.DateUtil.formatDate(a.getReleaseDate()));
        assertTrue(a.getImage().endsWith("/second.jpg"));
        assertEquals(Map.of(BGM,1,TV,1,"GET /second.jpg",1), local.calls());
    }

    @Test void directMovieKeepsManualTitleAndOnlyUsesTheMovieEndpoint() {
        dto.setBgmUrl("").setTitle("  手填  ").setTmdbUrl("https://tmdb.org/movie/411-name");
        local.script("GET /3/movie/411", "{\"id\":411,\"title\":\"Orbit\",\"release_date\":\"2023-01-10\"}");
        Ani a = success();
        assertTrue(a.getOva());
        assertFalse(a.getProcrastinating());
        assertEquals("手填", a.getTitle());
        assertTrue(a.getDownloadPath().contains("手填"));
        assertEquals("Orbit", a.getThemoviedbName());
        assertEquals("手填", RenameUtil.getJpTitle(a));
        assertEquals(Map.of("GET /3/movie/411",1), local.calls());
    }

    @Test void onlyTmdbNeverUsesWholeSeriesCountOrSearchOnRefresh() {
        dto.setBgmUrl("");
        local.script(TV, SERIES, SERIES);
        Ani a = success();
        assertEquals(0, a.getTotalEpisodeNumber());
        a.getTmdb().setTmdbGroupId("group");
        assertEquals(200, new ThemoviedbController().getThemoviedbName(a).getCode());
        assertEquals("group", a.getTmdb().getTmdbGroupId());
        assertEquals(Map.of(TV,2,"GET /orbit.jpg",1), local.calls());
    }

    @Test void ambiguousSearchCannotAssignAnotherSeries() {
        dto.setTmdbUrl("");
        local.script(BGM, "{\"id\":99111,\"name\":\"Orbit\"}");
        String row = "{\"id\":411,\"name\":\"Orbit\",\"genre_ids\":[16]}";
        local.script("GET /3/search/tv", "{\"results\":[" + row + "," + row.replace("411","412") + "]}");
        Ani a = success();
        assertEquals("Orbit", a.getTitle());
        assertTrue(a.getTmdb().getId().isBlank());
        assertEquals("cover.png", a.getCover());
        assertEquals(Map.of(BGM,1,"GET /3/search/tv",1), local.calls());
    }

    @Test void uniqueSearchCanSupplyMissingCover() {
        dto.setTmdbUrl("");
        local.script(BGM, "{\"id\":99111,\"name\":\"Orbit\"}");
        local.script("GET /3/search/tv", "{\"results\":[{\"id\":411,\"name\":\"Orbit\",\"genre_ids\":[16]}]}");
        local.script(TV, SERIES);
        Ani a = success();
        assertEquals("Orbit", a.getTitle());
        assertEquals("411", a.getTmdb().getId());
        assertEquals(Map.of(BGM,1,"GET /3/search/tv",1,TV,1,"GET /orbit.jpg",1), local.calls());
    }

    @Test void mismatchedTmdbReplyIsIgnored() {
        local.script(BGM, "{\"id\":99111,\"name\":\"Orbit\"}");
        local.script(TV, SERIES.replace("411","234"));
        Ani a = success();
        assertEquals("Orbit",a.getTitle());
        assertEquals("cover.png",a.getCover());
        assertEquals("411",a.getTmdb().getId());
        assertEquals(Map.of(BGM,1,TV,1),local.calls());
    }

    @Test void bothUnavailableRequiresNameAndPreservesRetryLinks() {
        local.script(BGM, "HTTP 503", "HTTP 503");
        local.script(TV, "HTTP 503", "HTTP 503");
        assertNotEquals(200, draft().getCode());
        dto.setTitle("手填");
        Ani a = success();
        assertEquals("手填", a.getTitle());
        assertEquals("cover.png", a.getCover());
        assertEquals("411", a.getTmdb().getId());
        assertEquals(Map.of(BGM,2,TV,2), local.calls());
    }

    @ParameterizedTest @ValueSource(strings={"https://www.themoviedb.org/movie/1/season/2",
            "https://example.invalid/tv/411", "https://tmdb.org/tv/foo", "https://tmdb.org/tv/411/episode/1"})
    void invalidTmdbLinksStopBeforeNetwork(String url) {
        dto.setTmdbUrl(url);
        assertNotEquals(200,draft().getCode());
        assertTrue(local.calls().isEmpty());
    }

    @Test void invalidBangumiLinkStopsBeforeNetwork() {
        dto.setBgmUrl("https://example.invalid/subject/99111?secret=sample");
        var result = draft();
        assertNotEquals(200, result.getCode());
        assertFalse(result.getMessage().contains("sample"));
        assertTrue(local.calls().isEmpty());
    }

    @Test void typeConflictRequiresCorrectionBeforeQueryingTmdb() {
        local.script(BGM, subject());
        local.script("GET /bgm.png", "COVER_PNG");
        dto.setTmdbUrl("https://www.themoviedb.org/movie/411");
        assertNotEquals(200, draft().getCode());
        assertEquals(Map.of(BGM,1,"GET /bgm.png",1), local.calls());
    }

    @Test void manualNameAndBangumiImageNeedNoTmdbEvenWithoutANameInSubject() {
        local.script(BGM, "{\"id\":99111,\"images\":{\"large\":\"" + local.base + "/bgm.png\"}}");
        local.script("GET /bgm.png","COVER_PNG");
        dto.setTitle("Manual");
        assertEquals("Manual", success().getTitle());
        assertEquals(Map.of(BGM,1,"GET /bgm.png",1), local.calls());
    }

    @Test void completeBangumiWithoutLinkDoesNotEvenSearchTmdb() {
        local.script(BGM, subject());
        local.script("GET /bgm.png","COVER_PNG");
        dto.setTmdbUrl("").setType("mikan");
        assertEquals("环轨", success().getTitle());
        assertEquals(Map.of(BGM,1,"GET /bgm.png",1), local.calls());
    }

    @Test void slowTmdbDoesNotDiscardAvailableBangumiTitle() {
        local.script(BGM, "{\"id\":99111,\"name\":\"Orbit\"}");
        local.script(TV, "METADATA_TIMEOUT");
        Ani a = success();
        assertEquals("Orbit", a.getTitle());
        assertEquals("cover.png", a.getCover());
        assertEquals(Map.of(BGM,1, TV,1), local.calls());
    }

    @Test void onlyTitleResolvesExactBangumiBeforeAnyTmdbSearch() {
        http.when(() -> HttpReq.get("https://api.bgm.tv/search/subject/Orbit?type=2&max_results=25&responseGroup=small"))
                .thenAnswer(call -> HttpRequest.get(local.base + "/search/subject/Orbit"));
        local.script("GET /search/subject/Orbit", "{\"list\":[{\"id\":99111,\"name\":\"Orbit\"}]}");
        local.script(BGM, subject());
        local.script("GET /bgm.png", "COVER_PNG");
        dto.setBgmUrl("").setTmdbUrl("").setTitle("Orbit");
        var a = success();
        assertEquals("Orbit", a.getTitle());
        assertEquals("https://bgm.tv/subject/99111", a.getBgmUrl());
        assertEquals(List.of("GET /search/subject/Orbit", BGM, "GET /bgm.png"),
                local.timeline.stream().map(LocalServices.Call::route).toList());
    }

    @Test void missingImageAndNoDateUseFallbackWithoutInventingAYear() {
        CONFIG.setTitleYear(true);
        local.script(BGM, "{\"id\":99111,\"name\":\"Orbit\",\"images\":{\"large\":\"invalid image\"}}");
        local.script(TV, "{\"id\":411,\"name\":\"Other\",\"poster_path\":\"/orbit.jpg\"}");
        Ani a = success();
        assertEquals("Orbit", a.getTitle());
        assertTrue(a.getImage().endsWith("/orbit.jpg"));
        assertEquals(Map.of(BGM,1,TV,1,"GET /orbit.jpg",1), local.calls());
    }

    @Test void mikanCompletesViaEmbeddedBangumiWithoutTmdb() {
        CONFIG.setMikanHost(local.base);
        local.script("GET /Home/Bangumi/42", """
                <div class="bangumi-title">Orbit</div>
                <div class="bangumi-info">Bangumi番组计划链接：<a href="https://bgm.tv/subject/99111">BGM</a></div>
                """);
        local.script(BGM, subject());
        local.script("GET /bgm.png", "COVER_PNG");
        dto.setBgmUrl("").setType("mikan").setUrl(local.base + "/RSS/Bangumi?bangumiId=42&subgroupid=1");
        Ani a = success();
        assertEquals("环轨", a.getTitle());
        assertEquals("https://bgm.tv/subject/99111", a.getBgmUrl());
        assertEquals(Map.of("GET /Home/Bangumi/42",1,BGM,1,"GET /bgm.png",1), local.calls());
    }
}
