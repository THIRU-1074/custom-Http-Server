package in.jolt.internal.http2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.Server;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class Http2AbuseTest {

    private final CountDownLatch gate = new CountDownLatch(1);
    private final AtomicInteger running = new AtomicInteger();
    private final AtomicInteger maxRunning = new AtomicInteger();

    private App app(JoltConfig config) {
        App app = Jolt.create(config.http2(true));
        app.get("/", (req, res) -> res.text("hello"));
        app.post("/echo", (req, res) -> res.send(req.body()));
        app.get("/gate", (req, res) -> hold(res));
        app.post("/gate", (req, res) -> hold(res));
        app.get(
                "/stall",
                (req, res) -> {
                    res.stream().write("a");
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        app.get("/blocked", (req, res) -> res.stream().write("x"));
        return app;
    }

    private static void upload(H2Client c, int stream, int bytes, boolean end) throws Exception {
        for (int sent = 0; sent < bytes; ) {
            int n = Math.min(Http2.FRAME_SIZE, bytes - sent);
            sent += n;
            c.data(stream, new byte[n], end && sent == bytes);
        }
    }

    private static JoltConfig shortStreams() {
        return JoltConfig.defaults().streamTimeouts(Duration.ofSeconds(30), Duration.ofMillis(300));
    }

    private void hold(in.jolt.Response res) throws InterruptedException {
        int now = running.incrementAndGet();
        maxRunning.accumulateAndGet(now, Math::max);
        try {
            gate.await(10, TimeUnit.SECONDS);
        } finally {
            running.decrementAndGet();
        }
        res.text("released");
    }

    private Server listen() throws Exception {
        return app(JoltConfig.defaults()).listen(0);
    }

    private static String[] post(String path, String... extra) {
        List<String> kv =
                new ArrayList<>(
                        List.of(
                                ":method",
                                "POST",
                                ":scheme",
                                "http",
                                ":path",
                                path,
                                ":authority",
                                "t"));
        kv.addAll(List.of(extra));
        return kv.toArray(String[]::new);
    }

    private static void assertGoAway(H2Client c, int code) throws Exception {
        H2Client.Frame away = c.goAway();
        assertNotNull(away, "connection closed without GOAWAY");
        assertEquals(code, away.code());
        assertTrue(c.closes());
    }

    @Test
    void rapidResetIsCutOffAndNeverRunsMoreThanTheStreamLimit() throws Exception {
        try (Server server = app(JoltConfig.defaults().maxRequestsPerConnection(1000)).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            try {
                for (int i = 0; i < 101; i++) {
                    int id = 1 + 2 * i;
                    c.get(id, "/gate").rst(id, Http2Exception.CANCEL);
                }
                assertGoAway(c, Http2Exception.ENHANCE_YOUR_CALM);
                assertTrue(maxRunning.get() <= Http2.MAX_STREAMS, "ran " + maxRunning.get());
            } finally {
                gate.countDown();
            }
        }
    }

    @Test
    void streamsAboveTheLimitAreRefused() throws Exception {
        try (Server server = app(JoltConfig.defaults().maxRequestsPerConnection(1000)).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            try {
                for (int i = 0; i <= Http2.MAX_STREAMS; i++) {
                    c.get(1 + 2 * i, "/gate");
                }
                H2Client.Frame refused = c.resetOf(1 + 2 * Http2.MAX_STREAMS);
                assertNotNull(refused);
                assertEquals(Http2Exception.REFUSED_STREAM, refused.code());
            } finally {
                gate.countDown();
            }
            assertEquals("released", c.reply(1).text());
            assertTrue(maxRunning.get() <= Http2.MAX_STREAMS);
        }
    }

    @Test
    void continuationFloodEndsTheConnection() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.frame(Http2.HEADERS, 0, 1, c.encode(":method", "GET", ":path", "/"));
            for (int i = 0; i < 4; i++) {
                c.frame(Http2.CONTINUATION, 0, 1, new byte[4096]);
            }
            assertGoAway(c, Http2Exception.ENHANCE_YOUR_CALM);
        }
    }

    @Test
    void pingFloodEndsTheConnection() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            for (int i = 0; i <= Http2.MAX_UNPRODUCTIVE_PER_SECOND; i++) {
                c.ping(i);
            }
            assertGoAway(c, Http2Exception.ENHANCE_YOUR_CALM);
        }
    }

    @Test
    void settingsFloodEndsTheConnection() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            for (int i = 0; i <= Http2.MAX_UNPRODUCTIVE_PER_SECOND; i++) {
                c.settings();
            }
            assertGoAway(c, Http2Exception.ENHANCE_YOUR_CALM);
        }
    }

    @Test
    void emptyDataFloodEndsTheConnection() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.headers(1, false, post("/echo"));
            for (int i = 0; i <= Http2.MAX_UNPRODUCTIVE_PER_SECOND; i++) {
                c.data(1, new byte[0], false);
            }
            assertGoAway(c, Http2Exception.ENHANCE_YOUR_CALM);
        }
    }

    @Test
    void connectionWindowOverflowIsAFlowControlError() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.windowUpdate(0, Integer.MAX_VALUE);
            assertGoAway(c, Http2Exception.FLOW_CONTROL_ERROR);
        }
    }

    @Test
    void zeroWindowIncrementIsAProtocolError() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.windowUpdate(0, 0);
            assertGoAway(c, Http2Exception.PROTOCOL_ERROR);
        }
    }

    @Test
    void initialWindowSizeAboveTheMaximumIsAFlowControlError() throws Exception {
        try (Server server = listen();
                H2Client c =
                        new H2Client(server.port())
                                .connect(Http2.SETTINGS_INITIAL_WINDOW_SIZE, 0x80000000)) {
            assertGoAway(c, Http2Exception.FLOW_CONTROL_ERROR);
        }
    }

    @Test
    void oversizedFrameIsAFrameSizeError() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.frame(Http2.PING, 0, 0, new byte[0], Http2.FRAME_SIZE + 1);
            assertGoAway(c, Http2Exception.FRAME_SIZE_ERROR);
        }
    }

    @Test
    void evenStreamIdIsAProtocolError() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.get(2, "/");
            assertGoAway(c, Http2Exception.PROTOCOL_ERROR);
        }
    }

    @Test
    void decreasingStreamIdIsAProtocolError() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.get(5, "/");
            assertEquals(200, c.reply(5).status());
            c.get(3, "/");
            assertGoAway(c, Http2Exception.PROTOCOL_ERROR);
        }
    }

    @Test
    void sendingPastTheConnectionWindowIsAFlowControlError() throws Exception {
        int max = Http2.FRAME_SIZE;
        try (Server server = app(JoltConfig.defaults().maxBodyBytes(max)).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            try {
                c.headers(1, false, post("/gate")).data(1, new byte[max], true);
                c.headers(3, false, post("/gate")).data(3, new byte[max], true);
                c.headers(5, false, post("/echo")).data(5, new byte[max], false);
                c.headers(7, false, post("/echo")).data(7, new byte[max], false);
                assertGoAway(c, Http2Exception.FLOW_CONTROL_ERROR);
            } finally {
                gate.countDown();
            }
        }
    }

    @Test
    void tooManyHeadersGets431AndTheConnectionLives() throws Exception {
        try (Server server = app(JoltConfig.defaults().maxHeaderCount(3)).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            c.headers(
                    1, true, ":method", "GET", ":scheme", "http", ":path", "/", "a", "1", "b", "2",
                    "c", "3", "d", "4");
            assertEquals(431, c.reply(1).status());
            c.get(3, "/");
            assertEquals("hello", c.reply(3).text());
        }
    }

    @Test
    void headerListOverTheLimitGets431AndTheConnectionLives() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            String big = "a".repeat(1000);
            List<String> kv =
                    new ArrayList<>(List.of(":method", "GET", ":scheme", "http", ":path", "/"));
            for (int i = 0; i < 20; i++) {
                kv.add("x-big");
                kv.add(big);
            }
            byte[] block = c.encode(kv.toArray(String[]::new));
            assertTrue(block.length < 2000, "block " + block.length);
            c.frame(Http2.HEADERS, Http2.FLAG_END_HEADERS | Http2.FLAG_END_STREAM, 1, block);
            assertEquals(431, c.reply(1).status());
            c.get(3, "/");
            assertEquals("hello", c.reply(3).text());
        }
    }

    @Test
    void declaredBodyOverTheLimitGets413() throws Exception {
        try (Server server = app(JoltConfig.defaults().maxBodyBytes(16)).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            c.headers(1, false, post("/echo", "content-length", "100"));
            assertEquals(413, c.reply(1).status());
            H2Client.Frame rst = c.resetOf(1);
            assertNotNull(rst);
            assertEquals(Http2Exception.NO_ERROR, rst.code());
            c.get(3, "/");
            assertEquals("hello", c.reply(3).text());
        }
    }

    @Test
    void streamedBodyOverTheLimitGets413() throws Exception {
        try (Server server = app(JoltConfig.defaults().maxBodyBytes(16)).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            c.headers(1, false, post("/echo")).data(1, new byte[32], false);
            assertEquals(413, c.reply(1).status());
        }
    }

    @Test
    void contentLengthMismatchResetsTheStream() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.headers(1, false, post("/echo", "content-length", "10")).data(1, new byte[5], true);
            assertEquals(Http2Exception.PROTOCOL_ERROR, c.reply(1).resetCode());
            c.headers(3, false, post("/echo", "content-length", "2"))
                    .data(3, "ok".getBytes(), true);
            assertEquals("ok", c.reply(3).text());
        }
    }

    @Test
    void malformedRequestsResetOnlyTheirStream() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            String[][] bad = {
                {":method", "GET", ":scheme", "http", ":path", "/", "X-Upper", "1"},
                {":method", "GET", ":scheme", "http"},
                {":method", "GET", "a", "1", ":scheme", "http", ":path", "/"},
                {":method", "GET", ":scheme", "http", ":path", "/", "connection", "close"},
                {":method", "GET", ":method", "GET", ":scheme", "http", ":path", "/"},
                {":method", "GET", ":scheme", "http", ":path", "/", ":status", "200"},
            };
            int id = 1;
            for (String[] kv : bad) {
                c.headers(id, true, kv);
                assertEquals(
                        Http2Exception.PROTOCOL_ERROR,
                        c.reply(id).resetCode(),
                        String.join(" ", kv));
                id += 2;
            }
            c.get(id, "/");
            assertEquals("hello", c.reply(id).text());
        }
    }

    @Test
    void maxRequestsPerConnectionSendsGoAway() throws Exception {
        try (Server server = app(JoltConfig.defaults().maxRequestsPerConnection(2)).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            c.get(1, "/");
            assertEquals(200, c.reply(1).status());
            c.get(3, "/");
            H2Client.Frame away = null;
            boolean done = false;
            for (H2Client.Frame f = c.read(); f != null && !(done && away != null); f = c.read()) {
                if (f.type() == Http2.GOAWAY) {
                    away = f;
                }
                done |= f.stream() == 3 && f.has(Http2.FLAG_END_STREAM);
            }
            assertNotNull(away);
            assertEquals(Http2Exception.NO_ERROR, away.code());
            assertEquals(3, away.lastStream());
            assertTrue(done);
            assertTrue(c.closes());
        }
    }

    @Test
    void slowHeaderBlockIsClosedAfterTheReadTimeout() throws Exception {
        try (Server server =
                        app(JoltConfig.defaults().readTimeout(Duration.ofMillis(300))).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            long start = System.nanoTime();
            c.frame(Http2.HEADERS, 0, 1, c.encode(":method", "GET"));
            assertTrue(c.closes());
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 3000);
        }
    }

    @Test
    void idleConnectionGetsGoAway() throws Exception {
        try (Server server =
                        app(JoltConfig.defaults().keepAliveTimeout(Duration.ofMillis(300)))
                                .listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            assertGoAway(c, Http2Exception.NO_ERROR);
        }
    }

    @Test
    void zeroWindowClientGetsNoDataUntilWindowUpdate() throws Exception {
        try (Server server = listen();
                H2Client c =
                        new H2Client(server.port())
                                .connect(Http2.SETTINGS_INITIAL_WINDOW_SIZE, 0)) {
            c.get(1, "/");
            H2Client.Frame f = c.read();
            while (f.type() != Http2.HEADERS) {
                f = c.read();
            }
            assertEquals(1, f.stream());
            assertFalse(f.has(Http2.FLAG_END_STREAM));
            c.ping(42);
            for (f = c.read(); f.type() != Http2.PING; f = c.read()) {
                assertTrue(f.type() != Http2.DATA, "DATA sent into a zero window");
            }
            c.windowUpdate(1, 1000);
            StringBuilder body = new StringBuilder();
            do {
                f = c.read();
                if (f.type() == Http2.DATA && f.stream() == 1) {
                    body.append(new String(f.payload()));
                }
            } while (!(f.type() == Http2.DATA && f.has(Http2.FLAG_END_STREAM)));
            assertEquals("hello", body.toString());
        }
    }

    @Test
    void expiredStreamIsResetEvenWhenTheHandlerKeepsItsInterrupt() throws Exception {
        try (Server server = app(shortStreams()).listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            c.get(1, "/stall");
            assertEquals(Http2Exception.CANCEL, c.reply(1).resetCode());
            c.get(3, "/");
            assertEquals("hello", c.reply(3).text());
        }
    }

    @Test
    void streamExpiringWhileWaitingForWindowIsReset() throws Exception {
        try (Server server = app(shortStreams()).listen(0);
                H2Client c =
                        new H2Client(server.port())
                                .connect(Http2.SETTINGS_INITIAL_WINDOW_SIZE, 0)) {
            c.get(1, "/blocked");
            H2Client.Frame rst = c.resetOf(1);
            assertNotNull(rst);
            assertEquals(Http2Exception.CANCEL, rst.code());
        }
    }

    @Test
    void stalledUploadIsResetWhileHealthyStreamsFinish() throws Exception {
        try (Server server =
                        app(JoltConfig.defaults()
                                        .maxBodyBytes(40_000)
                                        .readTimeout(Duration.ofMillis(500)))
                                .listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            try {
                c.headers(1, false, post("/gate"));
                upload(c, 1, 30_000, true);
                c.headers(3, false, post("/gate"));
                upload(c, 3, 30_000, true);
                c.headers(5, false, post("/echo"));
                upload(c, 5, 20_000, false);
                H2Client.Frame rst = c.resetOf(5);
                assertNotNull(rst, "connection closed instead of resetting the stalled upload");
                assertEquals(Http2Exception.CANCEL, rst.code());
            } finally {
                gate.countDown();
            }
            assertEquals("released", c.reply(1).text());
            assertEquals("released", c.reply(3).text());
        }
    }

    @Test
    void withheldCreditRefusesTheYoungestUploadAtOnce() throws Exception {
        int max = Http2.FRAME_SIZE;
        try (Server server =
                        app(JoltConfig.defaults()
                                        .maxBodyBytes(max)
                                        .readTimeout(Duration.ofSeconds(30)))
                                .listen(0);
                H2Client c = new H2Client(server.port()).connect()) {
            try {
                c.headers(1, false, post("/gate")).data(1, new byte[max], true);
                c.headers(3, false, post("/gate")).data(3, new byte[max], true);
                c.headers(5, false, post("/echo")).data(5, new byte[max], false);
                H2Client.Frame rst = c.resetOf(5);
                assertNotNull(rst);
                assertEquals(Http2Exception.REFUSED_STREAM, rst.code());
            } finally {
                gate.countDown();
            }
            assertEquals("released", c.reply(1).text());
            assertEquals("released", c.reply(3).text());
        }
    }

    @Test
    void tinyDataFramesAreCreditedInBatches() throws Exception {
        int frames = 300;
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.headers(1, false, post("/echo"));
            for (int i = 0; i < frames; i++) {
                c.data(1, new byte[] {'x'}, false);
            }
            c.data(1, new byte[0], true);
            int updates = 0;
            int body = 0;
            for (H2Client.Frame f = c.read(); ; f = c.read()) {
                if (f.type() == Http2.WINDOW_UPDATE) {
                    updates++;
                }
                if (f.type() == Http2.DATA && f.stream() == 1) {
                    body += f.payload().length;
                    if (f.has(Http2.FLAG_END_STREAM)) {
                        break;
                    }
                }
            }
            assertEquals(frames, body);
            assertTrue(updates < frames / 10, updates + " WINDOW_UPDATE frames");
        }
    }

    @Test
    void framesOnAStreamTheServerResetAreIgnored() throws Exception {
        try (Server server = listen();
                H2Client c = new H2Client(server.port()).connect()) {
            c.headers(1, false, post("/echo", "content-length", "2")).data(1, new byte[5], false);
            H2Client.Frame rst = c.resetOf(1);
            assertNotNull(rst);
            assertEquals(Http2Exception.PROTOCOL_ERROR, rst.code());
            c.data(1, new byte[5], false);
            c.headers(1, true, "x-trailer", "v");
            c.headers(
                    3,
                    true,
                    ":method",
                    "GET",
                    ":scheme",
                    "http",
                    ":path",
                    "/",
                    ":authority",
                    "t",
                    "x-trailer",
                    "v");
            assertEquals("hello", c.reply(3).text());
        }
    }
}
