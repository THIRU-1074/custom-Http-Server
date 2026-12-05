package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.internal.json.Json;
import in.jolt.test.JoltTest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import org.junit.jupiter.api.Test;

class LoggerJsonTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-06-01T12:34:56.789Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);

    private static final class Capture implements System.Logger {
        final List<String> lines = new ArrayList<>();

        @Override
        public String getName() {
            return "capture";
        }

        @Override
        public boolean isLoggable(Level level) {
            return true;
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
            lines.add(msg);
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String format, Object... params) {
            lines.add(format);
        }
    }

    private static Map<String, Object> parseLine(String line) {
        assertFalse(line.contains("\n"), "NDJSON entry must not contain LF: " + line);
        assertFalse(line.contains("\r"), "NDJSON entry must not contain CR: " + line);
        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = assertInstanceOf(Map.class, Json.parse(line));
        return parsed;
    }

    @Test
    void emitsValidSingleLineJsonWithRouteAndFixedTimestamp() {
        Capture log = new Capture();
        App app = Jolt.create();
        app.use(Logger.json(log, FIXED_CLOCK));
        app.get("/users/:id", (req, res) -> res.text("user-" + req.param("id")));

        JoltTest.of(app).get("/users/42").expect(200).body("user-42");

        assertEquals(1, log.lines.size());
        Map<String, Object> entry = parseLine(log.lines.get(0));
        assertEquals(FIXED_INSTANT.toString(), entry.get("ts"));
        assertEquals("GET", entry.get("method"));
        assertEquals("/users/42", entry.get("path"));
        assertEquals("/users/:id", entry.get("route"));
        assertFalse(entry.containsKey("feature"));
        assertEquals(200L, entry.get("status"));
        assertTrue(((Number) entry.get("durationMs")).longValue() >= 0L);
        assertFalse(entry.containsKey("requestId"));
        assertFalse(entry.containsKey("errorType"));
    }

    @Test
    void includesFeatureForFeatureRoutesAndOmitsRouteWhenUnmatched() {
        Capture log = new Capture();
        App app = Jolt.create();
        app.use(Logger.json(log, FIXED_CLOCK));
        app.feature(
                new Feature() {
                    @Override
                    public String name() {
                        return "orders";
                    }

                    @Override
                    public String basePath() {
                        return "/orders";
                    }

                    @Override
                    public void register(FeatureContext ctx) {
                        ctx.routes().get("/:id", (req, res) -> res.text(req.param("id")));
                    }
                });

        JoltTest t = JoltTest.of(app);
        t.get("/orders/99").expect(200);
        t.get("/missing").expect(404);

        assertEquals(2, log.lines.size());

        Map<String, Object> matched = parseLine(log.lines.get(0));
        assertEquals("/orders/99", matched.get("path"));
        assertEquals("/orders/:id", matched.get("route"));
        assertEquals("orders", matched.get("feature"));
        assertEquals(200L, matched.get("status"));
        assertFalse(matched.containsKey("errorType"));

        Map<String, Object> unmatched = parseLine(log.lines.get(1));
        assertEquals("/missing", unmatched.get("path"));
        assertFalse(unmatched.containsKey("route"));
        assertFalse(unmatched.containsKey("feature"));
        assertEquals(404L, unmatched.get("status"));
        assertFalse(unmatched.containsKey("errorType"));
    }

    @Test
    void includesRequestIdOnlyWhenRequestIdMiddlewareIsInstalled() {
        Capture withIdLog = new Capture();
        App withId = Jolt.create();
        withId.use(RequestId.middleware());
        withId.use(Logger.json(withIdLog, FIXED_CLOCK));
        withId.get("/ping", (req, res) -> res.text("pong"));
        JoltTest.of(withId).get("/ping").header("X-Request-Id", "req-abc-1").expect(200);

        Map<String, Object> withEntry = parseLine(withIdLog.lines.get(0));
        assertEquals("req-abc-1", withEntry.get("requestId"));

        Capture withoutIdLog = new Capture();
        App withoutId = Jolt.create();
        withoutId.use(Logger.json(withoutIdLog, FIXED_CLOCK));
        withoutId.get("/ping", (req, res) -> res.text("pong"));
        JoltTest.of(withoutId).get("/ping").header("X-Request-Id", "ignored").expect(200);

        Map<String, Object> withoutEntry = parseLine(withoutIdLog.lines.get(0));
        assertFalse(withoutEntry.containsKey("requestId"));
    }

    @Test
    void errorTypeRecordedFor5xxErrorsAndOmittedFor4xxAndMapped4xx() {
        Capture log = new Capture();
        App app = Jolt.create();
        app.use(Logger.json(log, FIXED_CLOCK));
        app.onError(IllegalArgumentException.class, e -> Reply.status(400, "bad input"));
        app.onError(UnsupportedOperationException.class, e -> Reply.status(502, "bad gateway"));
        app.get(
                "/boom",
                (req, res) -> {
                    throw new IllegalStateException("db password=hunter2");
                });
        app.get(
                "/http503",
                (req, res) -> {
                    throw new HttpException(503, "maintenance");
                });
        app.get(
                "/mapped502",
                (req, res) -> {
                    throw new UnsupportedOperationException("upstream down");
                });
        app.get(
                "/anon500",
                (req, res) -> {
                    throw new RuntimeException("anon") {};
                });
        app.get(
                "/http404",
                (req, res) -> {
                    throw new HttpException(404, "missing");
                });
        app.get(
                "/mapped400",
                (req, res) -> {
                    throw new IllegalArgumentException("bad field");
                });

        JoltTest t = JoltTest.of(app);
        t.get("/boom").expect(500);
        t.get("/http503").expect(503);
        t.get("/mapped502").expect(502);
        t.get("/anon500").expect(500);
        t.get("/http404").expect(404);
        t.get("/mapped400").expect(400);

        assertEquals(6, log.lines.size());

        Map<String, Object> boom = parseLine(log.lines.get(0));
        assertEquals(500L, boom.get("status"));
        assertEquals("IllegalStateException", boom.get("errorType"));

        Map<String, Object> http503 = parseLine(log.lines.get(1));
        assertEquals(503L, http503.get("status"));
        assertEquals("HttpException", http503.get("errorType"));

        Map<String, Object> mapped502 = parseLine(log.lines.get(2));
        assertEquals(502L, mapped502.get("status"));
        assertEquals("UnsupportedOperationException", mapped502.get("errorType"));

        Map<String, Object> anon500 = parseLine(log.lines.get(3));
        assertEquals(500L, anon500.get("status"));
        String anonType = (String) anon500.get("errorType");
        assertTrue(anonType != null && !anonType.isEmpty() && anonType.contains("LoggerJsonTest"));

        Map<String, Object> http404 = parseLine(log.lines.get(4));
        assertEquals(404L, http404.get("status"));
        assertFalse(http404.containsKey("errorType"));

        Map<String, Object> mapped400 = parseLine(log.lines.get(5));
        assertEquals(400L, mapped400.get("status"));
        assertFalse(mapped400.containsKey("errorType"));
    }

    @Test
    void neverLogsQueryHeadersCookiesOrBody() {
        Capture log = new Capture();
        App app = Jolt.create();
        app.use(Logger.json(log, FIXED_CLOCK));
        app.post("/login", (req, res) -> res.text("token-secret-res"));

        JoltTest.of(app)
                .post("/login?apiKey=secretQuery123&mode=debug")
                .header("Authorization", "Bearer top-secret-jwt")
                .header("Cookie", "session=cookieSecret456")
                .text("password=bodySecret789")
                .expect(200);

        String line = log.lines.get(0);
        assertFalse(line.contains("secretQuery123"));
        assertFalse(line.contains("apiKey"));
        assertFalse(line.contains("top-secret-jwt"));
        assertFalse(line.contains("Authorization"));
        assertFalse(line.contains("cookieSecret456"));
        assertFalse(line.contains("bodySecret789"));
        assertFalse(line.contains("token-secret-res"));

        Map<String, Object> entry = parseLine(line);
        assertEquals("/login", entry.get("path"));
    }

    @Test
    void sanitizesControlCharactersAndEscapesJsonStrings() {
        Capture log = new Capture();
        App app = Jolt.create();
        app.use(Logger.json(log, FIXED_CLOCK));
        app.get("/safe\"quote", (req, res) -> res.text("ok"));

        JoltTest.of(app).get("/a%0A%0D%E2%80%A8%E2%80%A9%C2%85b").send();
        JoltTest.of(app).call("G\nE\r" + (char) 0x2028 + "T", "/safe\"quote").send();
        JoltTest.of(app).get("/safe\"quote").expect(200);

        assertEquals(3, log.lines.size());
        Map<String, Object> first = parseLine(log.lines.get(0));
        assertEquals("/a?????b", first.get("path"));

        Map<String, Object> second = parseLine(log.lines.get(1));
        assertEquals("G?E??T", second.get("method"));
        assertEquals("/safe\"quote", second.get("path"));
        assertNull(second.get("route"));

        Map<String, Object> third = parseLine(log.lines.get(2));
        assertEquals("/safe\"quote", third.get("path"));
        assertEquals("/safe\"quote", third.get("route"));
    }

    @Test
    void exceptionsPropagateAndDefaultClockProducesValidIsoTimestamp() {
        Capture log = new Capture();
        Middleware mw = Logger.json(log);
        Request req =
                new Request(
                        "GET",
                        "/err",
                        "secret=1",
                        Map.of(),
                        null,
                        JoltConfig.defaults().jsonMapper());
        assertThrows(
                IllegalStateException.class,
                () ->
                        mw.handle(
                                req,
                                new Response(null),
                                () -> {
                                    throw new IllegalStateException("fail");
                                }));
        Map<String, Object> entry = parseLine(log.lines.get(0));
        Instant.parse((String) entry.get("ts"));
        assertEquals(500L, entry.get("status"));
        assertEquals("IllegalStateException", entry.get("errorType"));

        App app = Jolt.create();
        app.use(Logger.json());
        app.get("/ok", (r, s) -> s.text("ok"));
        JoltTest.of(app).get("/ok").expect(200);
    }
}
