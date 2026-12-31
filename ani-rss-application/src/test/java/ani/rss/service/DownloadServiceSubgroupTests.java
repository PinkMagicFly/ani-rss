package ani.rss.service;

import ani.rss.entity.Ani;
import ani.rss.util.other.RssDownloadRuleUtil;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DownloadServiceSubgroupTests {
    @Test
    void discoveredSubgroupKeepsRoundSnapshotAlignedForDeliveryGuard() {
        Ani snapshot = new Ani().setSourceId("source").setStandbyRssList(List.of()).setSeason(1).setOva(false)
                .setCustomRenameTemplateEnable(false).setRuleRevision(1L)
                .setSubgroup("未知字幕组");
        Ani live = new Ani().setSourceId("source").setStandbyRssList(List.of()).setSeason(1).setOva(false)
                .setCustomRenameTemplateEnable(false).setRuleRevision(1L)
                .setSubgroup("未知字幕组");

        assertTrue(DownloadService.applyDiscoveredSubgroup(snapshot, live, "ANi"));

        assertEquals("ANi", live.getSubgroup());
        assertEquals("ANi", snapshot.getSubgroup());
        assertEquals(EpisodePlan.filters(snapshot), EpisodePlan.filters(live));
    }

    @Test
    void discoveredSubgroupDoesNotReplaceAnExistingChoice() {
        Ani snapshot = new Ani().setSourceId("source").setStandbyRssList(List.of()).setSeason(1).setOva(false)
                .setCustomRenameTemplateEnable(false).setRuleRevision(1L)
                .setSubgroup("Primary");
        Ani live = new Ani().setSourceId("source").setStandbyRssList(List.of()).setSeason(1).setOva(false)
                .setCustomRenameTemplateEnable(false).setRuleRevision(1L)
                .setSubgroup("Primary");

        assertFalse(DownloadService.applyDiscoveredSubgroup(snapshot, live, "ANi"));

        assertEquals("Primary", live.getSubgroup());
        assertEquals("Primary", snapshot.getSubgroup());
    }

    @Test
    void emptySubscriptionSubgroupCanBeDiscoveredAndSaved() {
        Ani snapshot = subscription("");
        Ani live = subscription("");

        assertTrue(DownloadService.applyDiscoveredSubgroup(snapshot, live, "ANi"));
        assertEquals("ANi", snapshot.getSubgroup());
        assertEquals("ANi", live.getSubgroup());
    }

    @Test
    void titleInferenceIsUsedForEmptyOrUnknownRssLabel() {
        String title = "[ANi]  啟程的魔王城 - 01 [1080P]";

        assertEquals("ANi", RssDownloadRuleUtil.resolveSubgroup(title, ""));
        assertEquals("ANi", RssDownloadRuleUtil.resolveSubgroup(title, "未知字幕组"));
        assertEquals("ANi", RssDownloadRuleUtil.resolveSubgroup(title, " ANi "));
        assertEquals("未知字幕组", RssDownloadRuleUtil.resolveSubgroup("启程的魔王城 - 01", ""));
    }

    private static Ani subscription(String subgroup) {
        return new Ani().setSourceId("source").setStandbyRssList(List.of()).setSeason(1).setOva(false)
                .setCustomRenameTemplateEnable(false).setRuleRevision(1L).setSubgroup(subgroup);
    }
}
