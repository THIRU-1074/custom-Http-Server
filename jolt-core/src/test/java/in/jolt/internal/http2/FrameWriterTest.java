package in.jolt.internal.http2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FrameWriterTest {

    private record Frame(int length, int type, int flags, int stream, byte[] payload) {}

    private final ByteArrayOutputStream wire = new ByteArrayOutputStream();
    private final FrameWriter frames = new FrameWriter(wire);

    private List<Frame> parse() {
        byte[] b = wire.toByteArray();
        List<Frame> out = new ArrayList<>();
        for (int at = 0; at < b.length; ) {
            int length = ((b[at] & 0xff) << 16) | ((b[at + 1] & 0xff) << 8) | (b[at + 2] & 0xff);
            int stream =
                    ((b[at + 5] & 0x7f) << 24)
                            | ((b[at + 6] & 0xff) << 16)
                            | ((b[at + 7] & 0xff) << 8)
                            | (b[at + 8] & 0xff);
            byte[] payload = new byte[length];
            System.arraycopy(b, at + 9, payload, 0, length);
            out.add(new Frame(length, b[at + 3] & 0xff, b[at + 4] & 0xff, stream, payload));
            at += 9 + length;
        }
        return out;
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    @Test
    void largeHeaderBlockSplitsIntoContinuationFrames() throws Exception {
        List<Map.Entry<String, String>> fields =
                List.of(
                        Map.entry(":status", "200"),
                        Map.entry("x-a", "a".repeat(10_000)),
                        Map.entry("x-b", "b".repeat(10_000)),
                        Map.entry("x-c", "c".repeat(10_000)));
        frames.headers(3, fields, true);
        List<Frame> out = parse();
        assertEquals(2, out.size());
        assertEquals(Http2.HEADERS, out.get(0).type());
        assertEquals(Http2.FLAG_END_STREAM, out.get(0).flags());
        assertEquals(Http2.FRAME_SIZE, out.get(0).length());
        assertEquals(Http2.CONTINUATION, out.get(1).type());
        assertEquals(Http2.FLAG_END_HEADERS, out.get(1).flags());
        ByteArrayOutputStream block = new ByteArrayOutputStream();
        for (Frame f : out) {
            assertEquals(3, f.stream());
            block.writeBytes(f.payload());
        }
        assertEquals(fields, new HpackDecoder(4096, 1 << 20).decode(block.toByteArray()));
    }

    @Test
    void smallHeaderBlockIsOneFrame() throws Exception {
        frames.headers(1, List.of(Map.entry(":status", "204")), false);
        List<Frame> out = parse();
        assertEquals(1, out.size());
        assertEquals(Http2.FLAG_END_HEADERS, out.get(0).flags());
        assertEquals("89", hex(out.get(0).payload()));
    }

    @Test
    void controlFramesAreEncodedExactly() throws Exception {
        frames.settings(Http2.SETTINGS_MAX_CONCURRENT_STREAMS, 100);
        frames.settingsAck();
        frames.ping(true, 0x0102030405060708L);
        frames.goAway(7, Http2Exception.ENHANCE_YOUR_CALM);
        frames.rst(5, Http2Exception.CANCEL);
        frames.windowUpdate(0, 1000);
        frames.data(9, new byte[] {1, 2, 3, 4}, 1, 2, true);
        assertEquals(
                "000006040000000000"
                        + "000300000064"
                        + "000000040100000000"
                        + "000008060100000000"
                        + "0102030405060708"
                        + "000008070000000000"
                        + "000000070000000b"
                        + "000004030000000005"
                        + "00000008"
                        + "000004080000000000"
                        + "000003e8"
                        + "000002000100000009"
                        + "0203",
                hex(wire.toByteArray()));
    }

    @Test
    void peerTableSizeIsSignalledInTheNextBlock() throws Exception {
        frames.headerTableSize(0);
        frames.headers(1, List.of(Map.entry(":status", "200")), true);
        byte[] block = parse().get(0).payload();
        assertArrayEquals(new byte[] {0x20, (byte) 0x88}, block);
    }
}
