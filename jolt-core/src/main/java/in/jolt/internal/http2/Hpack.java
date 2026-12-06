package in.jolt.internal.http2;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** HPACK (RFC 7541) static table, Huffman code, dynamic table and primitive encodings. */
final class Hpack {

    static final int DEFAULT_TABLE_SIZE = 4096;
    static final int ENTRY_OVERHEAD = 32;

    private static final String[][] STATIC = {
        {":authority", ""},
        {":method", "GET"},
        {":method", "POST"},
        {":path", "/"},
        {":path", "/index.html"},
        {":scheme", "http"},
        {":scheme", "https"},
        {":status", "200"},
        {":status", "204"},
        {":status", "206"},
        {":status", "304"},
        {":status", "400"},
        {":status", "404"},
        {":status", "500"},
        {"accept-charset", ""},
        {"accept-encoding", "gzip, deflate"},
        {"accept-language", ""},
        {"accept-ranges", ""},
        {"accept", ""},
        {"access-control-allow-origin", ""},
        {"age", ""},
        {"allow", ""},
        {"authorization", ""},
        {"cache-control", ""},
        {"content-disposition", ""},
        {"content-encoding", ""},
        {"content-language", ""},
        {"content-length", ""},
        {"content-location", ""},
        {"content-range", ""},
        {"content-type", ""},
        {"cookie", ""},
        {"date", ""},
        {"etag", ""},
        {"expect", ""},
        {"expires", ""},
        {"from", ""},
        {"host", ""},
        {"if-match", ""},
        {"if-modified-since", ""},
        {"if-none-match", ""},
        {"if-range", ""},
        {"if-unmodified-since", ""},
        {"last-modified", ""},
        {"link", ""},
        {"location", ""},
        {"max-forwards", ""},
        {"proxy-authenticate", ""},
        {"proxy-authorization", ""},
        {"range", ""},
        {"referer", ""},
        {"refresh", ""},
        {"retry-after", ""},
        {"server", ""},
        {"set-cookie", ""},
        {"strict-transport-security", ""},
        {"transfer-encoding", ""},
        {"user-agent", ""},
        {"vary", ""},
        {"via", ""},
        {"www-authenticate", ""},
    };

    static final int STATIC_LENGTH = STATIC.length;

    private static final Map<String, Integer> STATIC_NAME_INDEX = new HashMap<>();

    static final int[] HUFFMAN_CODES = {
        0x1ff8, 0x7fffd8, 0xfffffe2, 0xfffffe3, 0xfffffe4, 0xfffffe5, 0xfffffe6, 0xfffffe7,
        0xfffffe8, 0xffffea, 0x3ffffffc, 0xfffffe9, 0xfffffea, 0x3ffffffd, 0xfffffeb, 0xfffffec,
        0xfffffed, 0xfffffee, 0xfffffef, 0xffffff0, 0xffffff1, 0xffffff2, 0x3ffffffe, 0xffffff3,
        0xffffff4, 0xffffff5, 0xffffff6, 0xffffff7, 0xffffff8, 0xffffff9, 0xffffffa, 0xffffffb,
        0x14, 0x3f8, 0x3f9, 0xffa, 0x1ff9, 0x15, 0xf8, 0x7fa,
        0x3fa, 0x3fb, 0xf9, 0x7fb, 0xfa, 0x16, 0x17, 0x18,
        0x0, 0x1, 0x2, 0x19, 0x1a, 0x1b, 0x1c, 0x1d,
        0x1e, 0x1f, 0x5c, 0xfb, 0x7ffc, 0x20, 0xffb, 0x3fc,
        0x1ffa, 0x21, 0x5d, 0x5e, 0x5f, 0x60, 0x61, 0x62,
        0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a,
        0x6b, 0x6c, 0x6d, 0x6e, 0x6f, 0x70, 0x71, 0x72,
        0xfc, 0x73, 0xfd, 0x1ffb, 0x7fff0, 0x1ffc, 0x3ffc, 0x22,
        0x7ffd, 0x3, 0x23, 0x4, 0x24, 0x5, 0x25, 0x26,
        0x27, 0x6, 0x74, 0x75, 0x28, 0x29, 0x2a, 0x7,
        0x2b, 0x76, 0x2c, 0x8, 0x9, 0x2d, 0x77, 0x78,
        0x79, 0x7a, 0x7b, 0x7ffe, 0x7fc, 0x3ffd, 0x1ffd, 0xffffffc,
        0xfffe6, 0x3fffd2, 0xfffe7, 0xfffe8, 0x3fffd3, 0x3fffd4, 0x3fffd5, 0x7fffd9,
        0x3fffd6, 0x7fffda, 0x7fffdb, 0x7fffdc, 0x7fffdd, 0x7fffde, 0xffffeb, 0x7fffdf,
        0xffffec, 0xffffed, 0x3fffd7, 0x7fffe0, 0xffffee, 0x7fffe1, 0x7fffe2, 0x7fffe3,
        0x7fffe4, 0x1fffdc, 0x3fffd8, 0x7fffe5, 0x3fffd9, 0x7fffe6, 0x7fffe7, 0xffffef,
        0x3fffda, 0x1fffdd, 0xfffe9, 0x3fffdb, 0x3fffdc, 0x7fffe8, 0x7fffe9, 0x1fffde,
        0x7fffea, 0x3fffdd, 0x3fffde, 0xfffff0, 0x1fffdf, 0x3fffdf, 0x7fffeb, 0x7fffec,
        0x1fffe0, 0x1fffe1, 0x3fffe0, 0x1fffe2, 0x7fffed, 0x3fffe1, 0x7fffee, 0x7fffef,
        0xfffea, 0x3fffe2, 0x3fffe3, 0x3fffe4, 0x7ffff0, 0x3fffe5, 0x3fffe6, 0x7ffff1,
        0x3ffffe0, 0x3ffffe1, 0xfffeb, 0x7fff1, 0x3fffe7, 0x7ffff2, 0x3fffe8, 0x1ffffec,
        0x3ffffe2, 0x3ffffe3, 0x3ffffe4, 0x7ffffde, 0x7ffffdf, 0x3ffffe5, 0xfffff1, 0x1ffffed,
        0x7fff2, 0x1fffe3, 0x3ffffe6, 0x7ffffe0, 0x7ffffe1, 0x3ffffe7, 0x7ffffe2, 0xfffff2,
        0x1fffe4, 0x1fffe5, 0x3ffffe8, 0x3ffffe9, 0xffffffd, 0x7ffffe3, 0x7ffffe4, 0x7ffffe5,
        0xfffec, 0xfffff3, 0xfffed, 0x1fffe6, 0x3fffe9, 0x1fffe7, 0x1fffe8, 0x7ffff3,
        0x3fffea, 0x3fffeb, 0x1ffffee, 0x1ffffef, 0xfffff4, 0xfffff5, 0x3ffffea, 0x7ffff4,
        0x3ffffeb, 0x7ffffe6, 0x3ffffec, 0x3ffffed, 0x7ffffe7, 0x7ffffe8, 0x7ffffe9, 0x7ffffea,
        0x7ffffeb, 0xffffffe, 0x7ffffec, 0x7ffffed, 0x7ffffee, 0x7ffffef, 0x7fffff0, 0x3ffffee,
        0x3fffffff,
    };

    static final byte[] HUFFMAN_LENGTHS = {
        13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28,
        28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28,
        6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6,
        5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10,
        13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
        7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6,
        15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5,
        6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28,
        20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23,
        24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24,
        22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23,
        21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23,
        26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25,
        19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27,
        20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23,
        26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26,
        30,
    };

    static final int EOS = 256;

    /** Binary decode tree: node n has children at 2n and 2n+1; a leaf is stored as ~symbol. */
    private static final int[] TREE = new int[2 * 256];

    static {
        for (int i = STATIC.length; i > 0; i--) {
            STATIC_NAME_INDEX.put(STATIC[i - 1][0], i);
        }
        int nodes = 1;
        for (int sym = 0; sym <= EOS; sym++) {
            int code = HUFFMAN_CODES[sym];
            int node = 0;
            for (int bit = HUFFMAN_LENGTHS[sym] - 1; bit > 0; bit--) {
                int slot = 2 * node + ((code >>> bit) & 1);
                if (TREE[slot] == 0) {
                    TREE[slot] = nodes++;
                }
                node = TREE[slot];
            }
            TREE[2 * node + (code & 1)] = ~sym;
        }
    }

    private Hpack() {}

    static String staticName(int index) {
        return STATIC[index - 1][0];
    }

    static String staticValue(int index) {
        return STATIC[index - 1][1];
    }

    /** Lowest static index whose name matches, or 0. */
    static int staticNameIndex(String name) {
        Integer i = STATIC_NAME_INDEX.get(name);
        return i == null ? 0 : i;
    }

    /** Static index whose name and value both match, or 0. */
    static int staticIndex(String name, String value) {
        for (int i = staticNameIndex(name);
                i > 0 && i <= STATIC.length && STATIC[i - 1][0].equals(name);
                i++) {
            if (STATIC[i - 1][1].equals(value)) {
                return i;
            }
        }
        return 0;
    }

    static int entrySize(String name, String value) {
        return name.length() + value.length() + ENTRY_OVERHEAD;
    }

    static void writeInt(ByteArrayOutputStream out, int flags, int prefixBits, int value) {
        int max = (1 << prefixBits) - 1;
        if (value < max) {
            out.write(flags | value);
            return;
        }
        out.write(flags | max);
        value -= max;
        while (value >= 0x80) {
            out.write((value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    /** Writes a string literal, Huffman-coded when that is not longer than the raw octets. */
    static void writeString(ByteArrayOutputStream out, String s) {
        byte[] raw = s.getBytes(StandardCharsets.ISO_8859_1);
        long bits = 0;
        for (byte b : raw) {
            bits += HUFFMAN_LENGTHS[b & 0xff];
        }
        int huffmanLength = (int) ((bits + 7) >>> 3);
        if (huffmanLength > raw.length) {
            writeInt(out, 0x00, 7, raw.length);
            out.write(raw, 0, raw.length);
            return;
        }
        writeInt(out, 0x80, 7, huffmanLength);
        long acc = 0;
        int pending = 0;
        for (byte b : raw) {
            int sym = b & 0xff;
            acc = (acc << HUFFMAN_LENGTHS[sym]) | HUFFMAN_CODES[sym];
            pending += HUFFMAN_LENGTHS[sym];
            while (pending >= 8) {
                pending -= 8;
                out.write((int) (acc >>> pending));
            }
        }
        if (pending > 0) {
            out.write((int) ((acc << (8 - pending)) | (0xff >>> pending)));
        }
    }

    static String huffmanDecode(byte[] src, int off, int len) throws Http2Exception {
        StringBuilder sb = new StringBuilder(len + (len >>> 1));
        int node = 0;
        int depth = 0;
        boolean ones = true;
        for (int i = off; i < off + len; i++) {
            int octet = src[i] & 0xff;
            for (int bit = 7; bit >= 0; bit--) {
                int b = (octet >>> bit) & 1;
                node = TREE[2 * node + b];
                depth++;
                ones &= b == 1;
                if (node < 0) {
                    int sym = ~node;
                    if (sym == EOS) {
                        throw compression("Huffman string contains EOS");
                    }
                    sb.append((char) sym);
                    node = 0;
                    depth = 0;
                    ones = true;
                }
            }
        }
        if (depth > 7 || !ones) {
            throw compression("Invalid Huffman padding");
        }
        return sb.toString();
    }

    static Http2Exception compression(String message) {
        return new Http2Exception(Http2Exception.COMPRESSION_ERROR, message);
    }

    /** The HPACK dynamic table; index 1 is the newest entry. */
    static final class Table {

        private String[] names = new String[16];
        private String[] values = new String[16];
        private int head;
        private int length;
        private int size;
        private int maxSize;

        Table(int maxSize) {
            this.maxSize = maxSize;
        }

        int length() {
            return length;
        }

        int size() {
            return size;
        }

        int maxSize() {
            return maxSize;
        }

        String name(int index) {
            return names[slot(index)];
        }

        String value(int index) {
            return values[slot(index)];
        }

        /** Dynamic index of an entry matching name and value, or 0. */
        int indexOf(String name, String value) {
            for (int i = 1; i <= length; i++) {
                int s = slot(i);
                if (names[s].equals(name) && values[s].equals(value)) {
                    return i;
                }
            }
            return 0;
        }

        /** Dynamic index of an entry matching name, or 0. */
        int indexOfName(String name) {
            for (int i = 1; i <= length; i++) {
                if (names[slot(i)].equals(name)) {
                    return i;
                }
            }
            return 0;
        }

        void add(String name, String value) {
            int entry = entrySize(name, value);
            if (entry > maxSize) {
                evictTo(0);
                return;
            }
            evictTo(maxSize - entry);
            if (length == names.length) {
                grow();
            }
            names[head] = name;
            values[head] = value;
            head = (head + 1) % names.length;
            length++;
            size += entry;
        }

        void setMaxSize(int maxSize) {
            this.maxSize = maxSize;
            evictTo(maxSize);
        }

        private void evictTo(int target) {
            while (size > target) {
                int s = slot(length);
                size -= entrySize(names[s], values[s]);
                names[s] = null;
                values[s] = null;
                length--;
            }
        }

        private int slot(int index) {
            return Math.floorMod(head - index, names.length);
        }

        private void grow() {
            String[] n = new String[names.length * 2];
            String[] v = new String[names.length * 2];
            for (int i = 0; i < length; i++) {
                n[length - 1 - i] = names[slot(i + 1)];
                v[length - 1 - i] = values[slot(i + 1)];
            }
            names = n;
            values = v;
            head = length;
        }
    }
}
