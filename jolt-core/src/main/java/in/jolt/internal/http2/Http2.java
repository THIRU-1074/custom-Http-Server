package in.jolt.internal.http2;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** RFC 9113 constants and the connection preface check. */
public final class Http2 {

    private static final byte[] PREFACE =
            "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

    public static final int PREFACE_LENGTH = PREFACE.length;

    static final int DATA = 0x0;
    static final int HEADERS = 0x1;
    static final int PRIORITY = 0x2;
    static final int RST_STREAM = 0x3;
    static final int SETTINGS = 0x4;
    static final int PUSH_PROMISE = 0x5;
    static final int PING = 0x6;
    static final int GOAWAY = 0x7;
    static final int WINDOW_UPDATE = 0x8;
    static final int CONTINUATION = 0x9;

    static final int FLAG_END_STREAM = 0x1;
    static final int FLAG_ACK = 0x1;
    static final int FLAG_END_HEADERS = 0x4;
    static final int FLAG_PADDED = 0x8;
    static final int FLAG_PRIORITY = 0x20;

    static final int SETTINGS_HEADER_TABLE_SIZE = 0x1;
    static final int SETTINGS_ENABLE_PUSH = 0x2;
    static final int SETTINGS_MAX_CONCURRENT_STREAMS = 0x3;
    static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;
    static final int SETTINGS_MAX_FRAME_SIZE = 0x5;
    static final int SETTINGS_MAX_HEADER_LIST_SIZE = 0x6;

    static final int MAX_STREAMS = 100;
    static final int FRAME_SIZE = 16_384;
    static final int MAX_FRAME_SIZE_LIMIT = 16_777_215;
    static final int DEFAULT_WINDOW = 65_535;
    static final long MAX_WINDOW = Integer.MAX_VALUE;
    static final int TABLE_SIZE = 4096;
    static final int MAX_RESETS_PER_SECOND = 100;
    static final int MAX_UNPRODUCTIVE_PER_SECOND = 200;
    static final int RECENT_RESETS = 256;

    private Http2() {}

    /** Reads the client preface, stopping at the first byte that differs; false on a mismatch. */
    public static boolean readPreface(InputStream in) throws IOException {
        for (byte expected : PREFACE) {
            if (in.read() != (expected & 0xff)) {
                return false;
            }
        }
        return true;
    }
}
