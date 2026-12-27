package miniredis;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

/** Runs a real server on a free port, with a clock that tests can move forward. */
final class TestServer implements AutoCloseable {
    final AtomicLong clock;
    private final Server server;
    private final Thread thread;

    TestServer(Path log) throws IOException {
        this(log, new AtomicLong(1_000_000));
    }

    TestServer(Path log, AtomicLong clock) throws IOException {
        this.clock = clock;
        server = new Server(new Server.Config("127.0.0.1", 0, log, AppendOnlyFile.Fsync.ALWAYS), clock::get);
        thread = new Thread(() -> {
            try {
                server.run();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        thread.start();
    }

    TestClient connect() throws IOException {
        return new TestClient(server.port());
    }

    @Override
    public void close() throws IOException {
        server.stop();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        server.close();
    }
}
