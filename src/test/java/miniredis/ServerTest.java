package miniredis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ServerTest {
    private TestServer server;
    private TestClient a;
    private TestClient b;

    @BeforeEach
    void start() throws IOException {
        server = new TestServer(null);
        a = server.connect();
        b = server.connect();
    }

    @AfterEach
    void stop() throws IOException {
        a.close();
        b.close();
        server.close();
    }

    @Test
    void keysExpireWhenReadAndInTheBackground() throws Exception {
        a.call("SET", "read", "1", "PX", "100");
        a.call("SET", "background", "1", "EX", "1");
        a.call("SET", "forever", "1");
        assertEquals(100L, a.call("PTTL", "read"));
        assertEquals(-1L, a.call("TTL", "forever"));
        server.clock.addAndGet(100);
        assertNull(a.call("GET", "read"));
        assertEquals(-2L, a.call("TTL", "read"));
        assertEquals("1", a.call("GET", "background"));

        server.clock.addAndGet(900);
        for (int i = 0; i < 100 && !a.call("DBSIZE").equals(1L); i++) {
            Thread.sleep(20); // DBSIZE never deletes, so only the background pass can get us to 1
        }
        assertEquals(1L, a.call("DBSIZE"));
    }

    @Test
    void aPlainSetRemovesTheExpiryAndKeepTtlKeepsIt() throws Exception {
        a.call("SET", "k", "1", "EX", "10");
        a.call("SET", "k", "2", "KEEPTTL");
        assertEquals(10L, a.call("TTL", "k"));
        a.call("SET", "k", "3");
        assertEquals(-1L, a.call("TTL", "k"));
    }

    @Test
    void transactionRunsAllCommandsTogether() throws Exception {
        assertEquals("OK", a.call("MULTI"));
        assertEquals("QUEUED", a.call("INCR", "n"));
        assertEquals("QUEUED", a.call("LPUSH", "n", "x")); // wrong type, only noticed when it runs
        assertEquals("QUEUED", a.call("INCR", "n"));
        assertNull(b.call("GET", "n"));
        List<?> replies = (List<?>) a.call("EXEC");
        assertEquals(1L, replies.get(0));
        assertTrue(replies.get(1).toString().startsWith("-WRONGTYPE"));
        assertEquals(2L, replies.get(2));
    }

    @Test
    void transactionWithAnUnknownCommandIsRefused() throws Exception {
        a.call("MULTI");
        a.call("SET", "k", "1");
        a.call("NOPE");
        assertTrue(a.call("EXEC").toString().startsWith("-EXECABORT"));
        assertNull(a.call("GET", "k"));
    }

    @Test
    void watchStopsATransactionWhenSomeoneElseChangesTheKey() throws Exception {
        a.call("SET", "stock", "1");
        a.call("WATCH", "stock");
        b.call("DECR", "stock");
        a.call("MULTI");
        a.call("DECR", "stock");
        assertNull(a.call("EXEC"));
        assertEquals("0", a.call("GET", "stock"));

        a.call("MULTI"); // the watch is gone after EXEC
        a.call("INCR", "stock");
        assertEquals(List.of(1L), a.call("EXEC"));
    }

    @Test
    void watchNoticesExpiry() throws Exception {
        a.call("SET", "k", "1", "PX", "50");
        a.call("WATCH", "k");
        server.clock.addAndGet(50);
        a.call("MULTI");
        a.call("SET", "k", "2");
        assertNull(a.call("EXEC"));
    }

    @Test
    void publishReachesSubscribersOnly() throws Exception {
        assertEquals(List.of("subscribe", "news", 1L), a.call("SUBSCRIBE", "news"));
        assertEquals(1L, b.call("PUBLISH", "news", "hello"));
        assertEquals(0L, b.call("PUBLISH", "other", "hello"));
        assertEquals(List.of("message", "news", "hello"), a.read());
        assertTrue(a.call("GET", "k").toString().startsWith("-ERR"));
        assertEquals(List.of("unsubscribe", "news", 0L), a.call("UNSUBSCRIBE"));
        assertNull(a.call("GET", "k"));
        a.call("SUBSCRIBE", "news");
        a.close();
        for (int i = 0; i < 100 && !b.call("PUBLISH", "news", "x").equals(0L); i++) {
            Thread.sleep(20);
        }
        assertEquals(0L, b.call("PUBLISH", "news", "x"));
    }

    /** 200 replies of 1 MB, asked for in one go, by a client that only starts reading afterwards. */
    @Test
    void aSlowReaderGetsEverythingAndBlocksNobody() throws Exception {
        String big = "x".repeat(1024 * 1024);
        a.call("SET", "big", big);
        for (int i = 0; i < 200; i++) {
            a.send("GET", "big");
        }
        a.send("ECHO", "end");
        assertEquals("PONG", b.call("PING"));
        for (int i = 0; i < 200; i++) {
            assertEquals(big, a.read());
        }
        assertEquals("end", a.read());
        assertEquals("PONG", a.call("PING"));
    }

    @Test
    void manyClientsCanIncrementTheSameCounter() throws Exception {
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 20; t++) {
            Thread thread = new Thread(() -> {
                try (TestClient client = server.connect()) {
                    for (int i = 0; i < 500; i++) {
                        client.call("INCR", "n");
                    }
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals("10000", a.call("GET", "n"));
    }

    @Test
    void brokenInputAndHttpCloseTheConnection() throws Exception {
        a.sendRaw("*1\r\n$abc\r\n");
        assertTrue(a.read().toString().startsWith("-ERR Protocol error"));
        assertTrue(a.isClosedByServer());
        b.sendRaw("POST / HTTP/1.1\r\nHost: localhost\r\n\r\nFLUSHALL\r\n");
        assertTrue(b.isClosedByServer());
    }

    @Test
    void searchWorksOverTheNetwork() throws Exception {
        a.call("SEARCH.ADD", "jobs", "1", "Java backend developer in Toulouse");
        a.call("SEARCH.ADD", "jobs", "2", "React developer");
        List<?> found = (List<?>) a.call("SEARCH.QUERY", "jobs", "java developer", "LIMIT", "5");
        assertEquals("1", found.get(0));
        assertEquals("2", found.get(2));
        assertEquals("searchindex", a.call("TYPE", "jobs"));
        assertTrue(a.call("GET", "jobs").toString().startsWith("-WRONGTYPE"));
        assertEquals(1L, a.call("DEL", "jobs"));
        assertEquals(List.of(), a.call("SEARCH.QUERY", "jobs", "java"));
    }
}
