package ani.rss.entity;

import java.io.Serializable;

/** Absolute Unix milliseconds. A pending slot survives midnight and restarts. */
public record RssCheck(long lastAttempt, long lastSuccess, int failures, long nextRetryAt,
                       long completedSlot, long pendingSlot, String error) implements Serializable {}
