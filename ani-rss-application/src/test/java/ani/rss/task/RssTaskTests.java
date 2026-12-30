package ani.rss.task;

import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.RssCheck;
import ani.rss.service.RssSchedule;
import ani.rss.service.RssSchedule.Request;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ani.rss.service.RssSchedule.Trigger.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class RssTaskTests {
    private final Config config = ConfigUtil.defaults().setStandbyRss(false);
    private final Ani ani = AniUtil.createAni().setSourceId("main").setCustomRssScheduleEnable(true)
            .setRssScheduleWeeks(List.of(1)).setRssScheduleTime("23:32");
    private final long slot = OffsetDateTime.parse("2026-04-05T23:32+08:00").toInstant().toEpochMilli();

    private RssSchedule.Source due(long now, boolean manual) {
        return RssSchedule.due(new Request(ani, manual), config, now).get(0);
    }

    private void finish(long now, boolean manual, String error) {
        RssCheck result = RssSchedule.finish(due(now, manual), now, now, error, config, () -> 0);
        ani.setRssChecks(Map.of("main", result));
    }

    @Test
    void manualBeforeSlotAndManualExactlyAtSlot() {
        assertEquals(30, config.getRssSleepMinutes());
        ani.setLastRssCheckTime(slot - 120_000);
        assertEquals(Set.of(MANUAL), due(slot - 60_000, true).triggers());
        finish(slot - 60_000, true, null);
        assertEquals(0, ani.getRssChecks().get("main").completedSlot());
        assertEquals(60_000, RssSchedule.delay(ani, config, slot - 60_000));
        assertEquals(Set.of(MANUAL, SCHEDULE), due(slot, true).triggers());
        finish(slot, true, null);
        assertTrue(RssSchedule.due(new Request(ani, false), config, slot + 30_000).isEmpty());
        assertEquals(slot, ani.getRssChecks().get("main").completedSlot());
    }

    @Test
    void oneFetchForScheduleAndIntervalEvenWhenSeveralWeeksWereMissed() {
        ani.setLastRssCheckTime(slot - 1_800_000);
        assertEquals(Set.of(INTERVAL, SCHEDULE), due(slot, false).triggers());
        long afterRestart = slot + 21 * 86_400_000L + 3_600_000;
        assertEquals(afterRestart - 3_600_000, due(afterRestart, false).slot());
        finish(afterRestart, false, null);
        assertEquals(1_800_000, RssSchedule.delay(ani, config, afterRestart));
    }

    @Test
    void retriesCrossMidnightAndReturnToConfiguredInterval() {
        config.setRssSleepMinutes(40);
        ani.setRssScheduleTime("23:59").setLastRssCheckTime(slot);
        long now = slot + 27 * 60_000;
        long pending = now;
        for (int minutes : List.of(1, 5, 15, 40, 40)) {
            finish(now, false, "HTTP 502");
            long next = now + minutes * 60_000L;
            var state = ani.getRssChecks().get("main");
            assertEquals(slot, state.lastSuccess());
            assertEquals(pending, state.pendingSlot());
            assertEquals(next, state.nextRetryAt());
            assertEquals(next - now, RssSchedule.delay(ani, config, now));
            assertTrue(RssSchedule.due(new Request(ani, false), config, next - 1).isEmpty());
            assertTrue(due(next, false).triggers().contains(RETRY));
            now = next;
        }
        finish(now, false, null);
        assertEquals(new RssCheck(now, now, 0, 0, pending, 0, null), ani.getRssChecks().get("main"));
    }

    @Test
    void sundayIsOneAndMondayIsTwoInShanghai() {
        ani.setRssScheduleWeeks(List.of(2)).setRssScheduleTime("00:01").setLastRssCheckTime(slot);
        assertEquals(29 * 60_000L, RssSchedule.delay(ani, config, slot));
        assertEquals(Set.of(SCHEDULE), due(slot + 29 * 60_000L, false).triggers());
    }

    @Test
    void loopWakesForJitteredRetryAndIgnoresDisabledSubscription() {
        List<Ani> previous = List.copyOf(AniUtil.ANI_LIST);
        try {
            AniUtil.ANI_LIST.clear();
            AniUtil.ANI_LIST.add(ani);
            ani.setRssChecks(Map.of("main", RssSchedule.finish(due(slot, false), slot, slot,
                    "NETWORK", config, () -> 1200)));
            assertEquals(31_200, RssTask.getLoopSleepMillis(config, slot + 30_000));
            ani.setEnable(false);
            assertEquals(1_800_000, RssTask.getLoopSleepMillis(config, slot + 30_000));
            assertTrue(RssSchedule.due(new Request(ani, true), config, slot + 120_000).isEmpty());
        } finally {
            AniUtil.ANI_LIST.clear();
            AniUtil.ANI_LIST.addAll(previous);
        }
    }
}
