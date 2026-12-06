package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.test.JoltTest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class FlightRecorderTest {

    record LoginRequest(String password) {}

    static final class BillingConflict extends RuntimeException {
        BillingConflict(String message) {
            super(message);
        }
    }

    static final class UpstreamOutage extends RuntimeException {
        UpstreamOutage(String message) {
            super(message);
        }
    }

    private static RequestTrace sampleTrace(String id, int status, String path) {
        return new RequestTrace(
                id,
                Instant.now(),
                "GET",
                path,
                path,
                null,
                null,
                status,
                1L,
                status >= 500 ? "server_error" : (status >= 400 ? "client_error" : "ok"),
                null,
                null);
    }

    @Test
    void boundedBufferValidationEvictionOrderingAndQueries() {
        assertThrows(IllegalArgumentException.class, () -> FlightRecorder.bounded(0));
        assertThrows(IllegalArgumentException.class, () -> FlightRecorder.bounded(-5));

        FlightRecorder defaultRecorder = FlightRecorder.create();
        assertEquals(200, defaultRecorder.capacity());
        assertEquals(0, defaultRecorder.size());

        FlightRecorder recorder = FlightRecorder.bounded(3);
        assertEquals(3, recorder.capacity());

        recorder.record(sampleTrace("r1", 200, "/one"));
        recorder.record(sampleTrace("r2", 404, "/two"));
        recorder.record(sampleTrace("r3", 500, "/three"));
        recorder.record(sampleTrace("r4", 503, "/four"));

        assertEquals(3, recorder.size());
        List<RequestTrace> recent = recorder.recent(10);
        assertEquals(
                List.of("r4", "r3", "r2"), recent.stream().map(RequestTrace::requestId).toList());
        assertEquals(
                List.of("r4"), recorder.recent(1).stream().map(RequestTrace::requestId).toList());
        assertTrue(recorder.recent(0).isEmpty());
        assertTrue(recorder.recent(-1).isEmpty());

        assertEquals(
                List.of("r4", "r3", "r2"),
                recorder.failures().stream().map(RequestTrace::requestId).toList());
        assertEquals(
                List.of("r4", "r3"),
                recorder.serverErrors(5).stream().map(RequestTrace::requestId).toList());
        assertEquals(
                List.of("r4"),
                recorder.serverErrors(1).stream().map(RequestTrace::requestId).toList());

        assertEquals(
                List.of("r3"),
                recorder.filter(t -> t.path().equals("/three"), 5).stream()
                        .map(RequestTrace::requestId)
                        .toList());
        assertTrue(recorder.filter(t -> true, 0).isEmpty());

        assertEquals("/three", recorder.byRequestId("r3").orElseThrow().path());
        assertEquals(Optional.empty(), recorder.byRequestId("r1"));
        assertEquals(Optional.empty(), recorder.byRequestId(null));
        assertEquals(Optional.empty(), recorder.byRequestId("  "));

        recorder.clear();
        assertEquals(0, recorder.size());
        assertTrue(recorder.recent(5).isEmpty());
    }

    @Test
    void middlewareCapturesRouteFeatureCapabilityAndRedacts5xxSecrets() {
        FlightRecorder recorder = FlightRecorder.create();
        Capability<String> jwt =
                Capability.of(
                        "jwt",
                        (req, res, next) -> {
                            String auth = req.header("Authorization");
                            if (auth == null || !auth.startsWith("Bearer ")) {
                                throw new HttpException(401, "Missing bearer token");
                            }
                            if ("Bearer forbidden".equals(auth)) {
                                res.status(403).text("Forbidden");
                                return;
                            }
                            req.attr("sub", "user-42");
                            next.run();
                        },
                        req -> (String) req.attr("sub"));

        App app = Jolt.create();
        app.use(RequestId.middleware());
        app.use(recorder.middleware());
        app.onError(UpstreamOutage.class, e -> Reply.status(502, Map.of("error", "bad gateway")));

        app.feature(
                new Feature() {
                    @Override
                    public String name() {
                        return "billing";
                    }

                    @Override
                    public String basePath() {
                        return "/api/billing";
                    }

                    @Override
                    public void register(FeatureContext ctx) {
                        ctx.onError(
                                BillingConflict.class,
                                e -> Reply.status(409, Map.of("reason", e.getMessage())));

                        ctx.routes()
                                .scoped(
                                        jwt,
                                        r ->
                                                r.get(
                                                        "/invoices/:id",
                                                        (sub, req) ->
                                                                Map.of(
                                                                        "sub",
                                                                        sub,
                                                                        "id",
                                                                        req.param("id"))));

                        ctx.routes()
                                .post(
                                        "/login",
                                        LoginRequest.class,
                                        (req, in) -> Map.of("ok", !in.password().isEmpty()));

                        ctx.routes()
                                .get(
                                        "/conflict",
                                        (req, res) -> {
                                            throw new BillingConflict("already paid");
                                        });

                        ctx.routes()
                                .get(
                                        "/outage",
                                        (req, res) -> {
                                            throw new UpstreamOutage("db-pass=s3cr3t");
                                        });

                        ctx.routes()
                                .get(
                                        "/crash",
                                        (req, res) -> {
                                            throw new IllegalStateException(
                                                    "secret-token-leaked-in-message");
                                        });

                        Router nested = new Router();
                        nested.get("/health", (req, res) -> res.text("ok"));
                        ctx.routes().use("/v2", nested);
                    }
                });

        JoltTest t = JoltTest.of(app);

        String okId =
                t.get("/api/billing/invoices/inv-99?token=query-secret")
                        .bearer("good-token")
                        .header("Cookie", "sid=cookie-secret")
                        .expect(200)
                        .header("X-Request-Id");
        assertNotNull(okId);

        RequestTrace okTrace = recorder.byRequestId(okId).orElseThrow();
        assertEquals("GET", okTrace.method());
        assertEquals("/api/billing/invoices/inv-99", okTrace.path());
        assertEquals("/api/billing/invoices/:id", okTrace.matchedRoute());
        assertEquals("billing", okTrace.feature());
        assertEquals("jwt", okTrace.capability());
        assertEquals(200, okTrace.status());
        assertEquals("ok", okTrace.outcome());
        assertNull(okTrace.errorType());
        assertNull(okTrace.errorMessage());
        assertFalse(okTrace.toString().contains("query-secret"));
        assertFalse(okTrace.toString().contains("good-token"));
        assertFalse(okTrace.toString().contains("cookie-secret"));

        String nestedId = t.get("/api/billing/v2/health").expect(200).header("X-Request-Id");
        RequestTrace nestedTrace = recorder.byRequestId(nestedId).orElseThrow();
        assertEquals("/api/billing/v2/health", nestedTrace.matchedRoute());
        assertEquals("billing", nestedTrace.feature());

        String unauthId = t.get("/api/billing/invoices/inv-1").expect(401).header("X-Request-Id");
        RequestTrace unauthTrace = recorder.byRequestId(unauthId).orElseThrow();
        assertEquals(401, unauthTrace.status());
        assertEquals("/api/billing/invoices/:id", unauthTrace.matchedRoute());
        assertEquals("billing", unauthTrace.feature());
        assertEquals("jwt", unauthTrace.capability());
        assertEquals("client_error", unauthTrace.outcome());
        assertEquals("HttpException", unauthTrace.errorType());
        assertEquals("Missing bearer token", unauthTrace.errorMessage());

        String forbiddenId =
                t.get("/api/billing/invoices/inv-1")
                        .bearer("forbidden")
                        .expect(403)
                        .header("X-Request-Id");
        RequestTrace forbiddenTrace = recorder.byRequestId(forbiddenId).orElseThrow();
        assertEquals(403, forbiddenTrace.status());
        assertEquals("/api/billing/invoices/:id", forbiddenTrace.matchedRoute());
        assertEquals("billing", forbiddenTrace.feature());
        assertEquals("jwt", forbiddenTrace.capability());
        assertEquals("client_error", forbiddenTrace.outcome());

        String loginId =
                t.post("/api/billing/login")
                        .json(new LoginRequest("body-secret-pwd"))
                        .expect(200)
                        .header("X-Request-Id");
        RequestTrace loginTrace = recorder.byRequestId(loginId).orElseThrow();
        assertFalse(loginTrace.toString().contains("body-secret-pwd"));

        String conflictId = t.get("/api/billing/conflict").expect(409).header("X-Request-Id");
        RequestTrace conflictTrace = recorder.byRequestId(conflictId).orElseThrow();
        assertEquals(409, conflictTrace.status());
        assertEquals("BillingConflict", conflictTrace.errorType());
        assertEquals("already paid", conflictTrace.errorMessage());

        String outageId = t.get("/api/billing/outage").expect(502).header("X-Request-Id");
        RequestTrace outageTrace = recorder.byRequestId(outageId).orElseThrow();
        assertEquals(502, outageTrace.status());
        assertEquals("UpstreamOutage", outageTrace.errorType());
        assertNull(outageTrace.errorMessage());

        String crashId = t.get("/api/billing/crash").expect(500).header("X-Request-Id");
        RequestTrace crashTrace = recorder.byRequestId(crashId).orElseThrow();
        assertEquals(500, crashTrace.status());
        assertEquals("server_error", crashTrace.outcome());
        assertEquals("IllegalStateException", crashTrace.errorType());
        assertNull(crashTrace.errorMessage());

        String notFoundId = t.get("/does/not/exist").expect(404).header("X-Request-Id");
        RequestTrace notFoundTrace = recorder.byRequestId(notFoundId).orElseThrow();
        assertEquals(404, notFoundTrace.status());
        assertNull(notFoundTrace.matchedRoute());
        assertNull(notFoundTrace.feature());
        assertNull(notFoundTrace.capability());
        assertEquals("NoRoute", notFoundTrace.errorType());

        t.call("DELETE", "/api/billing/v2/health").expect(405);
        t.options("/api/billing/v2/health").expect(204);
    }

    @Test
    void includeErrorMessagesSanitizesControlCharsAndCapsLength() {
        FlightRecorder recorder = FlightRecorder.create().includeErrorMessages(true);
        App app = Jolt.create();
        app.use(RequestId.middleware());
        app.use(recorder.middleware());
        app.get(
                "/boom",
                (req, res) -> {
                    throw new IllegalStateException("line1\r\nline2\t" + "x".repeat(250));
                });

        String id = JoltTest.of(app).get("/a%0Ab").expect(404).header("X-Request-Id");
        RequestTrace pathTrace = recorder.byRequestId(id).orElseThrow();
        assertFalse(pathTrace.path().contains("\n"));
        assertEquals("/a b", pathTrace.path());

        String boomId = JoltTest.of(app).get("/boom").expect(500).header("X-Request-Id");
        RequestTrace boomTrace = recorder.byRequestId(boomId).orElseThrow();
        assertEquals(500, boomTrace.status());
        assertNotNull(boomTrace.errorMessage());
        assertFalse(boomTrace.errorMessage().contains("\r"));
        assertFalse(boomTrace.errorMessage().contains("\n"));
        assertEquals(200, boomTrace.errorMessage().length());
        assertTrue(boomTrace.errorMessage().startsWith("line1  line2 "));
        assertTrue(boomTrace.errorMessage().endsWith("..."));
    }

    @Test
    void startLifecycleRunsUnwindsStopsInReverseAndRejectsListenWhileActive() throws Exception {
        List<String> events = new ArrayList<>();
        App app = Jolt.create();
        app.lifecycle(() -> events.add("a+"), () -> events.add("a-"));
        app.lifecycle(() -> events.add("b+"), () -> events.add("b-"));
        app.get("/ping", (req, res) -> res.text("pong"));

        AutoCloseable lifecycle = app.startLifecycle();
        assertEquals(List.of("a+", "b+"), events);
        JoltTest.of(app).get("/ping").expect(200).body("pong");

        assertThrows(IllegalStateException.class, () -> app.listen(0));
        assertThrows(IllegalStateException.class, app::startLifecycle);
        assertThrows(IllegalStateException.class, () -> app.onStart(() -> {}));

        lifecycle.close();
        lifecycle.close();
        assertEquals(List.of("a+", "b+", "b-", "a-"), events);

        try (Server server = app.listen(0)) {
            assertEquals(List.of("a+", "b+", "b-", "a-", "a+", "b+"), events);
            assertTrue(server.port() > 0);
        }
        assertEquals(List.of("a+", "b+", "b-", "a-", "a+", "b+", "b-", "a-"), events);

        List<String> failingEvents = new ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean failStart =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        App failing = Jolt.create();
        failing.lifecycle(() -> failingEvents.add("x+"), () -> failingEvents.add("x-"));
        failing.onStop(() -> failingEvents.add("plain-stop"));
        failing.lifecycle(
                () -> {
                    if (failStart.get()) {
                        throw new IllegalStateException("start boom");
                    }
                },
                () -> failingEvents.add("y-"));

        assertThrows(IllegalStateException.class, failing::startLifecycle);
        assertEquals(List.of("x+", "plain-stop", "x-"), failingEvents);
        failing.onStart(() -> failingEvents.add("recovered"));
        failStart.set(false);
        failing.startLifecycle().close();
        assertTrue(failingEvents.contains("recovered"));
    }
}
