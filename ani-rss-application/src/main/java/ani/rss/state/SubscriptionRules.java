package ani.rss.state;

import ani.rss.entity.Ani;
import ani.rss.entity.Item;
import ani.rss.entity.RssCheck;
import ani.rss.entity.StandbyRss;
import ani.rss.entity.TorrentBan;

import java.nio.charset.StandardCharsets;
import java.util.*;

public final class SubscriptionRules {
    private SubscriptionRules() {}

    public static String stable(String... parts) {
        return UUID.nameUUIDFromBytes(String.join("\0", parts).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static boolean missing(String value) {
        return value == null || value.isBlank();
    }

    public static void initialize(Ani ani) {
        initialize(ani, false);
    }

    public static void initializePreview(Ani draft) {
        initialize(draft, true);
    }

    private static void initialize(Ani ani, boolean preview) {
        if ((!preview && missing(ani.getUrl())) || missing(ani.getTitle()) || ani.getSeason() == null
                || ani.getTitle().matches(".*[/\\\\].*") || Set.of(".", "..").contains(ani.getTitle())) {
            throw new IllegalArgumentException("订阅 url、title 或 season 无效");
        }
        if (missing(ani.getId())) ani.setId(stable(ani.getUrl(), ani.getTitle(), ani.getSeason().toString()));
        if (missing(ani.getSourceId())) ani.setSourceId(stable(ani.getId(), "main"));
        if (ani.getStandbyRssList() == null) ani.setStandbyRssList(new ArrayList<>());
        Set<String> ids = new HashSet<>();
        ids.add(ani.getSourceId());
        for (StandbyRss rss : ani.getStandbyRssList()) {
            if (rss == null || missing(rss.getUrl())) throw new IllegalArgumentException("备源 url 缺失");
            if (missing(rss.getSourceId())) rss.setSourceId(stable(ani.getId(), "standby", rss.getUrl().trim()));
            if (!ids.add(rss.getSourceId())) throw new IllegalArgumentException("来源 ID 冲突，请核对重复备源");
            if (rss.getOffset() == null) rss.setOffset(0);
        }
        if (!preview) {
            Map<String, RssCheck> checks = new HashMap<>(Objects.requireNonNullElse(ani.getRssChecks(), Map.of()));
            checks.keySet().retainAll(ids);
            if (Boolean.FALSE.equals(ani.getEnable())) {
                checks.replaceAll((id, check) -> new RssCheck(check.lastAttempt(), check.lastSuccess(),
                        0, 0, check.completedSlot(), 0, check.error()));
            }
            ani.setRssChecks(Map.copyOf(checks));
        }
        if (ani.getRuleRevision() == null) ani.setRuleRevision(0L);
        if (ani.getRuleRevision() < 0) throw new IllegalArgumentException("ruleRevision 无效");
        if (ani.getNotDownload() == null) ani.setNotDownload(new ArrayList<>());
        for (Double n : ani.getNotDownload()) {
            if (n == null || !Double.isFinite(n)) throw new IllegalArgumentException("notDownload 无效");
        }
        if (ani.getEpisodeBans() == null) ani.setEpisodeBans(new ArrayList<>());
        if (ani.getEpisodeBans().stream().anyMatch(n -> n == null || !Double.isFinite(n)))
            throw new IllegalArgumentException("逻辑集号无效");
        if (ani.getLegacyOffsets() == null || ani.getLegacyOffsets().isEmpty()) {
            Set<Integer> offsets = new LinkedHashSet<>();
            if (Ani.OFFSET_SCOPE_EPISODE.equals(ani.getOffsetScope()) && !Boolean.TRUE.equals(ani.getOva())) {
                offsets.add(Objects.requireNonNullElse(ani.getOffset(), 0));
                for (StandbyRss rss : ani.getStandbyRssList()) offsets.add(rss.getOffset());
            } else offsets.add(0);
            ani.setLegacyOffsets(List.copyOf(offsets));
        }
        List<TorrentBan> bans = new ArrayList<>();
        if (ani.getTorrentBans() != null) {
            for (TorrentBan ban : ani.getTorrentBans()) {
                String hash = missing(ban.infoHash()) ? null : ban.infoHash().trim().toLowerCase(Locale.ROOT);
                List<String> aliases = ban.aliases() == null ? List.of() : ban.aliases().stream().distinct().toList();
                if ((hash == null && aliases.isEmpty()) || aliases.stream().anyMatch(SubscriptionRules::missing)) {
                    throw new IllegalArgumentException("禁种规则缺少身份");
                }
                String normalized = TorrentIdentity.hash(hash);
                if (normalized == null) normalized = aliases.stream().map(TorrentIdentity::hash)
                        .filter(Objects::nonNull).findFirst().orElse(null);
                bans.add(new TorrentBan(normalized == null ? hash : normalized, aliases));
            }
        }
        ani.setTorrentBans(bans);
    }

    /** The caller holds the subscription write lock through persistence. */
    public static void edit(Ani current, Ani incoming) {
        if (!Objects.equals(current.getFormBatch(), incoming.getFormBatch())
                || !Objects.equals(current.getRuleRevision(), incoming.getRuleRevision())
                || incoming.getNotDownload() == null || incoming.getTorrentBans() == null) {
            throw new IllegalArgumentException("订阅规则已更新或表单版本过旧，请刷新后重试");
        }
        // An edit is never an explicit allow operation, even if a client copied the current revision.
        preserve(current, incoming);
    }

    public static void preserve(Ani current, Ani incoming) {
        incoming.setTracking(current.getTracking()).setId(current.getId()).setSourceId(current.getSourceId())
                .setFormBatch(current.getFormBatch())
                .setNotDownload(current.getNotDownload()).setTorrentBans(current.getTorrentBans())
                .setLegacyOffsets(current.getLegacyOffsets()).setEpisodeBans(current.getEpisodeBans())
                .setRuleRevision(current.getRuleRevision());
        initialize(incoming);
    }

    public static double logical(Item item) {
        return item.getSourceEpisode() + item.getOffsetSnapshot();
    }

    public static boolean legacyMatch(Ani ani, double legacy, double filename, double logical) {
        return legacy == filename || ani.getLegacyOffsets().stream().anyMatch(offset -> legacy + offset == logical);
    }

    public static boolean episodeBanned(Ani ani, Item item) {
        double logical = logical(item);
        return ani.getEpisodeBans().contains(logical) || ani.getNotDownload().stream()
                .anyMatch(n -> legacyMatch(ani, n, item.getEpisode(), logical));
    }
}
