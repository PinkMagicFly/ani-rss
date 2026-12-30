package ani.rss.state;

import java.util.*;

/** Short reservations only. No thread waits here for another worker or for I/O. */
public final class DeletionGate implements AutoCloseable {
    private static final Map<String,Integer> busy = new HashMap<>();
    private static volatile Set<String> frozen = Set.of();
    private static volatile long generation;
    private static int imports;

    static synchronized void startImport() throws java.io.IOException {
        if (!frozen.isEmpty()) throw new java.io.IOException("正在删除，不能导入");
        imports++;
    }

    static synchronized void finishImport() { imports--; }
    private final String key;

    private DeletionGate(String key) { this.key = key; }

    public static long generation() { return generation; }
    public static boolean blocked(String key) { return key != null && frozen.contains(key); }
    public static Set<String> frozen() { return frozen; }

    public static void check(String key) {
        if (blocked(key)) throw new IllegalStateException("正在删除，禁止修改");
    }

    public static synchronized DeletionGate enter(String key) {
        if (blocked(key)) return null;
        busy.merge(key, 1, Integer::sum);
        return new DeletionGate(key);
    }

    @Override public void close() {
        synchronized (DeletionGate.class) {
            busy.computeIfPresent(key, (k,n) -> n == 1 ? null : n - 1);
        }
    }

    static synchronized void freeze(Collection<String> ids, Collection<String> hashes) {
        Set<String> keys = new HashSet<>(ids);
        keys.addAll(hashes);
        if (imports > 0 || !frozen.isEmpty() || !Collections.disjoint(keys, busy.keySet()))
            throw new IllegalStateException("有任务正在执行，结束后请重新预览");
        frozen = Set.copyOf(keys);
        generation++;
    }

    static synchronized void release() {
        generation++;
        frozen = Set.of();
    }
}
