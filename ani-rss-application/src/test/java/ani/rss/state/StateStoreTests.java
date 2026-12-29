package ani.rss.state;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

import static ani.rss.state.StateStore.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class StateStoreTests {
    @TempDir Path dir;
    StateStore store;
    long episode, candidate, download;

    @BeforeEach
    void create() throws Exception {
        store = new StateStore(dir);
        store.create("batch");
        episode = store.episode("series", 2, "TV", new BigDecimal("12.50"));
        candidate = store.candidate(episode, "main", "a", "ABC", new BigDecimal("39.5"), -27, "BOTH", List.of("x", "y"));
        download = store.enqueue(DOWNLOAD, "first", episode, "v1", candidate, null, null);
    }

    String scalar(String sql) throws SQLException {
        return store.transaction(db -> {
            try (var stmt = db.createStatement(); var rs = stmt.executeQuery(sql)) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        });
    }

    @Test
    void exactNumbersAliasesAndSourceSnapshots() throws Exception {
        assertEquals(episode, store.episode("series", 2, "TV", new BigDecimal("12.5")));
        assertNotEquals(episode, store.episode("series", 2, "TV", new BigDecimal("12")));
        assertNotEquals(episode, store.episode("series", 2, "SP", new BigDecimal("12.5")));
        assertNotEquals(candidate, store.candidate(episode, "mirror", "a", "abc", new BigDecimal("12.5"), 0, "BOTH", List.of("z")));
        store.candidate(episode, "second", "b", null, new BigDecimal("39.5"), -27, "RENAME", List.of());
        store.candidate(episode, "third", "c", null, new BigDecimal("39.5"), -27, "EPISODE", List.of());
        assertEquals("3", scalar("SELECT count(*) FROM alias"));
        assertEquals("2", scalar("SELECT count(*) FROM candidate WHERE info_hash='abc'"));
        assertEquals("39.5/12.5", scalar("SELECT marker_no||'/'||filename_no FROM candidate WHERE scope='RENAME'"));
        assertEquals("12.5/39.5", scalar("SELECT marker_no||'/'||filename_no FROM candidate WHERE scope='EPISODE'"));
        assertThrows(SQLException.class, () -> store.enqueue(DOWNLOAD, "duplicate", episode, "v1", candidate, null, null));
        store.validate("batch", Set.of("series"));
        assertThrows(SQLException.class, () -> store.validate("batch", Set.of()));
    }

    @Test
    void onlyOneOwnerAndUnknownIsNeverReplayed() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Optional<StateStore.Claim>>> jobs = Collections.nCopies(8, () -> store.claim(download, 100, 10));
            int winners = 0;
            for (var result : pool.invokeAll(jobs)) if (result.get().isPresent()) winners++;
            assertEquals(1, winners);
        } finally {
            pool.shutdownNow();
        }
        StateStore restarted = new StateStore(dir);
        assertEquals(1, restarted.recover(110));
        var second = restarted.claim(download, 111, 10).orElseThrow();
        assertEquals(2, second.attempts());
        assertTrue(store.release(second, 200, "TEMPORARY"));
        assertTrue(store.claim(download, 199, 10).isEmpty());
        var third = store.claim(download, 200, 10).orElseThrow();
        assertFalse(store.intent(second, 201));
        assertTrue(store.intent(third, 201));
        assertFalse(store.release(third, 202, "timeout"));
        assertEquals(1, restarted.recover(210));
        assertFalse(store.accepted(third, "qb", 211));
        assertTrue(store.claim(download, 222, 10).isEmpty());
        assertEquals("UNKNOWN", scalar("SELECT status FROM work"));
        assertFalse(store.cancelReady(download, "cancel"));
        assertTrue(store.reconcile(download, "qb", "matched by hash"));
        assertEquals(download, store.acceptedDownload("qb", "series").orElseThrow());
        assertFalse(store.reconcile(download, "qb", "duplicate"));
        assertThrows(SQLException.class, () -> store.enqueue(DOWNLOAD, "another", episode, "v1", candidate, null, null));
    }

    @Test
    void separateReceiptsAndRetentionSurviveReplay() throws Exception {
        var claim = store.claim(download, 0, 30).orElseThrow();
        assertTrue(store.intent(claim, 1));
        assertTrue(store.accepted(claim, "qb", 2));
        long video = store.registerFile(download, "VIDEO", "a/12.mkv", 42, "id1", null, "/downloads/a/12.mkv");
        long sub = store.registerFile(download, "SUB", "a/12.ass", 2, "id2", null, "/downloads/a/12.ass");
        assertThrows(SQLException.class, () -> store.registerFile(download, "SUB", "../a", 2, "id2", null, "/downloads/a"));
        long copy = store.enqueue(COPY, "movie", episode, "v1", null, video, "/cloud");
        store.enqueue(COPY, "subtitle", episode, "v1", null, sub, "/cloud");
        long msg = store.enqueue(MESSAGE, "end", episode, "v1", null, null, null);
        long cleanup = store.enqueue(CLEANUP, "remove", episode, "v1", null, video, null);
        assertTrue(store.claim(cleanup, 2, 30).isEmpty());
        var upload = store.claim(copy, 3, 30).orElseThrow();
        assertTrue(store.intent(upload, 4));
        assertTrue(store.accepted(upload, "copy-id", 5));
        assertFalse(store.completeAccepted(copy, "other-id", "ok", 6, 30L));
        assertTrue(store.completeAccepted(copy, "copy-id", "ok", 6, 30L));
        assertEquals(new StateStore.Evidence("ACCEPTED", "PARTIAL"),
                store.preview("series", 2, "TV").get(new StateStore.PreviewKey(12.5, "abc")));
        assertEquals(copy, store.enqueue(COPY, "movie", episode, "v1", null, video, "/different"));
        assertEquals("/cloud", scalar("SELECT target FROM work WHERE event_id='movie'"));
        assertTrue(store.claim(copy, 7, 30).isEmpty());
        assertTrue(store.claim(cleanup, 29, 30).isEmpty());
        assertTrue(store.claim(cleanup, 30, 30).isPresent());
        var send = store.claim(msg, 31, 30).orElseThrow();
        assertTrue(store.intent(send, 32));
        assertTrue(store.complete(send, "sent", 33, null));
        assertEquals(msg, store.enqueue(MESSAGE, "end", episode, "v1", null, null, null));
        assertTrue(store.claim(msg, 40, 1).isEmpty());
        assertEquals("READY", scalar("SELECT status FROM work WHERE event_id='subtitle'"));
        store.validate("batch", Set.of("series"));
    }
}
