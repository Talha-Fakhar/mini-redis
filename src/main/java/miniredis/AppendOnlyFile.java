package miniredis;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Persistence. Every write command is appended to a file, and replaying the file at startup rebuilds
 * the data.
 *
 * <p>There are two steps to being safe. {@code write} hands the bytes to the operating system, which
 * survives a crash of this program. {@code fsync} makes the disk store them, which also survives a power
 * cut but is slow. {@link Fsync} chooses how often to pay for the second step.
 */
final class AppendOnlyFile implements AutoCloseable {
    enum Fsync {
        /** Before every reply. A confirmed write is never lost. */
        ALWAYS,
        /** Once per second, on another thread. A power cut can lose about a second of writes. */
        EVERYSEC,
        /** Whenever the operating system decides. */
        NO
    }

    private static final int CHUNK = 1024 * 1024;
    private static final int ITEMS_PER_COMMAND = 64;

    private final Path path;
    private final Fsync fsync;
    private final ReplyBuffer pending = new ReplyBuffer();
    private final ScheduledExecutorService syncer;

    private volatile FileChannel channel;
    private volatile boolean unsynced;
    private volatile IOException syncFailure;

    /** Replays an existing file into {@code replay}, then opens it for appending. */
    AppendOnlyFile(Path path, Fsync fsync, Consumer<String[]> replay) throws IOException {
        this.path = path;
        this.fsync = fsync;
        if (Files.exists(path)) {
            load(replay);
        }
        channel = open(path);
        if (fsync == Fsync.EVERYSEC) {
            syncer = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "aof-fsync");
                thread.setDaemon(true);
                return thread;
            });
            syncer.scheduleWithFixedDelay(this::syncInBackground, 1, 1, TimeUnit.SECONDS);
        } else {
            syncer = null;
        }
    }

    /** Collects a command in memory. {@link #flush()} writes everything collected with one system call. */
    void append(String... command) {
        pending.command(command);
    }

    /** Called once per event-loop round, before any reply goes out. */
    void flush() throws IOException {
        if (syncFailure != null) {
            throw syncFailure;
        }
        if (pending.size() == 0) {
            return;
        }
        writeFully(pending, channel);
        if (fsync == Fsync.ALWAYS) {
            channel.force(false);
        } else {
            unsynced = true;
        }
    }

    private void syncInBackground() {
        if (!unsynced) {
            return;
        }
        unsynced = false; // before force: a write that lands during it needs another round
        FileChannel current = channel;
        try {
            current.force(false);
        } catch (IOException e) {
            if (current == channel) { // otherwise a rewrite has already replaced and synced the file
                syncFailure = e;
            }
        }
    }

    private void load(Consumer<String[]> replay) throws IOException {
        RespParser parser = new RespParser(false);
        List<String[]> transaction = null;
        long good = 0; // end of the last complete command or transaction
        try (FileChannel in = FileChannel.open(path, StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.allocate(CHUNK);
            while (in.read(buffer) >= 0) {
                parser.feed(buffer.flip());
                buffer.clear();
                for (String[] command = parser.next(); command != null; command = parser.next()) {
                    if (command[0].equals("MULTI")) {
                        transaction = new ArrayList<>();
                    } else if (command[0].equals("EXEC") && transaction != null) {
                        transaction.forEach(replay);
                        transaction = null;
                    } else if (transaction != null) {
                        transaction.add(command);
                    } else {
                        replay.accept(command);
                    }
                    if (transaction == null) {
                        good = parser.consumed();
                    }
                }
            }
        } catch (RespParser.ProtocolException e) {
            throw new IOException(path + " is damaged after byte " + good + ": " + e.getMessage(), e);
        }
        if (transaction != null || parser.hasPartialCommand()) {
            // The program died in the middle of a write. That command was never confirmed, so drop it.
            System.err.println("Dropping an incomplete command at the end of " + path);
            try (FileChannel out = FileChannel.open(path, StandardOpenOption.WRITE)) {
                out.truncate(good);
                out.force(true);
            }
        }
    }

    /**
     * Replaces the log with the shortest one that gives the same data. A counter increased a million
     * times becomes a single SET.
     *
     * <p>The new file is written next to the old one, synced, then renamed over it. A rename is atomic,
     * so a crash leaves either the old file or the new one, never a mix.
     */
    void rewrite(Database db) throws IOException {
        Path temp = path.resolveSibling(path.getFileName() + ".rewrite");
        ReplyBuffer buffer = new ReplyBuffer();
        try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            for (String key : db.keys()) {
                writeKey(key, db, buffer, out);
            }
            writeFully(buffer, out);
            out.force(true);
        }
        Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        syncDirectory();
        FileChannel old = channel;
        channel = open(path);
        pending.clear(); // these changes are already part of the new file
        old.close();
    }

    private static void writeKey(String key, Database db, ReplyBuffer buffer, FileChannel out) throws IOException {
        Object value = db.peek(key); // an expired key keeps its deadline and is removed after loading
        if (value instanceof String text) {
            buffer.command("SET", key, text);
        } else if (value instanceof SearchIndex index) {
            for (Map.Entry<String, String> document : index.documents().entrySet()) {
                buffer.command("SEARCH.ADD", key, document.getKey(), document.getValue());
                flushIfLarge(buffer, out);
            }
        } else {
            // Large collections are split, so no single command gets huge.
            List<String> command = new ArrayList<>();
            for (List<String> item : new Items(value)) {
                if (command.isEmpty()) {
                    command.addAll(List.of(addCommand(value), key));
                }
                command.addAll(item);
                if (command.size() >= ITEMS_PER_COMMAND) {
                    buffer.command(command.toArray(new String[0]));
                    command.clear();
                    flushIfLarge(buffer, out);
                }
            }
            if (!command.isEmpty()) {
                buffer.command(command.toArray(new String[0]));
            }
        }
        Long expiry = db.expiryOf(key);
        if (expiry != null) {
            buffer.command("PEXPIREAT", key, Long.toString(expiry));
        }
        flushIfLarge(buffer, out);
    }

    private static String addCommand(Object value) {
        if (value instanceof SortedSet) {
            return "ZADD";
        } else if (value instanceof Map) {
            return "HSET";
        }
        return value instanceof Set ? "SADD" : "RPUSH";
    }

    /** The arguments that add each item of a list, set, hash or sorted set back. */
    private record Items(Object value) implements Iterable<List<String>> {
        @Override
        public java.util.Iterator<List<String>> iterator() {
            if (value instanceof SortedSet set) {
                return java.util.stream.Stream.iterate(set.at(0), node -> node != null, SkipList.Node::next)
                        .map(node -> List.of(Call.format(node.score), node.member)).iterator();
            } else if (value instanceof Map<?, ?> map) {
                return map.entrySet().stream()
                        .map(entry -> List.of((String) entry.getKey(), (String) entry.getValue())).iterator();
            }
            return ((java.util.Collection<?>) value).stream().map(item -> List.of((String) item)).iterator();
        }
    }

    private static void flushIfLarge(ReplyBuffer buffer, FileChannel out) throws IOException {
        if (buffer.size() >= CHUNK) {
            writeFully(buffer, out);
        }
    }

    private static void writeFully(ReplyBuffer buffer, FileChannel out) throws IOException {
        while (!buffer.writeTo(out)) {
            // a file takes everything unless there is an error, but the API allows partial writes
        }
    }

    private static FileChannel open(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    /** Makes the rename itself survive a power cut. Some systems (Windows) can't open a directory. */
    private void syncDirectory() {
        try (FileChannel directory = FileChannel.open(path.toAbsolutePath().getParent(), StandardOpenOption.READ)) {
            directory.force(true);
        } catch (IOException e) {
            // best effort
        }
    }

    @Override
    public void close() throws IOException {
        if (syncer != null) {
            syncer.shutdown();
        }
        try (FileChannel closing = channel) {
            flush();
            closing.force(true);
        }
    }
}
