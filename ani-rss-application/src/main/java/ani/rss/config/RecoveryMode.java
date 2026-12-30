package ani.rss.config;

import java.io.IOException;
import java.nio.file.*;
import java.util.Set;

/** Kept outside the imported batch. Only a restart can change the scheduling policy. */
public enum RecoveryMode {
    BOOTING, LOCAL, DELIVERY, MANUAL, NORMAL;

    private static volatile RecoveryMode current = BOOTING;
    private static final Set<String> READS = Set.of("login", "config", "listAni", "deliveryTasks",
            "recoveryMode", "episodeProgress", "recoveryFiles", "recoveryHistory");

    public static RecoveryMode current() { return current; }

    public static RecoveryMode read(Path root) throws IOException {
        Path file = root.resolve("recovery.mode");
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return NORMAL;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("恢复模式文件无效");
        return switch (Files.readString(file).strip()) {
            case "LOCAL" -> LOCAL;
            case "DELIVERY" -> DELIVERY;
            case "MANUAL" -> MANUAL;
            case "NORMAL" -> NORMAL;
            default -> throw new IOException("恢复模式无效，停止启动");
        };
    }

    static void setCurrent(RecoveryMode mode) { current = mode; }

    public boolean allows(String method) {
        return this == NORMAL || this != BOOTING && READS.contains(method)
                || this == MANUAL && Set.of("previewAni", "refreshAni", "episodeAction", "recoveryDecision").contains(method);
    }
}
