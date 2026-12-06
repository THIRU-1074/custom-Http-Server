package in.jolt.internal.http2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.Server;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class Http2PriorKnowledgeTest {

    private static App app(boolean http2) {
        App app = Jolt.create(JoltConfig.defaults().http2(http2));
        app.get("/", (req, res) -> res.text("hello " + req.protocol()));
        app.post("/echo", (req, res) -> res.text(req.text()));
        app.put("/echo", (req, res) -> res.text(req.text()));
        return app;
    }

    private static String statusLine(Socket s, String request) throws IOException {
        OutputStream out = s.getOutputStream();
        out.write(request.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        BufferedReader r =
                new BufferedReader(
                        new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
        return r.readLine();
    }

    @Test
    void serverSendsItsSettingsThenAcknowledgesOurs() throws Exception {
        try (Server server = app(true).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            H2Client.Frame first = c.read();
            assertEquals(Http2.SETTINGS, first.type());
            assertEquals(0, first.flags());
            boolean advertisesStreams = false;
            for (int at = 0; at < first.payload().length; at += 6) {
                int key = ((first.payload()[at] & 0xff) << 8) | (first.payload()[at + 1] & 0xff);
                int value =
                        ((first.payload()[at + 4] & 0xff) << 8) | (first.payload()[at + 5] & 0xff);
                advertisesStreams |= key == Http2.SETTINGS_MAX_CONCURRENT_STREAMS && value == 100;
            }
            assertTrue(advertisesStreams);
            H2Client.Frame ack = c.read();
            assertEquals(Http2.SETTINGS, ack.type());
            assertEquals(Http2.FLAG_ACK, ack.flags());
        }
    }

    @Test
    void getByPriorKnowledge() throws Exception {
        try (Server server = app(true).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            c.get(1, "/");
            H2Client.Reply r = c.reply(1);
            assertEquals(200, r.status());
            assertEquals("hello HTTP/2", r.text());
            assertEquals("12", r.headers().get("content-length"));
            assertNotNull(r.headers().get("date"));
            c.get(3, "/");
            assertEquals("hello HTTP/2", c.reply(3).text());
        }
    }

    @Test
    void prefaceWithTheFlagOffIsAnsweredLikeToday() throws Exception {
        try (Server server = app(false).listen(0);
                Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(5000);
            String line = statusLine(s, new String(H2Client.PREFACE, StandardCharsets.ISO_8859_1));
            assertTrue(line.startsWith("HTTP/1.1 505"), line);
        }
    }

    @Test
    void requestsStartingWithPAreNotMistakenForThePreface() throws Exception {
        try (Server server = app(true).listen(0)) {
            try (Socket s = new Socket("127.0.0.1", server.port())) {
                s.setSoTimeout(5000);
                String line =
                        statusLine(
                                s, "POST /echo HTTP/1.1\r\nHost: t\r\nContent-Length: 2\r\n\r\nhi");
                assertTrue(line.startsWith("HTTP/1.1 200"), line);
            }
            try (Socket s = new Socket("127.0.0.1", server.port())) {
                s.setSoTimeout(5000);
                String line =
                        statusLine(
                                s, "PUT /echo HTTP/1.1\r\nHost: t\r\nContent-Length: 2\r\n\r\nhi");
                assertTrue(line.startsWith("HTTP/1.1 200"), line);
            }
            try (Socket s = new Socket("127.0.0.1", server.port())) {
                s.setSoTimeout(5000);
                String line = statusLine(s, "PUT / HTTP/1.0\r\n\r\n");
                assertTrue(line.startsWith("HTTP/1.1 405"), line);
            }
        }
    }

    @Test
    void prefaceAfterAnHttp11RequestIsNotHttp2() throws Exception {
        try (Server server = app(true).listen(0);
                Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            out.write("GET / HTTP/1.1\r\nHost: t\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.write(H2Client.PREFACE);
            out.flush();
            BufferedReader r =
                    new BufferedReader(
                            new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            assertTrue(r.readLine().startsWith("HTTP/1.1 200"));
            String line;
            while (!(line = r.readLine()).isEmpty()) {
                assertNotNull(line);
            }
            char[] body = new char["hello HTTP/1.1".length()];
            assertEquals(body.length, r.read(body));
            assertEquals("hello HTTP/1.1", new String(body));
            String next = r.readLine();
            assertTrue(next.startsWith("HTTP/1.1 505"), next);
        }
    }

    @Test
    void firstFrameMustBeSettings() throws Exception {
        try (Server server = app(true).listen(0);
                H2Client c = new H2Client(server.port())) {
            c.raw(H2Client.PREFACE).ping(7);
            H2Client.Frame away = c.goAway();
            assertNotNull(away);
            assertEquals(Http2Exception.PROTOCOL_ERROR, away.code());
            assertTrue(c.closes());
        }
    }

    @Test
    void stalledPrefaceCandidateGets408LikeHttp11() throws Exception {
        App app =
                Jolt.create(JoltConfig.defaults().http2(true).readTimeout(Duration.ofMillis(300)));
        try (Server server = app.listen(0);
                Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(5000);
            String line = statusLine(s, "P");
            assertNotNull(line, "connection closed without a response");
            assertTrue(line.startsWith("HTTP/1.1 408"), line);
        }
    }
}
