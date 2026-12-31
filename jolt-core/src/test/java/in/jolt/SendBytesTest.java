package in.jolt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import in.jolt.test.JoltTest;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SendBytesTest {

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static JoltTest client(byte[] data) {
        App app = Jolt.create();
        app.get("/clip", (req, res) -> res.sendBytes("video/mp4", data));
        app.head("/clip", (req, res) -> res.sendBytes("video/mp4", data));
        app.post("/clip", (req, res) -> res.sendBytes("video/mp4", data));
        app.get("/typed", (req, res) -> res.header("Content-Type", "a/b").sendBytes("c/d", data));
        app.get("/gone", (req, res) -> res.status(410).sendBytes("text/plain", data));
        return JoltTest.of(app);
    }

    @Test
    void sendsTheWholeBodyWithTypeAndValidators() {
        var t = client(ascii("0123456789"));
        var r = t.get("/clip").expect(200);
        r.header("Content-Type", "video/mp4").header("Accept-Ranges", "bytes").body("0123456789");
        assertNull(r.header("Last-Modified"));
        t.get("/typed").expect(200).header("Content-Type", "c/d");
    }

    @Test
    void servesSingleRangesAndRefusesUnsatisfiableOnes() {
        var t = client(ascii("0123456789"));
        t.get("/clip")
                .header("Range", "bytes=2-5")
                .expect(206)
                .header("Content-Range", "bytes 2-5/10")
                .body("2345");
        t.get("/clip").header("Range", "bytes=-3").expect(206).body("789");
        t.get("/clip").header("Range", "bytes=0-").expect(206).body("0123456789");
        t.get("/clip")
                .header("Range", "bytes=10-")
                .expect(416)
                .header("Content-Range", "bytes */10");
        t.post("/clip").header("Range", "bytes=2-5").expect(200).body("0123456789");
    }

    @Test
    void etagFollowsTheContentAndAnswers304() {
        String tag = client(ascii("aaaa")).get("/clip").expect(200).header("ETag");
        assertEquals(tag, client(ascii("aaaa")).get("/clip").expect(200).header("ETag"));
        assertNotEquals(tag, client(ascii("aaab")).get("/clip").expect(200).header("ETag"));
        var t = client(ascii("aaaa"));
        var same = t.get("/clip").header("If-None-Match", tag).expect(304);
        assertEquals(tag, same.header("ETag"));
        assertEquals(0, same.bytes().length);
        t.get("/clip")
                .header("Range", "bytes=0-1")
                .header("If-Range", "W/\"stale\"")
                .expect(200)
                .body("aaaa");
        t.get("/clip").header("Range", "bytes=0-1").header("If-Range", tag).expect(206).body("aa");
    }

    @Test
    void theStaticFileCapDoesNotApply() {
        byte[] big = new byte[11 * 1024 * 1024];
        assertArrayEquals(big, client(big).get("/clip").expect(200).bytes());
    }

    @Test
    void emptyBodiesAndOtherStatusesAreSentWhole() {
        var empty = client(new byte[0]);
        assertEquals(0, empty.get("/clip").expect(200).bytes().length);
        empty.get("/clip").header("Range", "bytes=0-").expect(416);
        client(ascii("bye")).get("/gone").header("Range", "bytes=0-0").expect(410).body("bye");
    }
}
