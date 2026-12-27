package miniredis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class RespParserTest {
    private final RespParser parser = new RespParser(true);

    private void feed(String bytes) {
        parser.feed(ByteBuffer.wrap(bytes.getBytes(StandardCharsets.ISO_8859_1)));
    }

    @Test
    void readsACommandThatArrivesOneByteAtATime() throws Exception {
        String bytes = "*2\r\n$3\r\nGET\r\n$5\r\na\r\nb\0\r\n";
        for (int i = 0; i < bytes.length() - 1; i++) {
            feed(bytes.substring(i, i + 1));
            assertNull(parser.next());
        }
        feed("\n");
        assertArrayEquals(new String[] {"GET", "a\r\nb\0"}, parser.next());
        assertNull(parser.next());
    }

    @Test
    void readsManyCommandsFromOneChunk() throws Exception {
        feed("*1\r\n$4\r\nPING\r\n\r\n  set a   1 \r\n*0\r\n*1\r\n$0\r\n\r\n");
        assertArrayEquals(new String[] {"PING"}, parser.next());
        assertArrayEquals(new String[] {"set", "a", "1"}, parser.next());
        assertArrayEquals(new String[] {""}, parser.next());
        assertNull(parser.next());
    }

    @Test
    void refusesBrokenInput() {
        for (String bad : new String[] {
            "*x\r\n", "*99999999\r\n", "*1\r\n:1\r\n", "*1\r\n$-1\r\n", "*1\r\n$999999999\r\n", "*1\r\n$1\r\nabc\r\n"
        }) {
            RespParser fresh = new RespParser(true);
            fresh.feed(ByteBuffer.wrap(bad.getBytes(StandardCharsets.ISO_8859_1)));
            assertThrows(RespParser.ProtocolException.class, fresh::next, bad);
        }
    }
}
