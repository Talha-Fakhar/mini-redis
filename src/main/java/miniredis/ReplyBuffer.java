package miniredis;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.GatheringByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.Collection;

/** A growing byte buffer that knows how to write RESP2 replies. Also used to encode the log file. */
final class ReplyBuffer {
    private static final int MAX_WRITE = 256 * 1024;
    private static final byte[] CRLF = {'\r', '\n'};

    private byte[] data = new byte[512];
    private int start;
    private int end;

    void ok() {
        simple("OK");
    }

    void simple(String text) {
        line('+', text);
    }

    void error(String message) {
        // A line break inside an error would corrupt the protocol.
        line('-', message.replace('\r', ' ').replace('\n', ' '));
    }

    void integer(long value) {
        line(':', Long.toString(value));
    }

    void bool(boolean value) {
        integer(value ? 1 : 0);
    }

    /** Writes a value, or the null reply when the value is null. */
    void bulk(String value) {
        if (value == null) {
            line('$', "-1");
            return;
        }
        line('$', Integer.toString(value.length()));
        raw(value.getBytes(StandardCharsets.ISO_8859_1));
        raw(CRLF);
    }

    void array(int size) {
        line('*', Integer.toString(size));
    }

    void nullArray() {
        line('*', "-1");
    }

    void bulks(Collection<String> values) {
        array(values.size());
        for (String value : values) {
            bulk(value);
        }
    }

    /** Writes a command the way a client would send it. */
    void command(String... args) {
        array(args.length);
        for (String arg : args) {
            bulk(arg);
        }
    }

    int size() {
        return end - start;
    }

    void clear() {
        start = 0;
        end = 0;
        if (data.length > 1024 * 1024) {
            data = new byte[512];
        }
    }

    /** Sends as much as the channel accepts. Returns true when everything has been sent. */
    boolean writeTo(WritableByteChannel channel) throws IOException {
        while (start < end) {
            int wanted = Math.min(end - start, MAX_WRITE);
            int written = channel.write(ByteBuffer.wrap(data, start, wanted));
            start += written;
            if (written < wanted) {
                return false;
            }
        }
        clear();
        return true;
    }

    @Override
    public String toString() {
        return new String(data, start, end - start, StandardCharsets.ISO_8859_1);
    }

    private void line(char type, String text) {
        ensure(1);
        data[end++] = (byte) type;
        raw(text.getBytes(StandardCharsets.ISO_8859_1));
        raw(CRLF);
    }

    private void raw(byte[] bytes) {
        ensure(bytes.length);
        System.arraycopy(bytes, 0, data, end, bytes.length);
        end += bytes.length;
    }

    private void ensure(int extra) {
        if (end + extra <= data.length) {
            return;
        }
        int size = end - start;
        byte[] target = size + extra <= data.length / 2 ? data : new byte[Math.max(data.length * 2, size + extra)];
        System.arraycopy(data, start, target, 0, size);
        data = target;
        start = 0;
        end = size;
    }
}
