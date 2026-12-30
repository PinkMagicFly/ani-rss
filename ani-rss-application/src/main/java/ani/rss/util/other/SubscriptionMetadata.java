package ani.rss.util.other;

import ani.rss.entity.Ani;
import ani.rss.entity.BgmInfo;
import ani.rss.service.DownloadService;
import ani.rss.util.basic.HttpReq;
import cn.hutool.core.util.StrUtil;
import cn.hutool.extra.spring.SpringUtil;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import wushuo.tmdb.api.entity.Tmdb;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static ani.rss.util.other.ConfigUtil.CONFIG;

/** Resolve user-selected subjects only while preparing a draft. Never fetch a pasted page URL. */
public final class SubscriptionMetadata {
    private SubscriptionMetadata() {}

    public static class InputError extends IllegalArgumentException {
        public InputError(String message) { super(message); }
    }

    private static final Pattern BGM = Pattern.compile("/subject/([1-9][0-9]{0,9})/?");
    private static final Pattern TMDB = Pattern.compile(
            "/(tv|movie)/([1-9][0-9]{0,9})(?:-[^/]+)?(?:/season/([0-9]{1,4}))?/?");

    private static String path(String text, Set<String> hosts, String error) {
        try {
            URI uri = URI.create(text.strip());
            if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && hosts.contains(uri.getHost().toLowerCase(Locale.ROOT))
                    && uri.getUserInfo() == null && uri.getPort() == -1) return uri.getPath();
        } catch (IllegalArgumentException ignored) {
            // Do not include query strings or pasted credentials in diagnostics.
        }
        throw new InputError(error);
    }

    public static String bangumi(String url) {
        if (StrUtil.isBlank(url)) return "";
        String error = "请填写 Bangumi 条目链接，例如 https://bgm.tv/subject/123";
        var match = BGM.matcher(path(url, Set.of("bgm.tv", "bangumi.tv", "chii.in"), error));
        if (!match.matches()) throw new InputError(error);
        return "https://bgm.tv/subject/" + match.group(1);
    }

    public record Link(String type, String id, Integer season) {
        public String url() {
            return "https://www.themoviedb.org/" + type + "/" + id + (season == null ? "" : "/season/" + season);
        }
    }

    public static Link tmdb(String url) {
        if (StrUtil.isBlank(url)) return null;
        String error = "请填写 TMDB 剧集、季或电影链接";
        var match = TMDB.matcher(path(url, Set.of("www.themoviedb.org", "themoviedb.org", "tmdb.org", "www.tmdb.org"), error));
        if (!match.matches() || ("movie".equals(match.group(1)) && match.group(3) != null))
            throw new InputError(error);
        return new Link(match.group(1), match.group(2), match.group(3) == null ? null : Integer.valueOf(match.group(3)));
    }

    private static String text(JsonObject obj, String key) {
        var value = obj.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString().strip() : "";
    }

    private static Date date(String raw) {
        try {
            return Date.from(LocalDate.parse(raw).atStartOfDay(ZoneId.systemDefault()).toInstant());
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private record Detail(Tmdb item, String original, String cover, Date aired, int count) {}

    private static JsonObject request(String path, String extra) {
        String api = StrUtil.blankToDefault(CONFIG.getTmdbApi(), "https://api.themoviedb.org").replaceFirst("/+$", "");
        String language = StrUtil.blankToDefault(CONFIG.getTmdbLanguage(), "zh-CN");
        String url = api + "/3/" + path
                + "?api_key=" + URLEncoder.encode(TmdbUtils.config.getTmdbApiKey(), StandardCharsets.UTF_8)
                + "&language=" + URLEncoder.encode(language, StandardCharsets.UTF_8) + extra;
        return HttpReq.get(url).timeout(5000).setFollowRedirects(false).thenFunction(res -> {
            HttpReq.assertStatus(res);
            return JsonParser.parseString(res.body()).getAsJsonObject();
        });
    }

    private static Detail lookup(Link link, int season) {
        JsonObject body = request(link.type + "/" + link.id, "");
        if (!link.id.equals(text(body, "id"))) throw new IllegalArgumentException("TMDB 条目不匹配");
        boolean movie = "movie".equals(link.type);
        String field = movie ? "title" : "name";
        String original = RenameUtil.getName(text(body, "original_" + field));
        String name = RenameUtil.getName(StrUtil.blankToDefault(text(body, field), original));
        Date first = date(text(body, movie ? "release_date" : "first_air_date"));
        Date aired = movie || season == 1 ? first : null;
        String image = text(body, "poster_path");
        int count = 0;
        // A series-wide number_of_episodes cannot be used to stop a single season.
        if (!movie && body.has("seasons") && body.get("seasons").isJsonArray()) {
            for (var row : body.getAsJsonArray("seasons")) {
                if (!row.isJsonObject()) continue;
                var s = row.getAsJsonObject();
                if (!Integer.toString(season).equals(text(s, "season_number"))) continue;
                aired = Optional.ofNullable(date(text(s, "air_date"))).orElse(aired);
                image = StrUtil.blankToDefault(text(s, "poster_path"), image);
                String size = text(s, "episode_count");
                if (size.matches("[1-9][0-9]{0,4}")) count = Integer.parseInt(size);
                break;
            }
        }
        String cover = image.matches("/[a-zA-Z0-9_-]+\\.(jpg|png|webp)") ? "https://image.tmdb.org/t/p/w342" + image : "";
        return new Detail(new Tmdb().setId(link.id).setName(name).setDate(first), original, cover, aired, count);
    }

    public static String refreshName(Ani ani) {
        Link link = tmdb(ani.getTmdbUrl());
        if (link == null) return TmdbUtils.getFinalName(ani);
        Tmdb item = lookup(link, ani.getSeason()).item;
        if (StrUtil.isBlank(item.getName())) return "";
        if (ani.getTmdb() != null && link.id.equals(ani.getTmdb().getId()))
            item.setTmdbGroupId(ani.getTmdb().getTmdbGroupId());
        ani.setTmdb(item);
        return TmdbUtils.getFinalName(item.getName(), item);
    }

    public static void fill(Ani ani, String manual, Link link, List<String> notes) {
        BgmInfo bgm = null;
        try {
            if (StrUtil.isNotBlank(ani.getBgmUrl())) {
                bgm = BgmUtil.getBgmInfo(ani, true);
            } else if (link == null) {
                String hint = StrUtil.blankToDefault(ani.getMikanTitle(), StrUtil.trim(manual));
                if (StrUtil.isNotBlank(hint)) {
                    List<BgmInfo> matches = BgmUtil.search(hint).stream()
                            .filter(it -> hint.equalsIgnoreCase(it.getNameCn()) || hint.equalsIgnoreCase(it.getName()))
                            .toList();
                    if (matches.size() == 1) bgm = BgmUtil.getBgmInfo(matches.get(0).getId(), true);
                }
            }
        } catch (RuntimeException failure) {
            notes.add("Bangumi 资料暂不可用");
        }
        merge(ani, manual, link, bgm, notes);
    }

    // No pasted ID: only accept an unambiguous exact title. Never select the first fuzzy match.
    private static Link find(String title, boolean movie) {
        String type = movie ? "movie" : "tv";
        String field = movie ? "title" : "name";
        var result = request("search/" + type, "&query=" + URLEncoder.encode(title, StandardCharsets.UTF_8));
        if (result.has("total_pages") && !"1".equals(text(result, "total_pages"))) return null;
        Link match = null;
        for (var entry : result.getAsJsonArray("results")) {
            JsonObject row = entry.getAsJsonObject();
            String id = text(row, "id");
            if (!id.matches("[1-9][0-9]{0,9}") || (!title.equalsIgnoreCase(RenameUtil.getName(text(row, field)))
                    && !title.equalsIgnoreCase(RenameUtil.getName(text(row, "original_" + field))))) continue;
            if (Boolean.TRUE.equals(CONFIG.getTmdbAnime()) && (!row.has("genre_ids")
                    || !row.getAsJsonArray("genre_ids").contains(new JsonPrimitive(16)))) continue;
            if (match != null) return null;
            match = new Link(type, id, null);
        }
        return match;
    }

    private static void associate(Ani ani, Link link, BgmInfo bgm) {
        if (link == null) return;
        ani.setTmdbUrl(link.url()).setTmdb(new Tmdb().setId(link.id).setName(""));
        boolean movie = "movie".equals(link.type);
        if (bgm == null || StrUtil.isBlank(bgm.getPlatform())) ani.setOva(movie);
        else if (ani.getOva() != movie) throw new InputError("Bangumi 和 TMDB 类型不同，请核对链接");
        if (link.season == null) return;
        if (bgm != null && ani.getSeason() > 1 && !link.season.equals(ani.getSeason()))
            throw new InputError("Bangumi 和 TMDB 季号不同，请核对链接");
        ani.setSeason(link.season);
    }

    private static Detail fallback(Ani ani, String hint, Link link, List<String> notes) {
        if (link == null && StrUtil.isBlank(hint)) return null;
        try {
            Link target = link == null ? find(hint, ani.getOva()) : link;
            if (target != null) return lookup(target, ani.getSeason());
            notes.add("无法唯一匹配 TMDB，可填写条目链接");
        } catch (RuntimeException failure) {
            notes.add("TMDB 资料暂不可用");
        }
        return null;
    }

    static void merge(Ani ani, String manual, Link link, BgmInfo bgm, List<String> notes) {
        if (bgm != null) BgmUtil.applySubject(bgm, ani);
        if (ani.getSeason() == null) ani.setSeason(1);
        associate(ani, link, bgm);
        String primary = bgm == null ? "" : BgmUtil.getFinalName(bgm);
        if ("无标题".equals(primary)) primary = "";
        String title = StrUtil.blankToDefault(StrUtil.trim(manual), primary);

        // A missing score, ID, date or season count alone must not cause extra traffic.
        if (StrUtil.isBlank(title) || !hasCover(ani)) {
            String hint = StrUtil.blankToDefault(primary, StrUtil.blankToDefault(RenameUtil.getName(ani.getMikanTitle()), title));
            Detail detail = fallback(ani, hint, link, notes);
            if (detail != null) {
                ani.setTmdb(detail.item);
                String name = detail.item.getName();
                if (StrUtil.isNotBlank(name)) ani.setThemoviedbName(TmdbUtils.getFinalName(name, detail.item));
                if (StrUtil.isBlank(title)) title = name;
                if (StrUtil.isBlank(ani.getJpTitle())) ani.setJpTitle(detail.original);
                if ((bgm == null || bgm.getDate() == null) && detail.aired != null) ani.setReleaseDate(detail.aired);
                if (ani.getTotalEpisodeNumber() == 0 && !Boolean.TRUE.equals(ani.getTotalEpisodeNumberLocked()))
                    ani.setTotalEpisodeNumber(detail.count);
                if (!hasCover(ani) && StrUtil.isNotBlank(detail.cover))
                    ani.setCover(AniUtil.saveJpg(detail.cover)).setImage(detail.cover);
            }
        }

        if (StrUtil.isBlank(title)) title = RenameUtil.getName(ani.getMikanTitle());
        if (StrUtil.isBlank(title)) throw new InputError("未取得名称，请检查链接或手动填写番剧名称");
        if (StrUtil.isBlank(manual)) {
            Date date = bgm == null ? null : bgm.getDate();
            if (date == null && StrUtil.isNotBlank(ani.getTmdb().getId())) date = ani.getTmdb().getDate();
            title = TmdbUtils.getFinalName(title, new Tmdb().setId(ani.getTmdb().getId()).setDate(date));
        }
        ani.setTitle(title);
        if (StrUtil.isBlank(ani.getCover())) ani.setCover(AniUtil.saveJpg(""));
        if (!hasCover(ani)) notes.add("未取得封面，可稍后手动更新");
        if (ani.getOva()) ani.setProcrastinating(false);
        ani.setDownloadPath(SpringUtil.getBean(DownloadService.class).getDownloadPath(ani));
    }

    private static boolean hasCover(Ani ani) {
        return StrUtil.isNotBlank(ani.getCover()) && !"cover.png".equals(ani.getCover());
    }
}
