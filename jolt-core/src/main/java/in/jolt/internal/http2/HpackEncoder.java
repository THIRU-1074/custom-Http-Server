package in.jolt.internal.http2;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Encodes HPACK header blocks for one connection. Names must already be lowercase. Credentials and
 * cookies are sent as never-indexed literals; the dynamic table never grows past the constructor
 * size.
 */
public final class HpackEncoder {

    private static final Set<String> SENSITIVE =
            Set.of("authorization", "cookie", "set-cookie", "proxy-authorization");

    private final int capacity;
    private final Hpack.Table table;
    private int pendingMinSize = -1;

    public HpackEncoder(int maxTableSize) {
        this.capacity = maxTableSize;
        this.table = new Hpack.Table(Math.min(maxTableSize, Hpack.DEFAULT_TABLE_SIZE));
        if (table.maxSize() != Hpack.DEFAULT_TABLE_SIZE) {
            pendingMinSize = table.maxSize();
        }
    }

    /** Applies the peer's SETTINGS_HEADER_TABLE_SIZE; the next block starts with a size update. */
    public void setMaxTableSize(int max) {
        int size = Math.min(max, capacity);
        if (size == table.maxSize() && pendingMinSize < 0) {
            return;
        }
        pendingMinSize = pendingMinSize < 0 ? size : Math.min(pendingMinSize, size);
        table.setMaxSize(size);
    }

    public byte[] encode(List<Map.Entry<String, String>> headers) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (pendingMinSize >= 0) {
            if (pendingMinSize < table.maxSize()) {
                Hpack.writeInt(out, 0x20, 5, pendingMinSize);
            }
            Hpack.writeInt(out, 0x20, 5, table.maxSize());
            pendingMinSize = -1;
        }
        for (Map.Entry<String, String> h : headers) {
            encodeField(out, h.getKey(), h.getValue());
        }
        return out.toByteArray();
    }

    Hpack.Table table() {
        return table;
    }

    private void encodeField(ByteArrayOutputStream out, String name, String value) {
        boolean sensitive = SENSITIVE.contains(name);
        if (!sensitive) {
            int index = Hpack.staticIndex(name, value);
            if (index == 0) {
                int dynamic = table.indexOf(name, value);
                index = dynamic == 0 ? 0 : Hpack.STATIC_LENGTH + dynamic;
            }
            if (index != 0) {
                Hpack.writeInt(out, 0x80, 7, index);
                return;
            }
        }
        int nameIndex = Hpack.staticNameIndex(name);
        if (nameIndex == 0) {
            int dynamic = table.indexOfName(name);
            nameIndex = dynamic == 0 ? 0 : Hpack.STATIC_LENGTH + dynamic;
        }
        if (sensitive) {
            Hpack.writeInt(out, 0x10, 4, nameIndex);
        } else if (Hpack.entrySize(name, value) <= table.maxSize()) {
            Hpack.writeInt(out, 0x40, 6, nameIndex);
            table.add(name, value);
        } else {
            Hpack.writeInt(out, 0x00, 4, nameIndex);
        }
        if (nameIndex == 0) {
            Hpack.writeString(out, name);
        }
        Hpack.writeString(out, value);
    }
}
