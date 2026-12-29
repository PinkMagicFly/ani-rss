package ani.rss.state;

import ani.rss.entity.Ani;
import ani.rss.entity.Item;
import ani.rss.entity.TorrentBan;
import ani.rss.util.other.ConfigUtil;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Records an RSS submission. The logical number is independent of the filename/marker scope. */
public final class DownloadJournal {
    private DownloadJournal() {}

    public static StateStore store() {
        return new StateStore(ConfigUtil.getConfigDir().toPath());
    }

    public static boolean blocked(Ani ani, Item item) {
        if (!"qBittorrent".equals(ConfigUtil.CONFIG.getDownloadToolType())
                || ani.getNotDownload().contains(item.getEpisode())) return true;
        for (TorrentBan ban : ani.getTorrentBans()) {
            if (ban.infoHash() == null || item.getInfoHash() == null
                    || ban.infoHash().equalsIgnoreCase(item.getInfoHash())
                    || ban.aliases().contains(item.getTorrent())) return true;
        }
        return false;
    }

    public static Optional<StateStore.Claim> begin(StateStore store, Ani ani, Item item, String path) throws SQLException {
        if (blocked(ani, item) || item.getSourceId() == null || item.getSourceEpisode() == null) return Optional.empty();
        String hash = item.getInfoHash();
        BigDecimal raw = BigDecimal.valueOf(item.getSourceEpisode());
        BigDecimal logical = raw.add(BigDecimal.valueOf(item.getOffsetSnapshot()));
        String type = ani.getOva() ? "OVA" : "TV";
        long episode = store.episode(ani.getId(), ani.getSeason(), type, logical);
        long candidate = store.candidate(episode, item.getSourceId(), hash, hash, raw,
                item.getOffsetSnapshot(), item.getScopeSnapshot(), List.of(item.getTorrent()));
        long job = store.enqueue(StateStore.Kind.DOWNLOAD, "rss/" + candidate, episode, "default", candidate, null, path);
        long now = System.currentTimeMillis();
        return store.claim(job, now, TimeUnit.MINUTES.toMillis(5));
    }
}
