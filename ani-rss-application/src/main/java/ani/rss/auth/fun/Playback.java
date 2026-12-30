package ani.rss.auth.fun;

import ani.rss.entity.PlayItem;
import ani.rss.util.other.AuthUtil;
import cn.hutool.cache.CacheUtil;
import cn.hutool.cache.impl.FIFOCache;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.util.*;
import java.util.function.Function;

/** Native video range requests cannot set an Authorization header. Only grant files from the
 * authenticated playlist, for the current login, without putting its credential into a URL. */
public final class Playback implements Function<HttpServletRequest, Boolean> {
    private record Grant(String login, Set<String> files) {}
    private static final String NAME = "ani_playback";
    private static final FIFOCache<String, Grant> GRANTS = CacheUtil.newFIFOCache(256, 3_600_000);

    public static void allow(HttpServletRequest request, HttpServletResponse response, List<PlayItem> items) {
        if (items.isEmpty() || !new Header().apply(request)) return;
        Set<String> files = new HashSet<>();
        for (var item : items) {
            files.add(item.getFilename());
            for (var sub : item.getSubtitles()) files.add(sub.getUrl());
        }
        String id = UUID.randomUUID().toString();
        GRANTS.put(id, new Grant(request.getHeader("Authorization"), Set.copyOf(files)));
        Cookie cookie = new Cookie(NAME, id);
        cookie.setHttpOnly(true);
        cookie.setSecure(request.isSecure());
        cookie.setAttribute("SameSite", "Strict");
        cookie.setPath(request.getContextPath() + "/api/file");
        response.addCookie(cookie);
    }

    public static void clear(HttpServletRequest request, HttpServletResponse response) {
        Cookie cookie = new Cookie(NAME, "");
        cookie.setPath(request.getContextPath() + "/api/file");
        cookie.setMaxAge(0);
        cookie.setHttpOnly(true);
        cookie.setSecure(request.isSecure());
        response.addCookie(cookie);
    }

    @Override
    public Boolean apply(HttpServletRequest request) {
        String[] filenames = request.getParameterValues("filename");
        String site = request.getHeader("Sec-Fetch-Site");
        if (filenames == null || filenames.length != 1 || request.getCookies() == null
                || (site != null && !"same-origin".equals(site))) return false;
        for (Cookie cookie : request.getCookies()) {
            if (!NAME.equals(cookie.getName())) continue;
            Grant grant = GRANTS.get(cookie.getValue());
            if (grant != null && grant.files.contains(filenames[0])
                    && grant.login.equals(AuthUtil.getAuth(AuthUtil.getLogin()))) return true;
        }
        return false;
    }
}
