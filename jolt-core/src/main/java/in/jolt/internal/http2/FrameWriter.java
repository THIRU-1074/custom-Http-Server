package in.jolt.internal.http2;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Writes frames for one connection; every method writes and flushes whole frames under one lock.
 * Waiting to send HEADERS or non-final DATA is interruptible; control and terminal frames are not.
 */
final class FrameWriter {

    private final OutputStream out;
    private final HpackEncoder encoder = new HpackEncoder(Http2.TABLE_SIZE);
    private final ReentrantLock lock = new ReentrantLock(true);
    private final byte[] head = new byte[9];
    private int maxFrame = Http2.FRAME_SIZE;

    FrameWriter(OutputStream out) {
        this.out = new BufferedOutputStream(out, Http2.FRAME_SIZE);
    }

    /** Applies the peer's SETTINGS_HEADER_TABLE_SIZE. */
    void headerTableSize(long size) throws IOException {
        lock();
        try {
            encoder.setMaxTableSize((int) Math.min(size, Http2.TABLE_SIZE));
        } finally {
            lock.unlock();
        }
    }

    void settings(int... kv) throws IOException {
        byte[] p = new byte[kv.length / 2 * 6];
        for (int i = 0, at = 0; i < kv.length; i += 2, at += 6) {
            p[at] = (byte) (kv[i] >>> 8);
            p[at + 1] = (byte) kv[i];
            putInt(p, at + 2, kv[i + 1]);
        }
        frame(Http2.SETTINGS, 0, 0, p, 0, p.length);
    }

    void settingsAck() throws IOException {
        frame(Http2.SETTINGS, Http2.FLAG_ACK, 0, new byte[0], 0, 0);
    }

    void ping(boolean ack, long payload) throws IOException {
        byte[] p = new byte[8];
        putInt(p, 0, (int) (payload >>> 32));
        putInt(p, 4, (int) payload);
        frame(Http2.PING, ack ? Http2.FLAG_ACK : 0, 0, p, 0, 8);
    }

    void goAway(int lastId, int code) throws IOException {
        byte[] p = new byte[8];
        putInt(p, 0, lastId);
        putInt(p, 4, code);
        frame(Http2.GOAWAY, 0, 0, p, 0, 8);
    }

    void rst(int id, int code) throws IOException {
        byte[] p = new byte[4];
        putInt(p, 0, code);
        frame(Http2.RST_STREAM, 0, id, p, 0, 4);
    }

    void windowUpdate(int id, int inc) throws IOException {
        byte[] p = new byte[4];
        putInt(p, 0, inc);
        frame(Http2.WINDOW_UPDATE, 0, id, p, 0, 4);
    }

    /** Encodes {@code fields} and writes HEADERS plus any CONTINUATION frames without a gap. */
    void headers(int id, List<Map.Entry<String, String>> fields, boolean end) throws IOException {
        lock();
        try {
            byte[] block = encoder.encode(fields);
            int n = Math.min(block.length, maxFrame);
            int flags =
                    (end ? Http2.FLAG_END_STREAM : 0)
                            | (n == block.length ? Http2.FLAG_END_HEADERS : 0);
            write(Http2.HEADERS, flags, id, block, 0, n);
            for (int at = n; at < block.length; at += n) {
                n = Math.min(block.length - at, maxFrame);
                write(
                        Http2.CONTINUATION,
                        at + n == block.length ? Http2.FLAG_END_HEADERS : 0,
                        id,
                        block,
                        at,
                        n);
            }
            out.flush();
        } finally {
            lock.unlock();
        }
    }

    /** Writes one DATA frame; {@code len} must fit the peer's frame size and windows. */
    void data(int id, byte[] b, int off, int len, boolean end) throws IOException {
        lock();
        try {
            write(Http2.DATA, end ? Http2.FLAG_END_STREAM : 0, id, b, off, len);
            out.flush();
        } finally {
            lock.unlock();
        }
    }

    /** Ends a stream with an empty DATA frame, even from an interrupted thread. */
    void endStream(int id) throws IOException {
        frame(Http2.DATA, Http2.FLAG_END_STREAM, id, new byte[0], 0, 0);
    }

    /**
     * Writes a control or terminal frame with the interrupt flag cleared and then restored: an
     * interrupted handler must still be able to reset its stream or return window credit.
     */
    private void frame(int type, int flags, int id, byte[] b, int off, int len) throws IOException {
        boolean interrupted = Thread.interrupted();
        lock.lock();
        try {
            write(type, flags, id, b, off, len);
            out.flush();
        } finally {
            lock.unlock();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void write(int type, int flags, int id, byte[] b, int off, int len) throws IOException {
        head[0] = (byte) (len >>> 16);
        head[1] = (byte) (len >>> 8);
        head[2] = (byte) len;
        head[3] = (byte) type;
        head[4] = (byte) flags;
        putInt(head, 5, id & 0x7fffffff);
        out.write(head);
        out.write(b, off, len);
    }

    private void lock() throws IOException {
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted waiting to write");
        }
    }

    private static void putInt(byte[] b, int at, int v) {
        b[at] = (byte) (v >>> 24);
        b[at + 1] = (byte) (v >>> 16);
        b[at + 2] = (byte) (v >>> 8);
        b[at + 3] = (byte) v;
    }
}
