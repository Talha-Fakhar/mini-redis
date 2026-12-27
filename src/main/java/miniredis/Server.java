package miniredis;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * The event loop. One thread serves every client.
 *
 * <p>The selector says which sockets are ready, so the thread never waits for one slow client. Because
 * commands run one after another on that thread, each one is atomic and no data needs a lock.
 *
 * <p>Each round goes: read and run commands, expire old keys, write the log, then send the replies. The
 * log comes before the replies, so a client only hears "OK" once its change has been handed over.
 */
public final class Server implements AutoCloseable {
    /** @param log the append-only file, or null to keep data in memory only */
    public record Config(String host, int port, Path log, AppendOnlyFile.Fsync fsync) {}

    private static final int EXPIRY_INTERVAL_MS = 100;
    private static final int EXPIRED_KEYS_PER_ROUND = 1000;
    private static final int PAUSE_AT_REPLY_SIZE = 1024 * 1024;
    private static final int MAX_SUBSCRIBER_BACKLOG = 32 * 1024 * 1024;

    private final Database db;
    private final CommandTable commands = new CommandTable();
    private final Map<String, Set<Client>> watchers = new HashMap<>();
    private final Map<String, Set<Client>> subscribers = new HashMap<>();
    private final Set<Client> clients = new HashSet<>();
    private final Set<Client> withReplies = new LinkedHashSet<>();
    private final Set<Client> resumed = new LinkedHashSet<>();
    private final ByteBuffer readBuffer = ByteBuffer.allocateDirect(64 * 1024);

    private final Selector selector;
    private final ServerSocketChannel listener;
    private final AppendOnlyFile log;
    private volatile boolean running = true;

    private boolean inTransaction;
    private boolean transactionLogged;

    public Server(Config config) throws IOException {
        this(config, System::currentTimeMillis);
    }

    Server(Config config, LongSupplier clock) throws IOException {
        db = new Database(clock);
        db.onExpired(key -> {
            touch(key);
            propagate("DEL", key);
        });
        listener = ServerSocketChannel.open();
        listener.setOption(StandardSocketOptions.SO_REUSEADDR, true);
        listener.bind(new InetSocketAddress(config.host(), config.port()), 1024);
        log = config.log() == null ? null : openLog(config);
        listener.configureBlocking(false);
        selector = Selector.open();
        listener.register(selector, SelectionKey.OP_ACCEPT);
    }

    private AppendOnlyFile openLog(Config config) throws IOException {
        Client replayer = new Client(null);
        db.setLoading(true);
        AppendOnlyFile file = new AppendOnlyFile(config.log(), config.fsync(), command -> {
            execute(replayer, command);
            if (replayer.out.toString().startsWith("-")) {
                throw new IllegalStateException("The log has a command that fails: " + replayer.out);
            }
            replayer.out.clear();
        });
        db.setLoading(false);
        return file;
    }

    public int port() {
        return listener.socket().getLocalPort();
    }

    // ---------------------------------------------------------------- event loop

    /** Serves clients until {@link #stop()} is called. */
    public void run() throws IOException {
        long nextExpiry = 0;
        while (running) {
            selector.select(EXPIRY_INTERVAL_MS);
            for (Client client : List.copyOf(resumed)) {
                runCommands(client);
            }
            resumed.clear();
            Iterator<SelectionKey> ready = selector.selectedKeys().iterator();
            while (ready.hasNext()) {
                SelectionKey key = ready.next();
                ready.remove();
                if (key.isValid() && key.isAcceptable()) {
                    accept();
                } else {
                    serve((Client) key.attachment());
                }
            }
            long now = System.nanoTime() / 1_000_000;
            if (now >= nextExpiry) {
                // If there may be more to delete, continue in the next round and serve clients in between.
                boolean more = db.removeExpired(EXPIRED_KEYS_PER_ROUND) == EXPIRED_KEYS_PER_ROUND;
                nextExpiry = more ? now : now + EXPIRY_INTERVAL_MS;
                if (more) {
                    selector.wakeup();
                }
            }
            if (log != null) {
                log.flush();
            }
            sendReplies();
        }
    }

    public void stop() {
        running = false;
        selector.wakeup();
    }

    /** Call after {@link #run()} has returned. */
    @Override
    public void close() throws IOException {
        for (Client client : List.copyOf(clients)) {
            disconnect(client);
        }
        listener.close();
        selector.close();
        if (log != null) {
            log.close();
        }
    }

    private void accept() {
        try {
            SocketChannel channel = listener.accept();
            if (channel == null) {
                return;
            }
            channel.configureBlocking(false);
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
            Client client = new Client(channel);
            client.selectionKey = channel.register(selector, SelectionKey.OP_READ, client);
            clients.add(client);
        } catch (IOException e) {
            System.err.println("Could not accept a connection: " + e.getMessage());
        }
    }

    private void serve(Client client) {
        if (!client.selectionKey.isValid()) {
            return; // disconnected earlier in this round
        }
        if (client.selectionKey.isWritable()) {
            withReplies.add(client);
            return;
        }
        try {
            readBuffer.clear();
            if (client.channel.read(readBuffer) < 0) {
                disconnect(client);
                return;
            }
            client.parser.feed(readBuffer.flip());
        } catch (IOException e) {
            disconnect(client);
            return;
        }
        runCommands(client);
    }

    /** Runs every complete command that has arrived. A client may send many without waiting for replies. */
    private void runCommands(Client client) {
        client.paused = false;
        try {
            while (!client.closing) {
                if (client.out.size() > PAUSE_AT_REPLY_SIZE) {
                    client.paused = true;
                    break;
                }
                String[] args = client.parser.next();
                if (args == null) {
                    break;
                }
                execute(client, args);
            }
        } catch (RespParser.ProtocolException e) {
            client.out.error("ERR Protocol error: " + e.getMessage());
            client.closing = true;
        }
        withReplies.add(client);
    }

    private void sendReplies() {
        for (Client client : List.copyOf(withReplies)) {
            try {
                if (client.out.writeTo(client.channel)) {
                    if (client.closing) {
                        disconnect(client);
                    } else if (client.paused) {
                        client.selectionKey.interestOps(0);
                        resumed.add(client);
                        selector.wakeup();
                    } else {
                        client.selectionKey.interestOps(SelectionKey.OP_READ);
                    }
                } else {
                    // The client reads slowly. Take no new commands from it until it catches up, so its
                    // replies can't fill our memory.
                    client.selectionKey.interestOps(SelectionKey.OP_WRITE);
                }
            } catch (IOException e) {
                disconnect(client);
            }
        }
        withReplies.clear();
    }

    private void disconnect(Client client) {
        unwatch(client);
        for (String channel : List.copyOf(client.channels)) {
            unsubscribe(client, channel);
        }
        clients.remove(client);
        withReplies.remove(client);
        resumed.remove(client);
        client.selectionKey.cancel();
        try {
            client.channel.close();
        } catch (IOException e) {
            // it is gone either way
        }
    }

    // ---------------------------------------------------------------- running commands

    private void execute(Client client, String[] args) {
        try {
            // A web page can make a browser send requests to localhost. Refuse anything that looks like HTTP.
            if (args[0].equalsIgnoreCase("POST") || args[0].equalsIgnoreCase("HOST:")) {
                client.closing = true;
                return;
            }
            CommandTable.Command command = commands.find(args);
            if (client.isSubscribed() && !Set.of("SUBSCRIBE", "UNSUBSCRIBE", "PING", "QUIT").contains(command.name())) {
                throw new CommandException("ERR Can't execute '" + command.name().toLowerCase(Locale.ROOT)
                        + "': only (UN)SUBSCRIBE / PING / QUIT are allowed in this context");
            }
            if (client.queued != null && !Set.of("MULTI", "EXEC", "DISCARD", "WATCH").contains(command.name())) {
                if (!command.allowedInMulti()) {
                    throw new CommandException("ERR Command not allowed inside a transaction");
                }
                client.queued.add(args);
                client.out.simple("QUEUED");
                return;
            }
            command.handler().run(new Call(args, client, this));
        } catch (CommandException e) {
            client.out.error(e.getMessage());
            // MULTI and WATCH inside a transaction are refused without spoiling it, like in Redis.
            if (client.queued != null && !Set.of("MULTI", "WATCH").contains(args[0].toUpperCase(Locale.ROOT))) {
                client.queueFailed = true;
            }
        }
    }

    void runTransaction(Client client, List<String[]> queued) {
        inTransaction = true;
        transactionLogged = false;
        for (String[] args : queued) {
            execute(client, args);
        }
        if (transactionLogged) {
            log.append("EXEC");
        }
        inTransaction = false;
    }

    /**
     * Adds a write command to the log. The writes of a transaction are wrapped in MULTI and EXEC, so after
     * a crash it is either replayed completely or not at all.
     */
    void propagate(String... command) {
        if (log == null || db.isLoading()) {
            return;
        }
        if (inTransaction && !transactionLogged) {
            log.append("MULTI");
            transactionLogged = true;
        }
        log.append(command);
    }

    // ---------------------------------------------------------------- WATCH

    void watch(Client client, String key) {
        db.get(key); // deletes it now if it has expired, so only later changes count
        client.watchedKeys.add(key);
        watchers.computeIfAbsent(key, k -> new HashSet<>()).add(client);
    }

    void unwatch(Client client) {
        for (String key : client.watchedKeys) {
            removeFrom(watchers, key, client);
        }
        client.watchedKeys.clear();
        client.watchedKeyChanged = false;
    }

    /** Tells everyone who watches this key that it changed, so their next EXEC does nothing. */
    void touch(String key) {
        for (Client watcher : watchers.getOrDefault(key, Set.of())) {
            watcher.watchedKeyChanged = true;
        }
    }

    boolean anyWatchedKeyExpired(Client client) {
        return client.watchedKeys.stream().anyMatch(db::isExpired);
    }

    // ---------------------------------------------------------------- publish / subscribe

    void subscribe(Client client, String channel) {
        client.channels.add(channel);
        subscribers.computeIfAbsent(channel, c -> new LinkedHashSet<>()).add(client);
    }

    void unsubscribe(Client client, String channel) {
        client.channels.remove(channel);
        removeFrom(subscribers, channel, client);
    }

    int publish(String channel, String message) {
        Set<Client> receivers = subscribers.getOrDefault(channel, Set.of());
        for (Client receiver : receivers) {
            receiver.out.bulks(List.of("message", channel, message));
            if (receiver.out.size() > MAX_SUBSCRIBER_BACKLOG) {
                receiver.out.clear(); // it can't keep up: drop it instead of running out of memory
                receiver.closing = true;
            }
            withReplies.add(receiver);
        }
        return receivers.size();
    }

    private static void removeFrom(Map<String, Set<Client>> map, String key, Client client) {
        Set<Client> members = map.get(key);
        if (members != null && members.remove(client) && members.isEmpty()) {
            map.remove(key);
        }
    }

    // ---------------------------------------------------------------- used by commands

    Database db() {
        return db;
    }

    boolean hasLog() {
        return log != null;
    }

    void rewriteLog() {
        if (log == null) {
            throw new CommandException("ERR the append only file is off");
        }
        try {
            log.rewrite(db);
        } catch (IOException e) {
            throw new CommandException("ERR could not rewrite the append only file: " + e.getMessage());
        }
    }

    String info() {
        Runtime runtime = Runtime.getRuntime();
        return "server:mini-redis\r\nconnected_clients:" + clients.size()
                + "\r\nkeys:" + db.size()
                + "\r\nused_memory:" + (runtime.totalMemory() - runtime.freeMemory())
                + "\r\naof_enabled:" + (hasLog() ? 1 : 0) + "\r\n";
    }
}
