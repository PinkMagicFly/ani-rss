package ani.rss.state;

import ani.rss.entity.Ani;
import ani.rss.entity.Item;
import ani.rss.entity.TorrentBan;
import ani.rss.util.other.AniUtil;
import cn.hutool.core.util.ObjectUtil;

import java.sql.SQLException;
import java.util.*;

/** One optimistic, all-or-nothing change per subscription. Lock order is AniUtil then LocalFiles. */
public final class DownloadRules {
    private DownloadRules() {}

    public enum Scope { TORRENT, EPISODE }
    public enum Action { BAN, ALLOW }
    public record Change(Scope scope, Action action, Double logicalEpisode, Double episode,
                         String infoHash, List<String> aliases) {}
    public record Request(String id, String formBatch, Long ruleRevision, List<Change> changes) {}
    public record Snapshot(long ruleRevision, List<Double> notDownload, List<Integer> legacyOffsets,
                           List<Double> episodeBans, List<TorrentBan> torrentBans,
                           List<StateStore.Submission> submitted, boolean conflict) {}

    public static Ani current(String id) {
        return AniUtil.ANI_LIST.stream().filter(a -> a.getId().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("订阅不存在，请刷新"));
    }

    public static Snapshot update(Request request) throws SQLException {
        synchronized (AniUtil.class) {
            if (request.changes() == null || request.ruleRevision() == null || request.formBatch() == null)
                throw new IllegalArgumentException("缺少规则批次、修订号或操作列表");
            DeletionGate.check(request.id());
            Ani current = current(request.id());
            if (!Objects.equals(current.getFormBatch(), request.formBatch()))
                throw new IllegalArgumentException("配置批次已变更，请重新打开订阅");
            Ani next = ObjectUtil.clone(current);
            next.setNotDownload(new ArrayList<>(current.getNotDownload()))
                    .setEpisodeBans(new ArrayList<>(current.getEpisodeBans()))
                    .setTorrentBans(new ArrayList<>(current.getTorrentBans()));
            var store = DownloadJournal.store();
            Map<String, String> known = request.changes().stream().anyMatch(change ->
                    change.scope() == Scope.TORRENT && TorrentIdentity.hash(change.infoHash()) == null)
                    ? store.knownAliases(current.getId()) : Map.of();
            for (Change change : request.changes()) apply(next, change, known);
            boolean changed = !next.getNotDownload().equals(current.getNotDownload())
                    || !next.getEpisodeBans().equals(current.getEpisodeBans())
                    || !next.getTorrentBans().equals(current.getTorrentBans());
            boolean conflict = changed && !current.getRuleRevision().equals(request.ruleRevision());
            var submitted = store.submissions(current.getId());
            if (changed && !conflict) save(store, current, next);
            return new Snapshot(current.getRuleRevision(), current.getNotDownload(), current.getLegacyOffsets(),
                    current.getEpisodeBans(), current.getTorrentBans(), submitted, conflict);
        }
    }

    private static void apply(Ani ani, Change change, Map<String, String> known) {
        if (change.scope() == null || change.action() == null) throw new IllegalArgumentException("缺少操作范围或动作");
        boolean block = change.action() == Action.BAN;
        if (change.scope() == Scope.EPISODE) {
            Double logical = change.logicalEpisode(), filename = change.episode();
            if (logical == null || filename == null || !Double.isFinite(logical) || !Double.isFinite(filename))
                throw new IllegalArgumentException("集号无效");
            if (block) {
                if (!ani.getEpisodeBans().contains(logical)) ani.getEpisodeBans().add(logical);
            } else {
                ani.getEpisodeBans().remove(logical);
                ani.getNotDownload().removeIf(n -> SubscriptionRules.legacyMatch(ani, n, filename, logical));
            }
            return;
        }
        List<String> aliases = change.aliases() == null ? List.of() : change.aliases().stream().distinct().toList();
        String hash = TorrentIdentity.hash(change.infoHash());
        if (hash == null) hash = aliases.stream().map(TorrentIdentity::hash).filter(Objects::nonNull).findFirst().orElse(null);
        if (hash == null) hash = TorrentIdentity.knownHash(aliases, known);
        if ((hash == null && aliases.isEmpty()) || aliases.stream().anyMatch(a -> a == null || a.isBlank()))
            throw new IllegalArgumentException("种子身份无效");
        var bans = ani.getTorrentBans();
        String target = hash;
        if (!block) {
            bans.removeIf(ban -> TorrentIdentity.matches(ban, target, aliases));
        } else if (bans.stream().noneMatch(ban -> TorrentIdentity.matches(ban, target, aliases))) {
            bans.add(new TorrentBan(hash, aliases));
        }
    }

    /** Replacement can add draft bans, never remove the original subscription's rules. */
    public static void replace(Ani current, Ani draft) {
        var episodes = new LinkedHashSet<>(current.getEpisodeBans());
        episodes.addAll(draft.getEpisodeBans());
        var legacy = new LinkedHashSet<>(current.getNotDownload());
        legacy.addAll(draft.getNotDownload());
        var torrents = new LinkedHashSet<>(current.getTorrentBans());
        torrents.addAll(draft.getTorrentBans());
        SubscriptionRules.preserve(current, draft);
        if (episodes.size() == current.getEpisodeBans().size() && legacy.size() == current.getNotDownload().size()
                && torrents.size() == current.getTorrentBans().size()) return;
        draft.setEpisodeBans(new ArrayList<>(episodes)).setNotDownload(new ArrayList<>(legacy))
                .setTorrentBans(new ArrayList<>(torrents)).setRuleRevision(Math.incrementExact(current.getRuleRevision()));
        try {
            DownloadJournal.store().cancelQueuedDownloads(current.getId());
        } catch (SQLException e) {
            throw new IllegalStateException("无法撤销旧下载队列", e);
        }
    }

    /** Bind a provisional entry only after the actual payload has been parsed. */
    static void resolve(Ani current, Item item) throws SQLException {
        String hash = TorrentIdentity.hash(item.getInfoHash());
        if (hash == null) return;
        var aliases = TorrentIdentity.aliases(item);
        List<TorrentBan> bans = new ArrayList<>(current.getTorrentBans());
        for (int i = 0; i < bans.size(); i++) {
            TorrentBan ban = bans.get(i);
            if (TorrentIdentity.hash(ban.infoHash()) != null || Collections.disjoint(ban.aliases(), aliases)) continue;
            Set<String> merged = new LinkedHashSet<>(ban.aliases());
            merged.addAll(aliases);
            bans.set(i, new TorrentBan(hash, List.copyOf(merged)));
        }
        if (!bans.equals(current.getTorrentBans()))
            save(DownloadJournal.store(), current, ObjectUtil.clone(current).setTorrentBans(bans));
    }

    private static void save(StateStore store, Ani current, Ani next) throws SQLException {
        next.setRuleRevision(Math.incrementExact(current.getRuleRevision()));
        SubscriptionRules.initialize(next);
        synchronized (LocalFiles.class) {
            // Invalidate old leases before publishing. A failed JSON write leaves the previous rules
            // intact and normal selection can recreate unsent work.
            store.cancelQueuedDownloads(current.getId());
            List<Ani> subscriptions = new ArrayList<>(AniUtil.ANI_LIST);
            subscriptions.set(subscriptions.indexOf(current), next);
            LocalFiles.live().saveSubscriptions(current.getFormBatch(), subscriptions);
            current.setCompletionCheck(0).setNotDownload(next.getNotDownload()).setEpisodeBans(next.getEpisodeBans())
                    .setTorrentBans(next.getTorrentBans()).setRuleRevision(next.getRuleRevision());
        }
    }
}
