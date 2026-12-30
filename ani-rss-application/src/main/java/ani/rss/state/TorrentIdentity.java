package ani.rss.state;

import ani.rss.entity.Item;
import ani.rss.entity.TorrentBan;
import cn.hutool.core.codec.Base32;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Never use a URL basename, arbitrary GUID or ED2K checksum as a BitTorrent hash. */
public final class TorrentIdentity {
    private TorrentIdentity() {}

    private static final Pattern HEX = Pattern.compile("(?i)[a-f0-9]{40}|[a-f0-9]{64}");
    private static final Pattern LINK = Pattern.compile(
            "(?i)(?:/|[?&](?:hash|info_?hash)=)([a-f0-9]{40}|[a-f0-9]{64})(?:[.]torrent)?(?=$|[/?&#])");
    private static final Pattern XT = Pattern.compile("(?i)[?&]xt=urn:(btih|btmh):([^&#]+)");

    public static String hash(String value) {
        if (value == null) return null;
        String text;
        try {
            text = URLDecoder.decode(value.trim(), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (HEX.matcher(text).matches()) return text;
        if (text.startsWith("magnet:?")) {
            var xt = XT.matcher(text);
            String v1 = null, v2 = null;
            while (xt.find()) {
                String key = xt.group(2);
                if ("btih".equals(xt.group(1))) {
                    if (key.matches("[a-z2-7]{32}"))
                        key = HexFormat.of().formatHex(Base32.decode(key.toUpperCase(Locale.ROOT)));
                    if (!key.matches("[a-f0-9]{40}") || v1 != null && !v1.equals(key)) return null;
                    v1 = key;
                } else {
                    if (!key.matches("1220[a-f0-9]{64}") || v2 != null && !v2.equals(key.substring(4))) return null;
                    v2 = key.substring(4);
                }
            }
            return v1 == null ? v2 : v1;
        }
        var link = LINK.matcher(text);
        return link.find() ? link.group(1) : null;
    }

    public static List<String> aliases(Item item) {
        List<String> keys = new ArrayList<>();
        if (item.getEntryId() != null) keys.add(item.getEntryId());
        if (item.getTorrent() != null) keys.add(item.getTorrent());
        return keys;
    }

    public static boolean matches(TorrentBan ban, String hash, List<String> aliases) {
        if (hash != null && hash(ban.infoHash()) != null) return hash.equals(ban.infoHash());
        return !Collections.disjoint(aliases, ban.aliases());
    }

    public static String knownHash(List<String> aliases, Map<String, String> known) {
        var hashes = aliases.stream().map(known::get).map(TorrentIdentity::hash)
                .filter(Objects::nonNull).distinct().toList();
        return hashes.size() == 1 ? hashes.get(0) : null;
    }

    public static boolean banned(List<TorrentBan> bans, Item item) {
        String hash = hash(item.getInfoHash());
        var aliases = aliases(item);
        return bans.stream().anyMatch(ban -> matches(ban, hash, aliases));
    }
}
