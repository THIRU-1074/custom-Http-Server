package in.jolt.internal.http2;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Decodes HPACK header blocks for one connection. Malformed input fails with COMPRESSION_ERROR; an
 * oversized header list fails with {@link Http2Exception#headerListTooLarge()} after a full decode.
 */
public final class HpackDecoder {

    private static final int MAX_CONTINUATION_OCTETS = 5;

    private final Hpack.Table table;
    private final int maxHeaderListSize;
    private int maxTableSizeLimit;
    private byte[] buf;
    private int pos;

    public HpackDecoder(int maxTableSize, int maxHeaderListSize) {
        this.table = new Hpack.Table(maxTableSize);
        this.maxTableSizeLimit = maxTableSize;
        this.maxHeaderListSize = maxHeaderListSize;
    }

    /**
     * Sets the SETTINGS_HEADER_TABLE_SIZE limit once acknowledged; a smaller one must be signalled.
     */
    public void setMaxTableSize(int max) {
        maxTableSizeLimit = max;
    }

    /**
     * Decodes one complete header block. Names are returned as decoded, without case checks. The
     * dynamic table is updated even when the header list turns out too large.
     */
    public List<Map.Entry<String, String>> decode(byte[] block) throws Http2Exception {
        buf = block;
        pos = 0;
        List<Map.Entry<String, String>> headers = new ArrayList<>();
        long listSize = 0;
        boolean blockStart = true;
        while (pos < buf.length) {
            int b = buf[pos] & 0xff;
            if ((b & 0xe0) == 0x20) {
                if (!blockStart) {
                    throw Hpack.compression("Dynamic table size update after a header field");
                }
                int size = readInt(5);
                if (size > maxTableSizeLimit) {
                    throw Hpack.compression("Dynamic table size update above the limit");
                }
                table.setMaxSize(size);
                continue;
            }
            if (blockStart) {
                checkTableSize();
                blockStart = false;
            }
            String name;
            String value;
            if ((b & 0x80) != 0) {
                int index = readInt(7);
                name = name(index);
                value =
                        index <= Hpack.STATIC_LENGTH
                                ? Hpack.staticValue(index)
                                : table.value(index - Hpack.STATIC_LENGTH);
            } else {
                boolean indexed = (b & 0x40) != 0;
                int index = readInt(indexed ? 6 : 4);
                name = index == 0 ? readString() : name(index);
                value = readString();
                if (indexed) {
                    table.add(name, value);
                }
            }
            listSize += Hpack.entrySize(name, value);
            if (listSize <= maxHeaderListSize) {
                headers.add(Map.entry(name, value));
            }
        }
        if (blockStart) {
            checkTableSize();
        }
        buf = null;
        if (listSize > maxHeaderListSize) {
            throw Http2Exception.tooLargeHeaderList(
                    "Header list size " + listSize + " exceeds " + maxHeaderListSize);
        }
        return headers;
    }

    Hpack.Table table() {
        return table;
    }

    private void checkTableSize() throws Http2Exception {
        if (table.maxSize() > maxTableSizeLimit) {
            throw Hpack.compression("Missing dynamic table size update");
        }
    }

    private String name(int index) throws Http2Exception {
        if (index == 0) {
            throw Hpack.compression("Index 0");
        }
        if (index <= Hpack.STATIC_LENGTH) {
            return Hpack.staticName(index);
        }
        if (index - Hpack.STATIC_LENGTH > table.length()) {
            throw Hpack.compression("Index " + index + " out of range");
        }
        return table.name(index - Hpack.STATIC_LENGTH);
    }

    private int readInt(int prefixBits) throws Http2Exception {
        int max = (1 << prefixBits) - 1;
        int value = buf[pos++] & max;
        if (value < max) {
            return value;
        }
        long acc = value;
        for (int shift = 0, n = 1; ; shift += 7, n++) {
            if (pos >= buf.length) {
                throw Hpack.compression("Truncated integer");
            }
            if (n > MAX_CONTINUATION_OCTETS) {
                throw Hpack.compression("Integer too long");
            }
            int b = buf[pos++] & 0xff;
            acc += (long) (b & 0x7f) << shift;
            if (acc > Integer.MAX_VALUE) {
                throw Hpack.compression("Integer overflow");
            }
            if ((b & 0x80) == 0) {
                return (int) acc;
            }
        }
    }

    private String readString() throws Http2Exception {
        if (pos >= buf.length) {
            throw Hpack.compression("Truncated string");
        }
        boolean huffman = (buf[pos] & 0x80) != 0;
        int length = readInt(7);
        if (length > buf.length - pos) {
            throw Hpack.compression("Truncated string");
        }
        String s =
                huffman
                        ? Hpack.huffmanDecode(buf, pos, length)
                        : new String(buf, pos, length, StandardCharsets.ISO_8859_1);
        pos += length;
        return s;
    }
}
