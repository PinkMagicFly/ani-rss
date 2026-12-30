package ani.rss.util.other;

import ani.rss.commons.CacheUtils;
import ani.rss.commons.GsonStatic;
import ani.rss.entity.Ani;
import ani.rss.entity.BgmInfo;
import ani.rss.entity.Config;
import ani.rss.service.DownloadService;
import ani.rss.util.basic.HttpReq;
import cn.hutool.core.convert.Convert;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.net.url.UrlBuilder;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.*;
import cn.hutool.extra.spring.SpringUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import wushuo.tmdb.api.entity.Tmdb;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * BGM
 */
@Slf4j
public class BgmUtil {
    private static final String host = "https://api.bgm.tv";

    /**
     * 获取bgm名称
     *
     * @param bgmInfo
     * @return
     */
    public static synchronized String getFinalName(BgmInfo bgmInfo) {
        Config config = ConfigUtil.CONFIG;

        Boolean bgmJpName = config.getBgmJpName();

        String name = bgmInfo.getName();
        String nameCn = bgmInfo.getNameCn();
        String title = StrUtil.blankToDefault(nameCn, name);

        if (bgmJpName) {
            title = name;
        }

        if (StrUtil.isBlank(title)) {
            title = "无标题";
        }

        return title.trim();
    }

    /**
     * 获取bgm名称
     *
     * @param bgmInfo
     * @param tmdb
     * @return
     */
    public static synchronized String getFinalName(BgmInfo bgmInfo, Tmdb tmdb) {
        Config config = ConfigUtil.CONFIG;
        Boolean titleYear = config.getTitleYear();

        String title = getFinalName(bgmInfo);

        Date date = bgmInfo.getDate();

        if (titleYear) {
            title = StrFormatter.format("{} ({})", title, DateUtil.year(date));
        }

        return TmdbUtils.getFinalName(title, tmdb);
    }

    /**
     * 搜索番剧
     *
     * @param name
     * @return
     */
    public static List<BgmInfo> search(String name) {
        if (StrUtil.isBlank(name)) {
            return new ArrayList<>();
        }

        name = name.replace("1/2", "½");

        String url = UrlBuilder.of(host + "/search/subject/" + name)
                .addQuery("type", 2)
                .addQuery("max_results", 25)
                .addQuery("responseGroup", "small")
                .toString();

        HttpRequest httpRequest = HttpReq.get(url);

        return throttled(httpRequest)
                .thenFunction(res -> {
                    if (!res.isOk()) {
                        return new ArrayList<>();
                    }
                    String body = res.body();
                    if (!JSONUtil.isTypeJSON(body)) {
                        return new ArrayList<>();
                    }

                    JsonObject jsonObject = GsonStatic.fromJson(body, JsonObject.class);
                    JsonElement code = jsonObject.get("code");
                    if (Objects.nonNull(code)) {
                        if (code.getAsInt() == 404) {
                            return new ArrayList<>();
                        }
                    }
                    JsonArray list = jsonObject.getAsJsonArray("list");
                    List<BgmInfo> bgmInfos = GsonStatic.fromJsonList(list, BgmInfo.class);
                    for (BgmInfo bgmInfo : bgmInfos) {
                        Integer season = getSeasonByBgmInfo(bgmInfo);
                        bgmInfo.setSeason(season);
                    }
                    return bgmInfos;
                });
    }

    /**
     * 获取番剧id
     *
     * @param ani
     * @return
     */
    public static String getSubjectId(Ani ani) {
        String bgmUrl = ani.getBgmUrl();
        if (StrUtil.isBlank(bgmUrl) && "mikan".equals(ani.getType())) {
            String bangumiId = AniUtil.getBangumiId(ani);
            Assert.notBlank(bangumiId, "无法取得 bangumiId, {}", ani.getTitle());
            MikanUtil.getMikanInfo(ani, "");
            bgmUrl = ani.getBgmUrl();
        }
        Assert.notBlank(bgmUrl, "bgmUrl 不能为空");
        String regStr = "^http(s)?://.+\\/(\\d+)(\\/)?$";
        Assert.isTrue(ReUtil.contains(regStr, bgmUrl));
        return ReUtil.get(regStr, bgmUrl, 2);
    }

    private static final int PAGE_SIZE = 200;

    private static JsonObject episodePage(String subjectId, int type, int offset, int limit) {
        return throttled(HttpReq.get(host + "/v0/episodes"))
                .form("subject_id", subjectId)
                .form("type", type)
                .form("limit", limit)
                .form("offset", offset)
                .thenFunction(res -> {
                    HttpReq.assertStatus(res);
                    return GsonStatic.GSON.fromJson(res.body(), JsonObject.class);
                });
    }

    /** Only publish complete pages. A failed second request must not truncate the title cache. */
    public static List<JsonObject> getEpisodes(String subjectId, int type) {
        List<JsonObject> episodes = new ArrayList<>();
        int total;
        do {
            JsonObject page = episodePage(subjectId, type, episodes.size(), PAGE_SIZE);
            total = page.get("total").getAsInt();
            JsonArray data = page.getAsJsonArray("data");
            if (data.isEmpty() && episodes.size() < total) throw new IllegalStateException("Bangumi 剧集分页不完整");
            for (JsonElement entry : data) episodes.add(entry.getAsJsonObject());
        } while (episodes.size() < total);
        return episodes;
    }

    /**
     * 获取对应的bgm信息
     *
     * @param ani
     * @param isCache
     * @return
     */
    public static BgmInfo getBgmInfo(Ani ani, Boolean isCache) {
        String subjectId = getSubjectId(ani);
        Assert.notBlank(subjectId, "无法取得 subjectId, {}", ani.getTitle());
        return getBgmInfo(subjectId, isCache);
    }

    /**
     * 获取对应的bgm信息
     *
     * @param ani
     * @return
     */
    public static BgmInfo getBgmInfo(Ani ani) {
        String subjectId = getSubjectId(ani);
        return getBgmInfo(subjectId);
    }

    /**
     * 获取对应的bgm信息
     *
     * @param subjectId
     * @return
     */
    public static BgmInfo getBgmInfo(String subjectId) {
        return getBgmInfo(subjectId, false);
    }

    /**
     * 获取对应的bgm信息
     *
     * @param subjectId
     * @param isCache
     * @return
     */
    public static BgmInfo getBgmInfo(String subjectId, Boolean isCache) {
        Function<HttpResponse, BgmInfo> fun = res -> {
            HttpReq.assertStatus(res);
            String body = res.body();
            Assert.isTrue(JSONUtil.isTypeJSON(body), "no json");
            BgmInfo bgmInfo = GsonStatic.fromJson(body, BgmInfo.class);

            String name = bgmInfo.getName();
            String nameCn = bgmInfo.getNameCn();

            name = RenameUtil.getName(name);
            nameCn = RenameUtil.getName(nameCn);

            int season = getSeasonByBgmInfo(bgmInfo);

            return bgmInfo
                    .setName(name)
                    .setNameCn(nameCn)
                    .setSeason(season);
        };

        Assert.isTrue(subjectId != null && subjectId.matches("[0-9]+"), "Bangumi 条目 ID 无效");
        String key = "bgm.subject." + subjectId;
        BgmInfo previous = CacheUtils.get(key);
        if (isCache && previous != null) return previous;
        try {
            BgmInfo info = throttled(HttpReq.get(host + "/v0/subjects/" + subjectId)).thenFunction(fun);
            Assert.isTrue(subjectId.equals(info.getId()), "Bangumi 条目不匹配");
            if (previous != null) {
                if (score(info) == null) info.setRating(previous.getRating());
                if (info.getEps() == null || info.getEps() <= 0) info.setEps(previous.getEps());
                if (info.getImages() == null) info.setImages(previous.getImages());
            }
            CacheUtils.put(key, info, TimeUnit.MINUTES.toMillis(10));
            return info;
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("Bangumi 资料暂不可用，请手动核对");
        }
    }

    static Double cachedScore(String subjectId) {
        return subjectId == null ? null : score(CacheUtils.get("bgm.subject." + subjectId));
    }

    public static Double score(BgmInfo info) {
        return Optional.ofNullable(info).map(BgmInfo::getRating).map(BgmInfo.Rating::getScore)
                .filter(value -> value > 0 && value <= 10).orElse(null);
    }

    public static Integer getSeasonByBgmInfo(BgmInfo bgmInfo) {
        String name = bgmInfo.getName();
        String nameCn = bgmInfo.getNameCn();
        List<BgmInfo.Tag> tags = bgmInfo.getTags();
        tags = ObjectUtil.defaultIfNull(tags, new ArrayList<>());

        // 从标签获取季
        for (BgmInfo.Tag tag : tags) {
            String tagName = tag.getName();
            int season = getSeasonByName(tagName);
            if (season > 1) {
                return season;
            }
        }

        // 从中文标题获取季
        if (StrUtil.isNotBlank(nameCn)) {
            int season = getSeasonByName(nameCn);
            if (season > 1) {
                return season;
            }
        }

        // 从原标题获取季
        if (StrUtil.isNotBlank(name)) {
            int season = getSeasonByName(name);
            if (season > 1) {
                return season;
            }
        }

        // 都未匹配到 返回季度1
        return 1;
    }

    public static Integer getSeasonByName(String name) {
        int season = 1;

        List<String> regexList = List.of(
                // 第一季 第一期
                "第 ?([一二三四五六七八九十百千]+) ?[季期]",
                // Season 1
                "[Ss]eason ?(\\d+)",
                // 1st Season
                "(\\d+)(st|nd|rd|th) ?[Ss]eason",
                // S1 S01
                "[Ss](\\d+)$"
        );

        for (String regex : regexList) {
            if (!ReUtil.contains(regex, name)) {
                continue;
            }

            try {
                String s = ReUtil.get(regex, name, 1);
                if (NumberUtil.isInteger(s)) {
                    season = Integer.parseInt(s);
                } else {
                    season = Convert.chineseToNumber(s);
                }
            } catch (Exception ignored) {
            }
        }
        return season;
    }

    private static synchronized HttpRequest throttled(HttpRequest request) {
        ThreadUtil.sleep(RandomUtil.randomInt(500, 1000));
        return request;
    }

    /**
     * 获取每集的标题
     *
     * @param ani
     * @return
     */
    public static synchronized Map<Integer, Function<Boolean, String>> getEpisodeTitleMap(Ani ani) {
        Map<Integer, Function<Boolean, String>> episodeTitleMap = new HashMap<>();

        if (ani == null || StrUtil.isBlank(ani.getBgmUrl())) {
            return episodeTitleMap;
        }

        String subjectId = getSubjectId(ani);

        if (StrUtil.isBlank(subjectId)) {
            return episodeTitleMap;
        }

        if (ani.getOva()) {
            return episodeTitleMap;
        }

        String key = "BGM_getEpisodeTitleMap:" + subjectId;

        Map<Integer, Function<Boolean, String>> cacheMap = CacheUtils.get(key);
        if (Objects.nonNull(cacheMap)) {
            return cacheMap;
        }

        try {
            List<JsonObject> data = getEpisodes(subjectId, 0);
            for (JsonObject it : data) {
                int ep = it.get("ep").getAsInt();
                String jpTitle = it.get("name").getAsString();

                String title = it.get("name_cn").getAsString();
                title = StrUtil.blankToDefault(title, it.get("name").getAsString());

                title = RenameUtil.getName(title);
                jpTitle = RenameUtil.getName(jpTitle);

                String defaultEpisodeTitle = "第" + ep + "集";

                title = StrUtil.blankToDefault(title, defaultEpisodeTitle);
                jpTitle = StrUtil.blankToDefault(jpTitle, defaultEpisodeTitle);

                AtomicReference<String> titleRef = new AtomicReference<>(title);
                AtomicReference<String> jpTitleRef = new AtomicReference<>(jpTitle);

                episodeTitleMap.put(ep, jp -> jp ? jpTitleRef.get() : titleRef.get());
            }
        } catch (RuntimeException e) {
            log.warn("Bangumi 剧集标题暂不可用，请手动核对");
            return Map.of();
        }
        if (!episodeTitleMap.isEmpty()) CacheUtils.put(key, episodeTitleMap, TimeUnit.MINUTES.toMillis(5));
        return episodeTitleMap;
    }

    /**
     * 获取集数 排除ova
     *
     * @param bgmInfo
     * @return
     */
    public static Integer getEps(BgmInfo bgmInfo) {
        int eps = Objects.requireNonNullElse(bgmInfo.getEps(), 0);
        String subjectId = bgmInfo.getId();
        if (eps < 1) {
            return 0;
        }
        if (StrUtil.isBlank(subjectId)) return eps;
        try {
            // The filtered page provides the full count without fetching every episode.
            int total = episodePage(subjectId, 0, 0, 1).get("total").getAsInt();
            if (total > 0) return total;
        } catch (RuntimeException e) {
            log.warn("Bangumi 剧集列表暂不可用，沿用条目提供的集数");
        }
        return eps;
    }

    /**
     * bgm转ani
     *
     * @param bgmInfo
     * @param ani
     * @return
     */
    public static Ani toAni(BgmInfo bgmInfo, Ani ani) {
        Config config = ConfigUtil.CONFIG;
        String bgmImage = config.getBgmImage();
        // 使用tmdb标题
        Boolean tmdb = config.getTmdb();

        String title = BgmUtil.getFinalName(bgmInfo);

        int eps = getEps(bgmInfo);

        BgmInfo.Images images = bgmInfo.getImages();

        String image = images == null ? null : (String) ReflectUtil.getFieldValue(images, bgmImage);
        Double score = score(bgmInfo);
        if (score != null) ani.setScore(score);
        if (eps > 0 && !Boolean.TRUE.equals(ani.getTotalEpisodeNumberLocked())) ani.setTotalEpisodeNumber(eps);
        if (StrUtil.isBlank(ani.getCover()) && StrUtil.isBlank(image)) ani.setCover(AniUtil.saveJpg(""));
        if (StrUtil.isNotBlank(image)) {
            String cover = AniUtil.saveJpg(image);
            if (!"cover.png".equals(cover) || StrUtil.isBlank(ani.getCover())) ani.setImage(image).setCover(cover);
        }

        String platform = bgmInfo.getPlatform();

        boolean ova = List.of("OVA", "剧场版").contains(StrUtil.nullToEmpty(platform).toUpperCase());

        Date date = bgmInfo.getDate();

        ani
                .setBgmUrl("https://bgm.tv/subject/" + bgmInfo.getId())
                // 标题
                .setTitle(title)
                .setJpTitle(bgmInfo.getName())
                // 季
                .setSeason(bgmInfo.getSeason())
                .setOva(ova);
        if (date != null) ani.setReleaseDate(date);

        // 获取tmdb标题
        String themoviedbName = TmdbUtils.getFinalName(ani);

        // 是否使用tmdb标题
        if (StrUtil.isNotBlank(themoviedbName) && tmdb) {
            ani
                    .setTitle(themoviedbName);
        } else {
            title = BgmUtil.getFinalName(bgmInfo, ani.getTmdb());
            ani.setTitle(title);
        }

        // 下载位置
        String downloadPath = SpringUtil.getBean(DownloadService.class).getDownloadPath(ani);

        if (ova) {
            // 剧场版默认不开启摸鱼检测
            ani.setProcrastinating(false);
        }

        return ani
                // tmdb 标题
                .setThemoviedbName(themoviedbName)
                .setDownloadPath(downloadPath);
    }


}
