package ani.rss.service;

import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.RssCheck;
import ani.rss.entity.StandbyRss;

import java.time.*;
import java.util.*;
import java.util.function.LongSupplier;

public final class RssSchedule {
    private RssSchedule() {}

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public enum Trigger { MANUAL, INTERVAL, SCHEDULE, RETRY }

    /** Capture before queuing. A concurrent check replaces only the entries it actually fetched. */
    public record Request(Ani ani, boolean manual, Map<String, RssCheck> observed) {
        public Request(Ani ani, boolean manual) {
            this(ani, manual, ani.getRssChecks());
        }
    }

    public record Source(String id, StandbyRss backup, Set<Trigger> triggers, long slot, RssCheck previous) {}

    private record Window(long latest, long next) {}

    private static Window window(Ani ani, long now) {
        List<Integer> weeks = ani.getRssScheduleWeeks();
        if (!Boolean.TRUE.equals(ani.getCustomRssScheduleEnable()) || weeks == null || weeks.isEmpty())
            return new Window(0, Long.MAX_VALUE);
        LocalTime time = LocalTime.parse(ani.getRssScheduleTime());
        LocalDate today = Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate();
        long latest = 0, next = Long.MAX_VALUE;
        for (int week : weeks) {
            // UI / Calendar.SUNDAY = 1, java.time.MONDAY = 1.
            int days = Math.floorMod(week - 1 - today.getDayOfWeek().getValue(), 7);
            ZonedDateTime slot = today.plusDays(days).atTime(time).atZone(ZONE);
            if (slot.toInstant().toEpochMilli() <= now) slot = slot.plusWeeks(1);
            next = Math.min(next, slot.toInstant().toEpochMilli());
            latest = Math.max(latest, slot.minusWeeks(1).toInstant().toEpochMilli());
        }
        return new Window(latest, next);
    }

    public static long interval(Config config) {
        return Math.max(1, config.getRssSleepMinutes()) * 60_000L;
    }

    private static RssCheck previous(Ani ani, String id) {
        Map<String, RssCheck> checks = ani.getRssChecks();
        if (checks.containsKey(id)) return checks.get(id);
        // Old subscriptions only have aggregate timestamps. New sources start independently.
        long success = checks.isEmpty() ? Objects.requireNonNullElse(ani.getLastRssCheckTime(), 0L) : 0;
        long slot = checks.isEmpty() ? Objects.requireNonNullElse(ani.getLastRssScheduleTriggerTime(), 0L) : 0;
        return new RssCheck(success, success, 0, 0, slot, 0, null);
    }

    private static long outstanding(Window window, RssCheck check, long now) {
        long slot = window.latest();
        if (slot <= check.completedSlot()) return 0;
        if (slot == check.pendingSlot() || slot > check.lastAttempt() && check.lastAttempt() > 0) return slot;
        // No historical catch-up on first use. Today's slot is due even after an earlier manual check.
        return Instant.ofEpochMilli(slot).atZone(ZONE).toLocalDate()
                .equals(Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate()) ? slot : 0;
    }

    static Map<String, StandbyRss> activeSources(Ani ani, Config config) {
        Map<String, StandbyRss> sources = new LinkedHashMap<>();
        sources.put(ani.getSourceId(), null);
        if (Boolean.TRUE.equals(config.getStandbyRss()))
            for (StandbyRss backup : ani.getStandbyRssList()) sources.put(backup.getSourceId(), backup);
        return sources;
    }

    public static List<Source> due(Request request, Config config, long now) {
        Ani ani = request.ani();
        if (!Boolean.TRUE.equals(ani.getEnable())) return List.of();
        Window window = window(ani, now);
        List<Source> due = new ArrayList<>();
        for (var entry : activeSources(ani, config).entrySet()) {
            String id = entry.getKey();
            RssCheck check = previous(ani, id);
            // Compare immutable entry identities, even two completions in the same millisecond are distinct.
            boolean manual = request.manual() && request.observed().get(id) == ani.getRssChecks().get(id);
            if (!manual && check.nextRetryAt() > now) continue;
            EnumSet<Trigger> triggers = EnumSet.noneOf(Trigger.class);
            if (manual) triggers.add(Trigger.MANUAL);
            if (check.nextRetryAt() > 0 && check.nextRetryAt() <= now) triggers.add(Trigger.RETRY);
            if (check.lastSuccess() == 0 || now >= check.lastSuccess() + interval(config)) triggers.add(Trigger.INTERVAL);
            long slot = outstanding(window, check, now);
            if (slot > 0) triggers.add(Trigger.SCHEDULE);
            if (!triggers.isEmpty()) due.add(new Source(id, entry.getValue(),
                    Set.copyOf(triggers), slot, check));
        }
        return due;
    }

    public static long delay(Ani ani, Config config, long now) {
        if (!Boolean.TRUE.equals(ani.getEnable())) return Long.MAX_VALUE;
        if (ani.getCompletionCheck() > now && Boolean.TRUE.equals(config.getAutoDisabled()))
            return ani.getCompletionCheck() - now;
        Window window = window(ani, now);
        long next = Long.MAX_VALUE;
        for (String id : activeSources(ani, config).keySet()) {
            RssCheck check = previous(ani, id);
            if (check.nextRetryAt() > 0) {
                next = Math.min(next, check.nextRetryAt());
            } else {
                if (outstanding(window, check, now) > 0 || check.lastSuccess() == 0) return 0;
                next = Math.min(next, Math.min(window.next(), check.lastSuccess() + interval(config)));
            }
        }
        return Math.max(0, next - now);
    }

    public static RssCheck finish(Source source, long started, long finished, String error,
                                  Config config, LongSupplier jitter) {
        RssCheck old = source.previous();
        if (error == null) return new RssCheck(started, finished, 0, 0,
                Math.max(source.slot(), old.completedSlot()), 0, null);
        int failures = old.failures() + 1;
        long delay = switch (failures) {
            case 1 -> 60_000L + jitter.getAsLong();
            case 2 -> 300_000L + jitter.getAsLong();
            case 3 -> 900_000L + jitter.getAsLong();
            default -> interval(config);
        };
        return new RssCheck(started, old.lastSuccess(), failures, finished + delay,
                old.completedSlot(), source.slot(), error);
    }
}
