package ani.rss.state;

import ani.rss.entity.*;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.RenameUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.http.HttpRequest;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.*;

/** RSS, retry and backfill must use the same claim and final send boundary. */
@Slf4j
public final class DownloadJournal {
    private DownloadJournal() {}

    public static StateStore store() {
        return new StateStore(ConfigUtil.getConfigDir().toPath());
    }

    public enum Reason { ALLOW, EPISODE_BANNED, TORRENT_BANNED, IDENTITY_UNKNOWN, STALE, DISABLED }

    public static Reason reason(Ani ani, Item item) {
        if (item.getEpisodeType() != null) return Reason.DISABLED;
        if (item.getSourceEpisode() == null || item.getOffsetSnapshot() == null || item.getEpisode() == null)
            return Reason.IDENTITY_UNKNOWN;
        if (SubscriptionRules.episodeBanned(ani, item)) return Reason.EPISODE_BANNED;
        if (TorrentIdentity.banned(ani.getTorrentBans(), item)) return Reason.TORRENT_BANNED;
        if (TorrentIdentity.hash(item.getInfoHash()) == null ||
                ani.getTorrentBans().stream().anyMatch(b -> TorrentIdentity.hash(b.infoHash()) == null))
            return Reason.IDENTITY_UNKNOWN;
        return Reason.ALLOW;
    }

    private static boolean stale(Ani current, Ani snapshot, Item item) {
        if (!Objects.equals(current.getFormBatch(), snapshot.getFormBatch())
                || !Objects.equals(current.getRuleRevision(), snapshot.getRuleRevision())
                || !Objects.equals(current.getSeason(), snapshot.getSeason())
                || !Objects.equals(current.getOva(), snapshot.getOva())
                || !Objects.equals(current.getOffsetScope(), item.getScopeSnapshot())) return true;
        if (current.getSourceId().equals(item.getSourceId()))
            return !current.getOva() && !Objects.equals(current.getOffset(), item.getOffsetSnapshot());
        return !Boolean.TRUE.equals(ConfigUtil.CONFIG.getStandbyRss()) || current.getStandbyRssList().stream()
                .noneMatch(r -> r.getSourceId().equals(item.getSourceId())
                        && (current.getOva() || Objects.equals(r.getOffset(), item.getOffsetSnapshot())));
    }

    public static Reason latest(Ani snapshot, Item item) {
        synchronized (AniUtil.class) {
            if (DeletionGate.blocked(snapshot.getId()) || DeletionGate.blocked(TorrentIdentity.hash(item.getInfoHash()))) return Reason.STALE;
            if (!"qBittorrent".equals(ConfigUtil.CONFIG.getDownloadToolType())) return Reason.DISABLED;
            Ani current = AniUtil.ANI_LIST.stream().filter(a -> a.getId().equals(snapshot.getId())).findFirst().orElse(null);
            if (current == null || stale(current, snapshot, item)) return Reason.STALE;
            if (!Boolean.TRUE.equals(current.getEnable())) return Reason.DISABLED;
            return reason(current, item);
        }
    }

    /** Provisional entries may fetch metadata, never write a cache or claim until resolved. */
    public static boolean permits(Ani snapshot, Item item, boolean metadata) {
        synchronized (AniUtil.class) {
            Reason decision = latest(snapshot, item);
            if (decision == Reason.ALLOW) return true;
            if (!metadata) return false;
            if (decision == Reason.IDENTITY_UNKNOWN) return TorrentIdentity.hash(item.getInfoHash()) == null;
            return decision == Reason.TORRENT_BANNED && DownloadRules.current(snapshot.getId()).getTorrentBans()
                    .stream().anyMatch(b -> TorrentIdentity.hash(b.infoHash()) == null
                            && !Collections.disjoint(b.aliases(), TorrentIdentity.aliases(item)));
        }
    }

    public static boolean resolved(Ani snapshot, Item item) throws SQLException {
        synchronized (AniUtil.class) {
            if (latest(snapshot, item) == Reason.STALE) return false;
            DownloadRules.resolve(DownloadRules.current(snapshot.getId()), item);
            return permits(snapshot, item, false);
        }
    }

    public static Optional<StateStore.Claim> begin(StateStore store, Ani ani, Item item, String path) throws SQLException {
        synchronized (AniUtil.class) {
            if (!permits(ani, item, false)) return Optional.empty();
            String hash = TorrentIdentity.hash(item.getInfoHash());
            BigDecimal raw = BigDecimal.valueOf(item.getSourceEpisode());
            BigDecimal logical = raw.add(BigDecimal.valueOf(item.getOffsetSnapshot()));
            long episode = store.episode(ani.getId(), ani.getSeason(), ani.getOva() ? "OVA" : "TV", logical);
            long candidate = store.candidate(episode, item.getSourceId(), hash, hash, raw,
                    item.getOffsetSnapshot(), item.getScopeSnapshot(), TorrentIdentity.aliases(item));
            return store.claimDownload(episode, candidate, hash, path, "default");
        }
    }

    /** Hold the subscription write lock through the single POST, never during confirmation polling. */
    public static boolean send(StateStore store, StateStore.Claim claim, Ani ani, Item item,
                               HttpRequest request) throws SQLException {
        synchronized (AniUtil.class) {
            if (!permits(ani, item, false)) {
                store.cancelReady(claim.id(), "RULE_CHANGED");
                return false;
            }
            if (!store.intent(claim, System.currentTimeMillis())) return false;
            if (!post(request)) {
                store.rejected(claim);
                return false;
            }
            return true;
        }
    }

    public static boolean post(HttpRequest request) {
        if (!Thread.holdsLock(AniUtil.class)) throw new IllegalStateException("提交前必须锁定并复核订阅规则");
        return request.setFollowRedirects(false).thenFunction(response -> {
            if (response.getStatus() >= 400 && response.getStatus() < 500 && response.getStatus() != 408) return false;
            if (!response.isOk()) throw new IllegalStateException("提交待确认");
            return !"Fails.".equalsIgnoreCase(response.body().trim());
        });
    }

    public static void reconcile(Ani ani, List<TorrentsInfo> torrents) {
        StateStore store = store();
        try {
            store.recover(System.currentTimeMillis());
            for (var task : store.submissions(ani.getId())) {
                if (!"UNKNOWN".equals(task.status()) || task.season() != ani.getSeason()) continue;
                boolean found = torrents.stream().anyMatch(t -> t.getHash().equalsIgnoreCase(task.infoHash())
                        && Objects.equals(task.target(), t.getDownloadDir()));
                if (found && store.reconcile(task.id(), task.infoHash(), "QB_HASH_AND_PATH") && "TV".equals(task.kind()))
                    TorrentUtil.touchEpisodeMarker(ani, new Item()
                            .setEpisodeMarkerToken(RenameUtil.getSeasonEpisodeToken(task.season(), task.marker())));
            }
        } catch (SQLException e) {
            log.warn("下载任务核对失败，保留待确认状态");
        }
    }
}
