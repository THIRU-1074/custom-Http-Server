package in.jolt.internal.http2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HpackTest {

    private static final String DATE_21 = "Mon, 21 Oct 2013 20:13:21 GMT";
    private static final String DATE_22 = "Mon, 21 Oct 2013 20:13:22 GMT";
    private static final String COOKIE = "foo=ASDJKHQKBZXOQWEOPIUAXQWEOIU; max-age=3600; version=1";

    private static byte[] hex(String s) {
        return HexFormat.of().parseHex(s.replace(" ", ""));
    }

    private static List<Map.Entry<String, String>> headers(String... kv) {
        List<Map.Entry<String, String>> list = new ArrayList<>();
        for (int i = 0; i < kv.length; i += 2) {
            list.add(Map.entry(kv[i], kv[i + 1]));
        }
        return list;
    }

    private static void assertTable(Hpack.Table table, int size, String... kv) {
        assertEquals(kv.length / 2, table.length());
        for (int i = 0; i < kv.length; i += 2) {
            assertEquals(kv[i], table.name(i / 2 + 1));
            assertEquals(kv[i + 1], table.value(i / 2 + 1));
        }
        assertEquals(size, table.size());
    }

    private static Http2Exception compressionError(HpackDecoder decoder, byte[] block) {
        Http2Exception e = assertThrows(Http2Exception.class, () -> decoder.decode(block));
        assertEquals(Http2Exception.COMPRESSION_ERROR, e.errorCode(), e.getMessage());
        assertFalse(e.headerListTooLarge());
        return e;
    }

    private static Http2Exception compressionError(byte[] block) {
        return compressionError(new HpackDecoder(4096, 1 << 16), block);
    }

    @Test
    void huffmanTableIsCanonicalAndComplete() {
        long kraft = 0;
        for (int sym = 0; sym <= Hpack.EOS; sym++) {
            kraft += 1L << (30 - Hpack.HUFFMAN_LENGTHS[sym]);
            assertTrue(Hpack.HUFFMAN_CODES[sym] < 1L << Hpack.HUFFMAN_LENGTHS[sym]);
        }
        assertEquals(1L << 30, kraft);
    }

    @Test
    void integerRepresentationC1() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Hpack.writeInt(out, 0, 5, 10);
        Hpack.writeInt(out, 0, 5, 1337);
        Hpack.writeInt(out, 0, 8, 42);
        assertArrayEquals(hex("0a 1f9a0a 2a"), out.toByteArray());
    }

    @Test
    void literalWithIndexingC21() throws Http2Exception {
        HpackDecoder d = new HpackDecoder(4096, 1 << 16);
        assertEquals(
                headers("custom-key", "custom-header"),
                d.decode(hex("400a 6375 7374 6f6d 2d6b 6579 0d63 7573 746f 6d2d 6865 6164 6572")));
        assertTable(d.table(), 55, "custom-key", "custom-header");
    }

    @Test
    void literalWithoutIndexingC22() throws Http2Exception {
        HpackDecoder d = new HpackDecoder(4096, 1 << 16);
        assertEquals(
                headers(":path", "/sample/path"),
                d.decode(hex("040c 2f73 616d 706c 652f 7061 7468")));
        assertTable(d.table(), 0);
    }

    @Test
    void literalNeverIndexedC23() throws Http2Exception {
        HpackDecoder d = new HpackDecoder(4096, 1 << 16);
        assertEquals(
                headers("password", "secret"),
                d.decode(hex("1008 7061 7373 776f 7264 0673 6563 7265 74")));
        assertTable(d.table(), 0);
    }

    @Test
    void indexedFieldC24() throws Http2Exception {
        HpackDecoder d = new HpackDecoder(4096, 1 << 16);
        assertEquals(headers(":method", "GET"), d.decode(hex("82")));
        assertTable(d.table(), 0);
    }

    private static final List<Map.Entry<String, String>> REQ1 =
            headers(
                    ":method",
                    "GET",
                    ":scheme",
                    "http",
                    ":path",
                    "/",
                    ":authority",
                    "www.example.com");
    private static final List<Map.Entry<String, String>> REQ2 =
            headers(
                    ":method",
                    "GET",
                    ":scheme",
                    "http",
                    ":path",
                    "/",
                    ":authority",
                    "www.example.com",
                    "cache-control",
                    "no-cache");
    private static final List<Map.Entry<String, String>> REQ3 =
            headers(
                    ":method",
                    "GET",
                    ":scheme",
                    "https",
                    ":path",
                    "/index.html",
                    ":authority",
                    "www.example.com",
                    "custom-key",
                    "custom-value");

    private static void assertRequests(HpackDecoder d, String b1, String b2, String b3)
            throws Http2Exception {
        assertEquals(REQ1, d.decode(hex(b1)));
        assertTable(d.table(), 57, ":authority", "www.example.com");
        assertEquals(REQ2, d.decode(hex(b2)));
        assertTable(d.table(), 110, "cache-control", "no-cache", ":authority", "www.example.com");
        assertEquals(REQ3, d.decode(hex(b3)));
        assertTable(
                d.table(),
                164,
                "custom-key",
                "custom-value",
                "cache-control",
                "no-cache",
                ":authority",
                "www.example.com");
    }

    private static final String C41 = "8286 8441 8cf1 e3c2 e5f2 3a6b a0ab 90f4 ff";
    private static final String C42 = "8286 84be 5886 a8eb 1064 9cbf";
    private static final String C43 = "8287 85bf 4088 25a8 49e9 5ba9 7d7f 8925 a849 e95b b8e8 b4bf";

    @Test
    void requestsWithoutHuffmanC3() throws Http2Exception {
        assertRequests(
                new HpackDecoder(4096, 1 << 16),
                "8286 8441 0f77 7777 2e65 7861 6d70 6c65 2e63 6f6d",
                "8286 84be 5808 6e6f 2d63 6163 6865",
                "8287 85bf 400a 6375 7374 6f6d 2d6b 6579 0c63 7573 746f 6d2d 7661 6c75 65");
    }

    @Test
    void requestsWithHuffmanC4() throws Http2Exception {
        assertRequests(new HpackDecoder(4096, 1 << 16), C41, C42, C43);
    }

    @Test
    void encoderReproducesC4() {
        HpackEncoder e = new HpackEncoder(4096);
        assertArrayEquals(hex(C41), e.encode(REQ1));
        assertArrayEquals(hex(C42), e.encode(REQ2));
        assertArrayEquals(hex(C43), e.encode(REQ3));
    }

    private static final List<Map.Entry<String, String>> RESP1 =
            headers(
                    ":status",
                    "302",
                    "cache-control",
                    "private",
                    "date",
                    DATE_21,
                    "location",
                    "https://www.example.com");
    private static final List<Map.Entry<String, String>> RESP2 =
            headers(
                    ":status",
                    "307",
                    "cache-control",
                    "private",
                    "date",
                    DATE_21,
                    "location",
                    "https://www.example.com");
    private static final List<Map.Entry<String, String>> RESP3 =
            headers(
                    ":status",
                    "200",
                    "cache-control",
                    "private",
                    "date",
                    DATE_22,
                    "location",
                    "https://www.example.com",
                    "content-encoding",
                    "gzip",
                    "set-cookie",
                    COOKIE);

    private static void assertResponses(HpackDecoder d, String b1, String b2, String b3)
            throws Http2Exception {
        assertEquals(RESP1, d.decode(hex(b1)));
        assertTable(
                d.table(),
                222,
                "location",
                "https://www.example.com",
                "date",
                DATE_21,
                "cache-control",
                "private",
                ":status",
                "302");
        assertEquals(RESP2, d.decode(hex(b2)));
        assertTable(
                d.table(),
                222,
                ":status",
                "307",
                "location",
                "https://www.example.com",
                "date",
                DATE_21,
                "cache-control",
                "private");
        assertEquals(RESP3, d.decode(hex(b3)));
        assertTable(
                d.table(), 215, "set-cookie", COOKIE, "content-encoding", "gzip", "date", DATE_22);
    }

    private static final String C61 =
            "4882 6402 5885 aec3 771a 4b61 96d0 7abe 9410 54d4 44a8 2005 9504 0b81 66e0 82a6"
                    + " 2d1b ff6e 919d 29ad 1718 63c7 8f0b 97c8 e9ae 82ae 43d3";
    private static final String C62 = "4883 640e ffc1 c0bf";
    private static final String C63 =
            "88c1 6196 d07a be94 1054 d444 a820 0595 040b 8166 e084 a62d 1bff c05a 839b d9ab"
                    + " 77ad 94e7 821d d7f2 e6c7 b335 dfdf cd5b 3960 d5af 2708 7f36 72c1 ab27"
                    + " 0fb5 291f 9587 3160 65c0 03ed 4ee5 b106 3d50 07";

    @Test
    void responsesWithoutHuffmanC5() throws Http2Exception {
        assertResponses(
                new HpackDecoder(256, 1 << 16),
                "4803 3330 3258 0770 7269 7661 7465 611d 4d6f 6e2c 2032 3120 4f63 7420 3230"
                        + " 3133 2032 303a 3133 3a32 3120 474d 546e 1768 7474 7073 3a2f 2f77"
                        + " 7777 2e65 7861 6d70 6c65 2e63 6f6d",
                "4803 3330 37c1 c0bf",
                "88c1 611d 4d6f 6e2c 2032 3120 4f63 7420 3230 3133 2032 303a 3133 3a32 3220"
                        + " 474d 54c0 5a04 677a 6970 7738 666f 6f3d 4153 444a 4b48 514b 425a"
                        + " 584f 5157 454f 5049 5541 5851 5745 4f49 553b 206d 6178 2d61 6765"
                        + " 3d33 3630 303b 2076 6572 7369 6f6e 3d31");
    }

    @Test
    void responsesWithHuffmanC6() throws Http2Exception {
        assertResponses(new HpackDecoder(256, 1 << 16), C61, C62, C63);
    }

    @Test
    void encoderReproducesC6UntilSensitiveHeader() {
        HpackEncoder e = new HpackEncoder(256);
        byte[] first = e.encode(RESP1);
        assertArrayEquals(hex("3f e1 01"), Arrays.copyOf(first, 3));
        assertArrayEquals(hex(C61), Arrays.copyOfRange(first, 3, first.length));
        assertArrayEquals(hex(C62), e.encode(RESP2));
    }

    @Test
    void roundTripUsesDynamicTable() throws Http2Exception {
        HpackEncoder e = new HpackEncoder(4096);
        HpackDecoder d = new HpackDecoder(4096, 1 << 16);
        List<Map.Entry<String, String>> h =
                headers(
                        ":status",
                        "200",
                        "content-type",
                        "application/json",
                        "x-trace",
                        "abcéÿ",
                        "vary",
                        "accept-encoding");
        byte[] first = e.encode(h);
        byte[] second = e.encode(h);
        assertEquals(h, d.decode(first));
        assertEquals(h, d.decode(second));
        assertEquals(h.size(), second.length);
        assertEquals(e.table().size(), d.table().size());
    }

    @Test
    void roundTripLargeValueIsNotIndexed() throws Http2Exception {
        HpackEncoder e = new HpackEncoder(4096);
        HpackDecoder d = new HpackDecoder(4096, 1 << 20);
        String big = "v".repeat(10_000) + "\u0000\u007f\u0080ÿ";
        List<Map.Entry<String, String>> h = headers("x-big", big, "x-small", "ok");
        assertEquals(h, d.decode(e.encode(h)));
        assertTable(d.table(), 9 + 32, "x-small", "ok");
        assertTable(e.table(), 9 + 32, "x-small", "ok");
    }

    @Test
    void sensitiveHeadersAreNeverIndexed() throws Http2Exception {
        HpackEncoder e = new HpackEncoder(4096);
        HpackDecoder d = new HpackDecoder(4096, 1 << 16);
        List<Map.Entry<String, String>> h =
                headers(
                        "authorization",
                        "Bearer secret",
                        "cookie",
                        "a=b",
                        "set-cookie",
                        "s=1",
                        "proxy-authorization",
                        "Basic x");
        byte[] first = e.encode(h);
        assertEquals(0x10, first[0] & 0xf0);
        assertArrayEquals(first, e.encode(h));
        assertEquals(h, d.decode(first));
        assertEquals(0, e.table().length());
        assertEquals(0, d.table().length());
    }

    @Test
    void tableSizeChangeIsSignalled() throws Http2Exception {
        HpackEncoder e = new HpackEncoder(4096);
        HpackDecoder d = new HpackDecoder(4096, 1 << 16);
        List<Map.Entry<String, String>> h = headers("x-a", "1", "x-b", "2");
        assertEquals(h, d.decode(e.encode(h)));

        e.setMaxTableSize(40);
        d.setMaxTableSize(40);
        byte[] shrunk = e.encode(h);
        assertEquals(0x20, shrunk[0] & 0xe0);
        assertEquals(h, d.decode(shrunk));
        assertEquals(40, d.table().maxSize());
        assertTable(d.table(), 36, "x-b", "2");

        e.setMaxTableSize(0);
        e.setMaxTableSize(1 << 20);
        d.setMaxTableSize(1 << 20);
        byte[] regrown = e.encode(h);
        assertArrayEquals(hex("20 3fe11f"), Arrays.copyOf(regrown, 4));
        assertEquals(h, d.decode(regrown));
        assertEquals(4096, d.table().maxSize());
        assertTable(d.table(), 72, "x-b", "2", "x-a", "1");
    }

    @Test
    void decoderRequiresSizeUpdateAfterLimitShrinks() throws Http2Exception {
        HpackDecoder d = new HpackDecoder(4096, 1 << 16);
        d.setMaxTableSize(100);
        compressionError(d, hex("82"));

        HpackDecoder ok = new HpackDecoder(4096, 1 << 16);
        ok.setMaxTableSize(100);
        assertEquals(headers(":method", "GET"), ok.decode(hex("3f45 82")));
        assertEquals(100, ok.table().maxSize());
    }

    @Test
    void sizeUpdateAboveLimitIsRejected() {
        compressionError(hex("3fe21f"));
    }

    @Test
    void sizeUpdateAfterFieldIsRejected() {
        compressionError(hex("82 20"));
    }

    @Test
    void indexZeroIsRejected() {
        compressionError(hex("80"));
    }

    @Test
    void indexOutOfRangeIsRejected() {
        compressionError(hex("be"));
        compressionError(hex("7e 01 61"));
        compressionError(hex("ff 80 01"));
    }

    @Test
    void integerOverflowIsRejected() {
        compressionError(hex("ff ffffffff0f"));
        compressionError(hex("ff ffffffff07"));
    }

    @Test
    void tooManyContinuationOctetsAreRejected() {
        compressionError(hex("ff 8080808080 00"));
    }

    @Test
    void truncatedInputIsRejected() {
        compressionError(hex("ff 80"));
        compressionError(hex("40 05 6162"));
        compressionError(hex("40"));
        compressionError(hex("40 01 61"));
        compressionError(hex("41"));
    }

    @Test
    void huffmanEosIsRejected() {
        compressionError(hex("00 84 ffffffff 00"));
    }

    @Test
    void huffmanPaddingLongerThanSevenBitsIsRejected() {
        compressionError(hex("00 81 ff 00"));
        compressionError(hex("00 82 1fff 00"));
    }

    @Test
    void huffmanPaddingNotAllOnesIsRejected() {
        compressionError(hex("00 81 18 00"));
    }

    @Test
    void headerListSizeCapKeepsTableInSync() throws Http2Exception {
        HpackDecoder d = new HpackDecoder(4096, 100);
        HpackEncoder e = new HpackEncoder(4096);
        List<Map.Entry<String, String>> h =
                headers("x-one", "a".repeat(40), "x-two", "b".repeat(40));
        Http2Exception ex = assertThrows(Http2Exception.class, () -> d.decode(e.encode(h)));
        assertTrue(ex.headerListTooLarge());
        assertEquals(Http2Exception.ENHANCE_YOUR_CALM, ex.errorCode());
        assertEquals(2, d.table().length());

        List<Map.Entry<String, String>> small = headers("x-two", "b".repeat(40));
        assertEquals(small, d.decode(e.encode(small)));
        assertEquals(
                headers("x-one", "a".repeat(40)),
                d.decode(e.encode(headers("x-one", "a".repeat(40)))));
        assertFalse(new Http2Exception(Http2Exception.PROTOCOL_ERROR, "x").headerListTooLarge());
    }
}
