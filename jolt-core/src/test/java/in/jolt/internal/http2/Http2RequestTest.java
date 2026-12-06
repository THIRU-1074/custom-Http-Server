package in.jolt.internal.http2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import in.jolt.HttpException;
import in.jolt.JoltConfig;
import in.jolt.Request;
import in.jolt.internal.http.TrustedProxies;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class Http2RequestTest {

    private static final JoltConfig CONFIG = JoltConfig.defaults().maxHeaderCount(4);
    private static final String[] BASE = {
        ":method", "GET", ":scheme", "https", ":path", "/a%20b?x=1&y=2", ":authority", "example.com"
    };

    private static List<Map.Entry<String, String>> fields(String... kv) {
        List<Map.Entry<String, String>> list = new ArrayList<>();
        for (int i = 0; i < kv.length; i += 2) {
            list.add(Map.entry(kv[i], kv[i + 1]));
        }
        return list;
    }

    private static String[] base(String... extra) {
        String[] all = new String[BASE.length + extra.length];
        System.arraycopy(BASE, 0, all, 0, BASE.length);
        System.arraycopy(extra, 0, all, BASE.length, extra.length);
        return all;
    }

    private static Request request(String... kv) throws Http2Exception {
        return Http2Request.toRequest(
                fields(kv), new byte[0], "10.0.0.1", true, TrustedProxies.of(List.of()), CONFIG);
    }

    private static void malformed(String... kv) {
        Http2Exception e = assertThrows(Http2Exception.class, () -> request(kv));
        assertEquals(Http2Exception.PROTOCOL_ERROR, e.errorCode(), String.join(" ", kv));
    }

    private static void refused(int status, String... kv) {
        HttpException e = assertThrows(HttpException.class, () -> request(kv));
        assertEquals(status, e.status());
    }

    @Test
    void buildsTheRequest() throws Exception {
        Request r = request(base("cookie", "a=1", "cookie", "b=2", "accept", "x", "accept", "y"));
        assertEquals("GET", r.method());
        assertEquals("/a b", r.path());
        assertEquals("x=1&y=2", r.rawQuery());
        assertEquals("1", r.query("x"));
        assertEquals("example.com", r.header("Host"));
        assertEquals("a=1; b=2", r.header("Cookie"));
        assertEquals("x, y", r.header("Accept"));
        assertEquals("HTTP/2", r.protocol());
        assertEquals("https", r.scheme());
        assertEquals("10.0.0.1", r.remoteAddress());
    }

    @Test
    void authorityReplacesHost() throws Exception {
        assertEquals("example.com", request(base("host", "other")).header("host"));
    }

    @Test
    void malformedRequestsAreProtocolErrors() {
        malformed(base("X-Upper", "1"));
        malformed(base("bad name", "1"));
        malformed(base("", "1"));
        malformed(base("connection", "keep-alive"));
        malformed(base("keep-alive", "1"));
        malformed(base("proxy-connection", "1"));
        malformed(base("transfer-encoding", "chunked"));
        malformed(base("upgrade", "h2c"));
        malformed(base("te", "gzip"));
        malformed(base("x", "a\r\nb"));
        malformed(base("x", "a\0b"));
        malformed(base("x", " padded"));
        malformed(base("x", "padded\t"));
        malformed(base(":method", "GET"));
        malformed(base(":status", "200"));
        malformed("a", "1", ":method", "GET", ":scheme", "http", ":path", "/");
        malformed(":scheme", "http", ":path", "/");
        malformed(":method", "GET", ":path", "/");
        malformed(":method", "GET", ":scheme", "http");
        malformed(":method", "GET", ":scheme", "http", ":path", "");
    }

    @Test
    void teTrailersIsAllowed() throws Exception {
        assertEquals("trailers", request(base("te", "trailers")).header("te"));
    }

    @Test
    void wellFormedButRefusedRequestsGetAStatus() {
        refused(501, ":method", "CONNECT", ":authority", "example.com:443");
        refused(501, ":method", "TRACE", ":scheme", "http", ":path", "/");
        refused(400, ":method", "OPTIONS", ":scheme", "http", ":path", "*");
        refused(400, ":method", "GET", ":scheme", "http", ":path", "/%zz");
        refused(431, base("a", "1", "b", "2", "c", "3", "d", "4", "e", "5"));
    }

    @Test
    void contentLength() throws Exception {
        assertEquals(-1, Http2Request.contentLength(fields(BASE)));
        assertEquals(12, Http2Request.contentLength(fields(base("content-length", "12"))));
        assertEquals(
                12,
                Http2Request.contentLength(
                        fields(base("content-length", "12", "content-length", "12"))));
        for (String bad : new String[] {"", "-1", "1x", "99999999999999999999"}) {
            assertThrows(
                    Http2Exception.class,
                    () -> Http2Request.contentLength(fields(base("content-length", bad))));
        }
        assertThrows(
                Http2Exception.class,
                () ->
                        Http2Request.contentLength(
                                fields(base("content-length", "1", "content-length", "2"))));
    }

    @Test
    void splitCookieFieldsCountAsOneHeader() throws Exception {
        String[] kv = new String[20];
        for (int i = 0; i < 10; i++) {
            kv[2 * i] = "cookie";
            kv[2 * i + 1] = "c" + i + "=" + i;
        }
        Request r = request(base(kv));
        assertEquals("0", r.cookie("c0"));
        assertEquals("9", r.cookie("c9"));
    }
}
