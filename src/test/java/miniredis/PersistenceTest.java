package miniredis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PersistenceTest {
    @TempDir
    Path folder;

    private Path log;
    private final AtomicLong clock = new AtomicLong(1_000_000);

    @BeforeEach
    void setUp() {
        log = folder.resolve("test.aof");
    }

    private interface Work {
        void run(TestClient client) throws Exception;
    }

    private void withServer(Work work) throws Exception {
        try (TestServer server = new TestServer(log, clock); TestClient client = server.connect()) {
            work.run(client);
        }
    }

    private static void fill(TestClient c) throws IOException {
        c.call("SET", "text", "a\r\n\0\u00ff");
        c.call("SET", "timed", "1", "EX", "100");
        c.call("APPEND", "timed", "2");
        for (int i = 0; i < 300; i++) {
            c.call("RPUSH", "list", "item" + i);
            c.call("HSET", "hash", "f" + i, "v" + i);
            c.call("SADD", "set", "s" + i);
            c.call("ZADD", "zset", (i % 7) + ".5", "z" + i);
            c.call("INCR", "counter");
        }
        c.call("LPOP", "list");
        c.call("SEARCH.ADD", "docs", "1", "hello world");
        c.call("SET", "gone", "1");
        c.call("DEL", "gone");
    }

    private static List<Object> read(TestClient c) throws IOException {
        List<Object> all = new ArrayList<>();
        all.add(c.call("DBSIZE"));
        all.add(c.call("GET", "text"));
        all.add(c.call("GET", "timed"));
        all.add(c.call("PTTL", "timed"));
        all.add(c.call("GET", "counter"));
        all.add(c.call("LRANGE", "list", "0", "-1"));
        all.add(c.call("HGETALL", "hash"));
        all.add(c.call("SMEMBERS", "set"));
        all.add(c.call("ZRANGE", "zset", "0", "-1", "WITHSCORES"));
        all.add(c.call("SEARCH.QUERY", "docs", "hello"));
        return all;
    }

    @Test
    void everythingIsBackAfterARestart() throws Exception {
        List<Object> before = new ArrayList<>();
        withServer(c -> {
            fill(c);
            before.addAll(read(c));
        });
        withServer(c -> assertEquals(before, read(c)));
    }

    @Test
    void rewriteMakesTheFileSmallerAndKeepsTheData() throws Exception {
        List<Object> before = new ArrayList<>();
        withServer(c -> {
            fill(c);
            long size = Files.size(log);
            before.addAll(read(c));
            // INCR and the rewrite arrive together: the counter must not be replayed twice.
            c.sendRaw("INCR counter\r\nBGREWRITEAOF\r\nDECR counter\r\n");
            c.read();
            assertEquals("Append only file rewritten", c.read());
            c.read();
            assertTrue(Files.size(log) < size / 2);
        });
        withServer(c -> assertEquals(before, read(c)));
    }

    @Test
    void getDelReturnsTheValueOnceAndStaysDeleted() throws Exception {
        withServer(c -> {
            c.call("SET", "token", "abc", "EX", "100");
            assertEquals("abc", c.call("GETDEL", "token"));
            assertNull(c.call("GETDEL", "token"));
            c.call("RPUSH", "list", "x");
            assertTrue(c.call("GETDEL", "list").toString().startsWith("-WRONGTYPE"));
            assertEquals(1L, c.call("LLEN", "list"));
            c.call("SET", "token", "new");
        });
        withServer(c -> {
            assertEquals("new", c.call("GETDEL", "token"));
            assertEquals(-2L, c.call("TTL", "token"));
        });
        withServer(c -> assertNull(c.call("GET", "token")));
    }

    @Test
    void timePassesWhileTheServerIsOff() throws Exception {
        withServer(c -> c.call("SET", "k", "1", "EX", "10"));
        clock.addAndGet(9_000);
        withServer(c -> assertEquals(1L, c.call("TTL", "k")));
        clock.addAndGet(1_000);
        withServer(c -> assertNull(c.call("GET", "k")));
    }

    /** The key was still alive when APPEND ran, so replaying later must not bring back half of it. */
    @Test
    void replayingAfterTheExpiryDoesNotReviveAKey() throws Exception {
        withServer(c -> {
            c.call("SET", "k", "a", "EX", "10");
            c.call("APPEND", "k", "b");
        });
        clock.addAndGet(20_000);
        withServer(c -> {
            assertNull(c.call("GET", "k"));
            c.call("INCR", "k");
        });
        withServer(c -> {
            assertEquals("1", c.call("GET", "k"));
            assertEquals(-1L, c.call("TTL", "k"));
        });
    }

    /** Cuts the file at every possible byte, as a crash could. Only whole commands may come back. */
    @Test
    void aCutOffFileLosesOnlyTheUnfinishedPart() throws Exception {
        withServer(c -> {
            c.call("SET", "a", "1");
            c.sendRaw("MULTI\r\nSET x 1\r\nSET y 1\r\nEXEC\r\n");
            for (int i = 0; i < 4; i++) {
                c.read();
            }
        });
        byte[] whole = Files.readAllBytes(log);
        for (int length = 0; length <= whole.length; length++) {
            Files.write(log, java.util.Arrays.copyOf(whole, length));
            int cut = length;
            withServer(c -> {
                Object x = c.call("GET", "x");
                assertEquals(x, c.call("GET", "y"), "half a transaction after byte " + cut);
                assertEquals(cut == whole.length ? "1" : null, x);
                c.call("SET", "after", "1");
            });
            withServer(c -> assertEquals("1", c.call("GET", "after"))); // the file is healthy again
        }
    }

    @Test
    void refusesADamagedFileInsteadOfGuessing() throws Exception {
        withServer(c -> c.call("SET", "a", "1"));
        Files.writeString(log, "garbage\r\n", StandardOpenOption.APPEND);
        assertThrows(IOException.class, () -> new TestServer(log, clock));
    }
}
