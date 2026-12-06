package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.internal.json.Json;
import in.jolt.test.JoltTest;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class CoreErgonomicsTest {

    private final List<LogRecord> logs = new CopyOnWriteArrayList<>();
    private final java.util.logging.Logger joltLogger =
            java.util.logging.Logger.getLogger("in.jolt");
    private final Handler logHandler =
            new Handler() {
                @Override
                public void publish(LogRecord r) {
                    logs.add(r);
                }

                @Override
                public void flush() {}

                @Override
                public void close() {}
            };

    @BeforeEach
    void attachLogger() {
        joltLogger.addHandler(logHandler);
    }

    @AfterEach
    void detachLogger() {
        joltLogger.removeHandler(logHandler);
    }

    @Test
    void onDrainingClosesOpenSseStreamBeforeExecutorGracePeriod() throws Exception {
        CountDownLatch sseReady = new CountDownLatch(1);
        CountDownLatch releaseSse = new CountDownLatch(1);
        List<String> events = new CopyOnWriteArrayList<>();

        App app = Jolt.create();
        app.onDraining(
                () -> {
                    events.add("draining-1");
                    releaseSse.countDown();
                });
        app.onDraining(() -> events.add("draining-2"));
        app.onStop(() -> events.add("stop-1"));
        app.onStop(() -> events.add("stop-2"));
        app.get(
                "/events",
                (req, res) -> {
                    events.add("handler-start");
                    EventStream sse = res.sse();
                    sse.event("hello");
                    sseReady.countDown();
                    releaseSse.await();
                    events.add("handler-end");
                    sse.close();
                });

        Server server = app.listen(0);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream()
                    .write(
                            "GET /events HTTP/1.1\r\nHost: localhost\r\n\r\n"
                                    .getBytes(StandardCharsets.ISO_8859_1));
            assertTrue(sseReady.await(5, TimeUnit.SECONDS));
            InputStream in = socket.getInputStream();
            StringBuilder received = new StringBuilder();
            byte[] buf = new byte[512];
            while (received.indexOf("data: hello") < 0) {
                int n = in.read(buf);
                assertTrue(n > 0);
                received.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }

            long startNanos = System.nanoTime();
            server.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMs < 2000, "expected close under 2s, took " + elapsedMs + "ms");
        }

        assertEquals(
                List.of(
                        "handler-start",
                        "draining-2",
                        "draining-1",
                        "handler-end",
                        "stop-2",
                        "stop-1"),
                events);
    }

    @Test
    void failingOnDrainingStillDrainsAndRunsOnStop() {
        List<String> events = new ArrayList<>();
        App app = Jolt.create();
        app.onStop(() -> events.add("stop-1"));
        app.onDraining(() -> events.add("drain-1"));
        app.onDraining(
                () -> {
                    throw new IllegalStateException("drain runtime failure");
                });
        app.onDraining(() -> events.add("drain-3"));

        app.listen(0).close();

        assertEquals(List.of("drain-3", "drain-1", "stop-1"), events);
        assertTrue(
                logs.stream()
                        .anyMatch(
                                r ->
                                        r.getLevel() == Level.WARNING
                                                && r.getThrown() instanceof IllegalStateException));

        List<String> errorEvents = new ArrayList<>();
        App withError = Jolt.create();
        withError.onStop(() -> errorEvents.add("stop-after-error"));
        withError.onDraining(() -> errorEvents.add("drain-first"));
        withError.onDraining(
                () -> {
                    throw new AssertionError("drain error");
                });
        Server server = withError.listen(0);
        assertThrows(AssertionError.class, server::close);
        assertEquals(List.of("drain-first", "stop-after-error"), errorEvents);
    }

    @Test
    void featureContextOnDrainingAndValidation() {
        List<String> events = new CopyOnWriteArrayList<>();
        App app = Jolt.create();
        app.feature(
                new Feature() {
                    @Override
                    public String name() {
                        return "stream";
                    }

                    @Override
                    public String basePath() {
                        return "/stream";
                    }

                    @Override
                    public void register(FeatureContext ctx) {
                        assertThrows(NullPointerException.class, () -> ctx.onDraining(null));
                        ctx.onDraining(() -> events.add("feature-drain"));
                        ctx.onStop(() -> events.add("feature-stop"));
                    }
                });

        assertThrows(NullPointerException.class, () -> app.onDraining(null));
        try (Server server = app.listen(0)) {
            assertThrows(IllegalStateException.class, () -> app.onDraining(() -> {}));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            app.feature(
                                    new Feature() {
                                        @Override
                                        public String name() {
                                            return "late";
                                        }

                                        @Override
                                        public String basePath() {
                                            return "/late";
                                        }

                                        @Override
                                        public void register(FeatureContext ctx) {
                                            ctx.onDraining(() -> {});
                                        }
                                    }));
        }
        assertEquals(List.of("feature-drain", "feature-stop"), events);
    }

    @Test
    void startLifecycleRunsOnDrainingThenOnStopWhileFailedOnStartSkipsOnDraining()
            throws Exception {
        List<String> events = new ArrayList<>();
        App app = Jolt.create();
        app.onStart(() -> events.add("start"));
        app.onDraining(() -> events.add("drain-1"));
        app.onDraining(() -> events.add("drain-2"));
        app.onStop(() -> events.add("stop-1"));
        app.onStop(() -> events.add("stop-2"));

        AutoCloseable lifecycle = app.startLifecycle();
        assertEquals(List.of("start"), events);
        lifecycle.close();
        assertEquals(List.of("start", "drain-2", "drain-1", "stop-2", "stop-1"), events);

        List<String> failedEvents = new ArrayList<>();
        App failing = Jolt.create();
        failing.onDraining(() -> failedEvents.add("drain-should-not-run"));
        failing.onStop(() -> failedEvents.add("stop-runs"));
        failing.onStart(
                () -> {
                    throw new IllegalStateException("boom");
                });
        assertThrows(IllegalStateException.class, failing::startLifecycle);
        assertEquals(List.of("stop-runs"), failedEvents);
    }

    @Test
    void healthReportWorksWithoutExposeMetricsAndHandlesEmptyChecks() {
        App app = Jolt.create();
        HealthReport empty = app.healthReport();
        assertTrue(empty.up());
        assertEquals("UP", empty.status());
        assertTrue(empty.checks().isEmpty());
        assertEquals(Map.of("status", "UP"), empty.toMap());

        HealthReport defensive = new HealthReport(true, null);
        assertTrue(defensive.checks().isEmpty());
        Map<String, Boolean> mutable = new LinkedHashMap<>();
        mutable.put("db", true);
        HealthReport copy = new HealthReport(true, mutable);
        mutable.put("cache", false);
        assertEquals(Map.of("db", true), copy.checks());
        assertThrows(UnsupportedOperationException.class, () -> copy.checks().put("x", true));
    }

    @Test
    void healthReportPreservesOrderHandlesFailuresAndMatchesHttpEndpoint() {
        App app = Jolt.create();
        app.health("alpha", () -> true);
        app.health("beta", () -> false);
        app.health("gamma", () -> null);
        app.health(
                "delta",
                () -> {
                    throw new IllegalStateException("secret-jdbc-password");
                });
        CountDownLatch never = new CountDownLatch(1);
        app.health(
                "epsilon",
                () -> {
                    try {
                        never.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return true;
                },
                Duration.ofMillis(50));

        HealthReport report = app.healthReport();
        assertFalse(report.up());
        assertEquals("DOWN", report.status());
        assertEquals(
                List.of("alpha", "beta", "gamma", "delta", "epsilon"),
                List.copyOf(report.checks().keySet()));
        assertEquals(Boolean.TRUE, report.checks().get("alpha"));
        assertEquals(Boolean.FALSE, report.checks().get("beta"));
        assertEquals(Boolean.FALSE, report.checks().get("gamma"));
        assertEquals(Boolean.FALSE, report.checks().get("delta"));
        assertEquals(Boolean.FALSE, report.checks().get("epsilon"));

        String json = Json.write(report.toMap());
        assertFalse(json.contains("secret-jdbc-password"));
        assertFalse(json.contains("IllegalStateException"));

        app.exposeMetrics();
        String httpBody = JoltTest.of(app).get("/_jolt/health").expect(503).text();
        assertEquals(httpBody, json);
    }

    @Test
    void rawQueryPreservesEncodingOrderDuplicatesAndEmptyState() throws Exception {
        App app = Jolt.create();
        app.get("/raw", (req, res) -> res.text("[" + req.rawQuery() + "]"));

        JoltTest t = JoltTest.of(app);
        t.get("/raw").expect(200).body("[]");
        t.get("/raw?a=1&b=hello%20world+plus%2B&a=2&empty=")
                .expect(200)
                .body("[a=1&b=hello%20world+plus%2B&a=2&empty=]");

        try (Server server = app.listen(0);
                RawClient client = new RawClient(server.port())) {
            client.send("GET /raw?x=1%262&x=3 HTTP/1.1\r\nHost: localhost\r\n\r\n");
            RawClient.Reply r1 = client.read();
            assertEquals(200, r1.status());
            assertEquals("[x=1%262&x=3]", r1.text());

            client.send("GET /raw HTTP/1.1\r\nHost: localhost\r\n\r\n");
            RawClient.Reply r2 = client.read();
            assertEquals(200, r2.status());
            assertEquals("[]", r2.text());
        }
    }
}
