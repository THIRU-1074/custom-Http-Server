package in.jolt.internal.http2;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Raw HTTP/2 client over a plain socket so tests control every frame. */
final class H2Client implements Closeable {

    static final byte[] PREFACE =
            "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

    /** One frame read from the server; {@code headers} is set for a complete header block. */
    record Frame(
            int type,
            int flags,
            int stream,
            byte[] payload,
            List<Map.Entry<String, String>> headers) {

        int code() {
            int at = type == Http2.GOAWAY ? 4 : 0;
            return ((payload[at] & 0xff) << 24)
                    | ((payload[at + 1] & 0xff) << 16)
                    | ((payload[at + 2] & 0xff) << 8)
                    | (payload[at + 3] & 0xff);
        }

        int lastStream() {
            return ((payload[0] & 0x7f) << 24)
                    | ((payload[1] & 0xff) << 16)
                    | ((payload[2] & 0xff) << 8)
                    | (payload[3] & 0xff);
        }

        boolean has(int flag) {
            return (flags & flag) != 0;
        }
    }

    /**
     * What arrived on one stream: status and headers, body, or the RST_STREAM code (-1 if none).
     */
    record Reply(int status, Map<String, String> headers, byte[] body, int resetCode) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final HpackEncoder encoder = new HpackEncoder(4096);
    private final HpackDecoder decoder = new HpackDecoder(4096, 1 << 20);
    private ByteArrayOutputStream block;
    private final ArrayDeque<Frame> skipped = new ArrayDeque<>();

    H2Client(int port) throws IOException {
        socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(5000);
        in = new DataInputStream(socket.getInputStream());
        out = socket.getOutputStream();
    }

    /** Sends the preface and the given SETTINGS. */
    H2Client connect(int... settings) throws IOException {
        raw(PREFACE);
        settings(settings);
        return this;
    }

    H2Client raw(byte[] b) throws IOException {
        out.write(b);
        out.flush();
        return this;
    }

    H2Client frame(int type, int flags, int stream, byte[] payload) throws IOException {
        return frame(type, flags, stream, payload, payload.length);
    }

    H2Client frame(int type, int flags, int stream, byte[] payload, int length) throws IOException {
        byte[] f = new byte[9 + payload.length];
        f[0] = (byte) (length >>> 16);
        f[1] = (byte) (length >>> 8);
        f[2] = (byte) length;
        f[3] = (byte) type;
        f[4] = (byte) flags;
        putInt(f, 5, stream);
        System.arraycopy(payload, 0, f, 9, payload.length);
        return raw(f);
    }

    H2Client settings(int... kv) throws IOException {
        byte[] p = new byte[kv.length / 2 * 6];
        for (int i = 0, at = 0; i < kv.length; i += 2, at += 6) {
            p[at] = (byte) (kv[i] >>> 8);
            p[at + 1] = (byte) kv[i];
            putInt(p, at + 2, kv[i + 1]);
        }
        return frame(Http2.SETTINGS, 0, 0, p);
    }

    byte[] encode(String... kv) {
        List<Map.Entry<String, String>> fields = new ArrayList<>();
        for (int i = 0; i < kv.length; i += 2) {
            fields.add(Map.entry(kv[i], kv[i + 1]));
        }
        return encoder.encode(fields);
    }

    H2Client headers(int stream, boolean end, String... kv) throws IOException {
        int flags = Http2.FLAG_END_HEADERS | (end ? Http2.FLAG_END_STREAM : 0);
        return frame(Http2.HEADERS, flags, stream, encode(kv));
    }

    H2Client get(int stream, String path) throws IOException {
        return headers(
                stream,
                true,
                ":method",
                "GET",
                ":scheme",
                "http",
                ":path",
                path,
                ":authority",
                "t");
    }

    H2Client data(int stream, byte[] b, boolean end) throws IOException {
        return frame(Http2.DATA, end ? Http2.FLAG_END_STREAM : 0, stream, b);
    }

    H2Client rst(int stream, int code) throws IOException {
        byte[] p = new byte[4];
        putInt(p, 0, code);
        return frame(Http2.RST_STREAM, 0, stream, p);
    }

    H2Client windowUpdate(int stream, int inc) throws IOException {
        byte[] p = new byte[4];
        putInt(p, 0, inc);
        return frame(Http2.WINDOW_UPDATE, 0, stream, p);
    }

    H2Client ping(long data) throws IOException {
        byte[] p = new byte[8];
        putInt(p, 0, (int) (data >>> 32));
        putInt(p, 4, (int) data);
        return frame(Http2.PING, 0, 0, p);
    }

    /** The next frame, or {@code null} once the server closed the connection. */
    Frame read() throws IOException {
        byte[] h = new byte[9];
        try {
            in.readFully(h);
        } catch (EOFException | SocketException e) {
            return null;
        }
        int length = ((h[0] & 0xff) << 16) | ((h[1] & 0xff) << 8) | (h[2] & 0xff);
        int stream =
                ((h[5] & 0x7f) << 24)
                        | ((h[6] & 0xff) << 16)
                        | ((h[7] & 0xff) << 8)
                        | (h[8] & 0xff);
        byte[] p = new byte[length];
        in.readFully(p);
        int type = h[3] & 0xff;
        int flags = h[4] & 0xff;
        List<Map.Entry<String, String>> headers = null;
        if (type == Http2.HEADERS || type == Http2.CONTINUATION) {
            if (type == Http2.HEADERS) {
                block = new ByteArrayOutputStream();
            }
            block.write(p, 0, p.length);
            if ((flags & Http2.FLAG_END_HEADERS) != 0) {
                try {
                    headers = decoder.decode(block.toByteArray());
                } catch (Http2Exception e) {
                    throw new IOException(e);
                }
            }
        }
        return new Frame(type, flags, stream, p, headers);
    }

    /** Reads until a GOAWAY arrives; {@code null} if the connection closed without one. */
    Frame goAway() throws IOException {
        for (Frame f = read(); f != null; f = read()) {
            if (f.type() == Http2.GOAWAY) {
                return f;
            }
        }
        return null;
    }

    /** Reads until RST_STREAM on {@code stream}; {@code null} if the connection ended first. */
    Frame resetOf(int stream) throws IOException {
        for (Frame f = read(); f != null; f = read()) {
            if (f.type() == Http2.RST_STREAM && f.stream() == stream) {
                return f;
            }
        }
        return null;
    }

    /** True when the server closes the connection, with or without a GOAWAY first. */
    boolean closes() throws IOException {
        try {
            H2Client.Frame f;
            do {
                f = read();
            } while (f != null);
            return true;
        } catch (SocketException e) {
            return true;
        }
    }

    /**
     * Collects frames for {@code stream} until END_STREAM or RST_STREAM; frames of other streams
     * are kept for later calls.
     */
    Reply reply(int stream) throws IOException {
        int status = 0;
        Map<String, String> headers = new LinkedHashMap<>();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        Iterator<Frame> earlier = skipped.iterator();
        while (true) {
            Frame f;
            if (earlier != null && earlier.hasNext()) {
                f = earlier.next();
                if (f.stream() != stream) {
                    continue;
                }
                earlier.remove();
            } else {
                earlier = null;
                f = read();
                if (f == null) {
                    break;
                }
                if (f.stream() != stream) {
                    if (f.stream() != 0) {
                        skipped.add(f);
                    }
                    continue;
                }
            }
            if (f.type() == Http2.RST_STREAM) {
                return new Reply(status, headers, body.toByteArray(), f.code());
            }
            if (f.headers() != null) {
                for (Map.Entry<String, String> e : f.headers()) {
                    if (e.getKey().equals(":status")) {
                        status = Integer.parseInt(e.getValue());
                    } else {
                        headers.put(e.getKey(), e.getValue());
                    }
                }
            }
            if (f.type() == Http2.DATA) {
                body.write(f.payload(), 0, f.payload().length);
            }
            if ((f.type() == Http2.DATA || f.type() == Http2.HEADERS)
                    && f.has(Http2.FLAG_END_STREAM)
                    && status >= 200) {
                return new Reply(status, headers, body.toByteArray(), -1);
            }
        }
        throw new EOFException("Connection closed before stream " + stream + " ended");
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }

    static void putInt(byte[] b, int at, int v) {
        b[at] = (byte) (v >>> 24);
        b[at + 1] = (byte) (v >>> 16);
        b[at + 2] = (byte) (v >>> 8);
        b[at + 3] = (byte) v;
    }
}
