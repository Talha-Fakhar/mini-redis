package miniredis;

import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Everything the server remembers about one connection. */
final class Client {
    final SocketChannel channel; // null for the internal client that replays the log
    final RespParser parser = new RespParser(true);
    final ReplyBuffer out = new ReplyBuffer();
    SelectionKey selectionKey;

    /** Close the connection once the pending replies have been sent. */
    boolean closing;

    /** Its replies got too large, so the commands that already arrived wait until those are sent. */
    boolean paused;

    /** Commands waiting for EXEC, or null outside a transaction. */
    List<String[]> queued;
    boolean queueFailed;

    final Set<String> watchedKeys = new HashSet<>();
    boolean watchedKeyChanged;

    final Set<String> channels = new LinkedHashSet<>();

    Client(SocketChannel channel) {
        this.channel = channel;
    }

    boolean isSubscribed() {
        return !channels.isEmpty();
    }
}
