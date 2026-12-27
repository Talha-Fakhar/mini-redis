package miniredis;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Turns raw bytes from a socket into commands.
 *
 * <p>TCP is a stream, so one read can hold half a command or fifty commands. The parser keeps its
 * state between calls: feed it whatever arrived, then call {@link #next()} until it returns null.
 *
 * <p>Strings use ISO-8859-1, which maps every byte to exactly one char. That keeps binary values
 * intact, and Java stores such strings with one byte per character.
 */
final class RespParser {
    static final int MAX_BULK = 64 * 1024 * 1024;
    static final int MAX_ARGS = 1024 * 1024;
    static final int MAX_LINE = 64 * 1024;

    static final class ProtocolException extends Exception {
        private static final long serialVersionUID = 1L;

        ProtocolException(String message) {
            super(message);
        }
    }

    private final boolean allowInline;
    private byte[] buf = new byte[1024];
    private int pos;
    private int end;
    private long consumed;

    // State of a command that has only partly arrived.
    private List<String> args;
    private int argsLeft;
    private int bulkLength = -1;

    RespParser(boolean allowInline) {
        this.allowInline = allowInline;
    }

    void feed(ByteBuffer in) {
        int extra = in.remaining();
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, end - pos);
            end -= pos;
            pos = 0;
        }
        if (end + extra > buf.length) {
            byte[] bigger = new byte[Math.max(buf.length * 2, end + extra)];
            System.arraycopy(buf, 0, bigger, 0, end);
            buf = bigger;
        }
        in.get(buf, end, extra);
        end += extra;
    }

    /** Returns the next complete command, or null if more bytes are needed. */
    String[] next() throws ProtocolException {
        while (true) {
            if (args == null) {
                String line = readLine();
                if (line == null) {
                    return null;
                }
                if (!line.startsWith("*")) {
                    if (!allowInline) {
                        throw new ProtocolException("expected '*'");
                    }
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    return trimmed.split("\\s+");
                }
                int count = parseLength(line, "invalid multibulk length", MAX_ARGS);
                if (count <= 0) {
                    continue;
                }
                args = new ArrayList<>(Math.min(count, 16));
                argsLeft = count;
            }
            while (argsLeft > 0) {
                if (bulkLength < 0) {
                    String line = readLine();
                    if (line == null) {
                        return null;
                    }
                    if (!line.startsWith("$")) {
                        throw new ProtocolException("expected '$'");
                    }
                    bulkLength = parseLength(line, "invalid bulk length", MAX_BULK);
                    if (bulkLength < 0) {
                        throw new ProtocolException("invalid bulk length");
                    }
                }
                if (end - pos < bulkLength + 2) {
                    return null;
                }
                if (buf[pos + bulkLength] != '\r' || buf[pos + bulkLength + 1] != '\n') {
                    throw new ProtocolException("bulk string is not terminated");
                }
                args.add(new String(buf, pos, bulkLength, StandardCharsets.ISO_8859_1));
                advance(bulkLength + 2);
                bulkLength = -1;
                argsLeft--;
            }
            String[] command = args.toArray(new String[0]);
            args = null;
            return command;
        }
    }

    /** Total bytes used by everything parsed so far. The log loader uses it to find the last good command. */
    long consumed() {
        return consumed;
    }

    boolean hasPartialCommand() {
        return args != null || pos < end;
    }

    private String readLine() throws ProtocolException {
        for (int i = pos; i < end; i++) {
            if (buf[i] == '\n') {
                int lineEnd = i > pos && buf[i - 1] == '\r' ? i - 1 : i;
                String line = new String(buf, pos, lineEnd - pos, StandardCharsets.ISO_8859_1);
                advance(i + 1 - pos);
                return line;
            }
        }
        if (end - pos > MAX_LINE) {
            throw new ProtocolException("too big inline request");
        }
        return null;
    }

    private void advance(int bytes) {
        pos += bytes;
        consumed += bytes;
        if (pos == end) {
            pos = 0;
            end = 0;
            if (buf.length > 1024 * 1024) {
                buf = new byte[1024]; // give memory back after one very large value
            }
        }
    }

    private static int parseLength(String line, String error, int max) throws ProtocolException {
        try {
            int n = Integer.parseInt(line, 1, line.length(), 10);
            if (n <= max) {
                return n;
            }
        } catch (NumberFormatException e) {
            // falls through to the same error
        }
        throw new ProtocolException(error);
    }
}
