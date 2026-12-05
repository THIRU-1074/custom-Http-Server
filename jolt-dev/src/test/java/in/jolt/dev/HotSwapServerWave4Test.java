package in.jolt.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.JsonMapper;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class HotSwapServerWave4Test {

    private static final JsonMapper JSON = JoltConfig.defaults().jsonMapper();
    private static final String SECRET_BEARER = "sekret-bearer-123";
    private static final String SECRET_COOKIE = "cookie-secret-456";
    private static final String SECRET_API_KEY = "apikey-secret-789";
    private static final String SECRET_PASSWORD = "hunter2-secret";

    @TempDir Path tempDir;

    private final HttpClient http =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    public static final class Fixture {
        static volatile String jdbcUrl;
        static final AtomicInteger TICKS = new AtomicInteger();
        static volatile CountDownLatch slowEntered = new CountDownLatch(1);
        static volatile CountDownLatch slowRelease = new CountDownLatch(1);

        private Fixture() {}

        public static App app() {
            App app = Jolt.create();
            app.get("/hello", (req, res) -> res.text("hi"));
            app.get("/items/:id", (req, res) -> res.json(Map.of("name", "item")));
            app.get("/clock", (req, res) -> res.json(Map.of("now", Dev.clock().instant())));
            app.post(
                    "/todos",
                    (req, res) -> {
                        Map<?, ?> in = req.body(Map.class);
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("id", 7);
                        out.put("title", in.get("title"));
                        out.put("done", false);
                        out.put("count", 3);
                        out.put("createdAt", Instant.now().toString());
                        out.put("password", in.get("password"));
                        out.put("ref", "123e4567-e89b-12d3-a456-426614174000");
                        res.status(201).json(out);
                    });
            app.get(
                    "/me",
                    (req, res) -> {
                        String auth = req.header("Authorization");
                        if (auth == null || !auth.startsWith("Bearer ")) {
                            res.status(401).json(Map.of("error", "unauthorized"));
                            return;
                        }
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("user", "ada");
                        out.put("admin", true);
                        out.put("token", "issued-token-value");
                        res.json(out);
                    });
            app.post(
                    "/db/rows",
                    (req, res) -> {
                        sql("INSERT INTO rows(name) VALUES (?)", req.query("name"));
                        res.status(201).text("ok");
                    });
            app.put(
                    "/db/rows/:id",
                    (req, res) -> {
                        sql(
                                "UPDATE rows SET name = ? WHERE id = "
                                        + Long.parseLong(req.param("id")),
                                req.query("name"));
                        res.text("ok");
                    });
            app.delete(
                    "/db/rows/:id",
                    (req, res) -> {
                        sql("DELETE FROM rows WHERE id = " + Long.parseLong(req.param("id")), null);
                        res.text("ok");
                    });
            app.every("tick", Duration.ofHours(1), TICKS::incrementAndGet);
            app.every(
                    "boom",
                    Duration.ofHours(1),
                    () -> {
                        throw new IllegalStateException("kaput\nline2");
                    });
            app.every(
                    "slow",
                    Duration.ofHours(1),
                    () -> {
                        slowEntered.countDown();
                        try {
                            slowRelease.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
            return app;
        }

        private static void sql(String sql, String param) throws Exception {
            try (Connection c = DriverManager.getConnection(jdbcUrl);
                    PreparedStatement ps = c.prepareStatement(sql)) {
                if (param != null) {
                    ps.setString(1, param);
                }
                ps.executeUpdate();
            }
        }
    }

    @Test
    void stateSnapshotDiffRestoreAndValidation() throws Exception {
        Path db = tempDir.resolve("app.db");
        Fixture.jdbcUrl = "jdbc:sqlite:" + db.toAbsolutePath();
        try (Connection c = DriverManager.getConnection(Fixture.jdbcUrl);
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE rows(id INTEGER PRIMARY KEY, name TEXT)");
            st.execute("INSERT INTO rows(name) VALUES ('a'), ('b')");
        }
        try (HotSwapServer server = start(options().stateDatabase(Fixture.jdbcUrl))) {
            int port = server.port();
            assertEquals(
                    List.of(), json(send(port, "GET", "/_jolt/dev/state", null)).get("snapshots"));

            HttpResponse<String> snap =
                    send(port, "POST", "/_jolt/dev/state/snapshot?name=base", null);
            assertEquals(200, snap.statusCode(), snap.body());
            assertEquals("base", json(snap).get("name"));
            assertEquals(List.of("base"), json(snap).get("snapshots"));

            assertEquals(201, send(port, "POST", "/db/rows?name=c", null).statusCode());
            assertEquals(200, send(port, "PUT", "/db/rows/1?name=z", null).statusCode());
            assertEquals(200, send(port, "DELETE", "/db/rows/2", null).statusCode());

            Map<?, ?> diff = json(send(port, "GET", "/_jolt/dev/state/diff?since=base", null));
            assertEquals(false, diff.get("empty"));
            Map<?, ?> table = (Map<?, ?>) ((List<?>) diff.get("tables")).get(0);
            assertEquals("rows", table.get("table"));
            assertEquals(1L, ((Number) table.get("added")).longValue());
            assertEquals(1L, ((Number) table.get("removed")).longValue());
            assertEquals(1L, ((Number) table.get("updated")).longValue());

            HttpResponse<String> restored =
                    send(port, "POST", "/_jolt/dev/state/restore?name=base", null);
            assertEquals(200, restored.statusCode(), restored.body());
            assertEquals("base", json(restored).get("restored"));
            assertEquals(
                    true,
                    json(send(port, "GET", "/_jolt/dev/state/diff?since=base", null)).get("empty"));

            assertEquals(400, send(port, "POST", "/_jolt/dev/state/snapshot", null).statusCode());
            assertEquals(
                    400,
                    send(port, "POST", "/_jolt/dev/state/snapshot?name=bad%20name", null)
                            .statusCode());
            assertEquals(
                    400,
                    send(port, "POST", "/_jolt/dev/state/snapshot?name=..%2Fx", null).statusCode());
            assertEquals(400, send(port, "GET", "/_jolt/dev/state/diff", null).statusCode());
            assertEquals(
                    404, send(port, "GET", "/_jolt/dev/state/diff?since=nope", null).statusCode());
            assertEquals(
                    404,
                    send(port, "POST", "/_jolt/dev/state/restore?name=nope", null).statusCode());
        }
        assertThrows(
                IllegalArgumentException.class, () -> options().stateDatabase("jdbc:h2:mem:x"));
        for (String memory :
                List.of(
                        "jdbc:sqlite::memory:",
                        "jdbc:sqlite:",
                        "jdbc:sqlite:file:x?mode=memory&cache=shared")) {
            assertThrows(IllegalArgumentException.class, () -> options().stateDatabase(memory));
        }
    }

    @Test
    void devEndpointsRejectForeignOriginHostAndNonJsonBodies() throws Exception {
        Dev.clock().reset();
        try (HotSwapServer server =
                start(options().enableFaults().enableClock().enableMcp().capture(5))) {
            int port = server.port();
            String id =
                    send(port, "GET", "/hello", null)
                            .headers()
                            .firstValue("X-Request-Id")
                            .orElseThrow();
            String fault = "{\"path\":\"/hello\",\"status\":500}";
            String[][] routes = {
                {"GET", "/_jolt/dev/status", null},
                {"POST", "/_jolt/dev/reload", null},
                {"GET", "/_jolt/dev/traces", null},
                {"GET", "/_jolt/dev/traces/" + id + "/test", null},
                {"POST", "/_jolt/dev/faults", fault},
                {"GET", "/_jolt/dev/faults", null},
                {"POST", "/_jolt/dev/clock", "{\"reset\":true}"},
                {"POST", "/_jolt/dev/mcp", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"}
            };
            for (String[] r : routes) {
                for (String origin :
                        List.of("http://evil.example", "null", "http://127.0.0.1.evil.io")) {
                    HttpResponse<String> res = send(port, r[0], r[1], r[2], "Origin", origin);
                    assertEquals(403, res.statusCode(), r[1] + " " + origin + " -> " + res.body());
                    assertTrue(
                            res.headers().firstValue("Content-Type").orElse("").contains("json"),
                            res.headers().map() + " " + res.body());
                }
                HttpResponse<String> local =
                        send(port, r[0], r[1], r[2], "Origin", "http://localhost:3000");
                assertTrue(local.statusCode() < 400, r[1] + " -> " + local.body());
                assertTrue(
                        raw(port, r[0], r[1], "evil.example:" + port, "application/json", r[2])
                                .contains(" 403"),
                        r[1]);
            }
            assertEquals(
                    1,
                    ((List<?>) json(send(port, "GET", "/_jolt/dev/faults", null)).get("faults"))
                            .size());
            assertEquals(200, send(port, "DELETE", "/_jolt/dev/faults", null).statusCode());
            for (String host : List.of("localhost", "127.0.0.1", "[::1]", "LOCALHOST")) {
                String status =
                        raw(port, "GET", "/_jolt/dev/status", host + ":" + port, null, null);
                assertTrue(status.contains(" 200"), host + " -> " + status);
            }
            assertTrue(raw(port, "GET", "/hello", "evil.example", null, null).contains(" 200"));
            String local = "127.0.0.1:" + port;
            assertTrue(
                    raw(port, "POST", "/_jolt/dev/faults", local, "text/plain", fault)
                            .contains(" 415"));
            assertTrue(raw(port, "POST", "/_jolt/dev/faults", local, null, fault).contains(" 415"));
        } finally {
            Dev.clock().reset();
        }
    }

    @Test
    void disabledDevPlaneEndpointsReturn404() throws Exception {
        try (HotSwapServer server = start(options())) {
            int port = server.port();
            assertEquals(404, send(port, "GET", "/_jolt/dev/state", null).statusCode());
            assertEquals(404, send(port, "GET", "/_jolt/dev/clock", null).statusCode());
            assertEquals(404, send(port, "GET", "/_jolt/dev/tasks", null).statusCode());
            assertEquals(404, send(port, "GET", "/_jolt/dev/faults", null).statusCode());
            HttpResponse<String> hello = send(port, "GET", "/hello", null);
            assertEquals(200, hello.statusCode());
            assertTrue(hello.headers().firstValue("X-Request-Id").isEmpty());
            assertEquals(404, send(port, "GET", "/_jolt/dev/traces/abc/test", null).statusCode());
        }
    }

    @Test
    void clockAdvanceSetResetAndInvalidBodies() throws Exception {
        Dev.clock().reset();
        try (HotSwapServer server = start(options().enableClock())) {
            int port = server.port();
            Map<?, ?> initial = json(send(port, "GET", "/_jolt/dev/clock", null));
            assertEquals(0L, ((Number) initial.get("offsetMs")).longValue());
            Instant.parse((String) initial.get("now"));

            Instant before = Instant.now();
            Map<?, ?> advanced =
                    json(send(port, "POST", "/_jolt/dev/clock", "{\"advance\":\"PT15M\"}"));
            assertEquals(900_000L, ((Number) advanced.get("offsetMs")).longValue());
            Instant appNow =
                    Instant.parse((String) json(send(port, "GET", "/clock", null)).get("now"));
            assertFalse(appNow.isBefore(before.plus(Duration.ofMinutes(15))));

            Map<?, ?> set =
                    json(
                            send(
                                    port,
                                    "POST",
                                    "/_jolt/dev/clock",
                                    "{\"set\":\"2030-01-01T00:00:00Z\"}"));
            assertTrue(((String) set.get("now")).startsWith("2030-01-01T00:0"), set.toString());

            Map<?, ?> reset = json(send(port, "POST", "/_jolt/dev/clock", "{\"reset\":true}"));
            assertEquals(0L, ((Number) reset.get("offsetMs")).longValue());

            for (String bad :
                    List.of(
                            "{}",
                            "not json",
                            "[1]",
                            "{\"advance\":\"15m\"}",
                            "{\"advance\":15}",
                            "{\"advance\":\"PT1M\",\"reset\":true}",
                            "{\"reset\":false}",
                            "{\"set\":\"tomorrow\"}",
                            "{\"advance\":\"PT2562047788015215H\"}",
                            "{\"speed\":2}",
                            "{\"set\":\"+1000000000-12-31T23:59:59.999999999Z\"}",
                            "{\"set\":\"1000-01-01T00:00:00Z\"}",
                            "{\"advance\":\"PT8767000H\"}",
                            "{\"advance\":\"-PT8767000H\"}")) {
                HttpResponse<String> res = send(port, "POST", "/_jolt/dev/clock", bad);
                assertEquals(400, res.statusCode(), bad + " -> " + res.body());
                assertTrue(res.headers().firstValue("Content-Type").orElse("").contains("json"));
            }
            assertEquals(0L, Dev.clock().offset().toMillis());
            assertEquals(200, send(port, "GET", "/_jolt/dev/clock", null).statusCode());
            assertEquals(
                    200,
                    send(port, "POST", "/_jolt/dev/clock", "{\"advance\":\"PT8765000H\"}")
                            .statusCode());
            HttpResponse<String> notJson =
                    send(
                            port,
                            "POST",
                            "/_jolt/dev/clock",
                            "{\"reset\":true}",
                            "Content-Type",
                            "text/plain");
            assertEquals(415, notJson.statusCode(), notJson.body());
        } finally {
            Dev.clock().reset();
        }
    }

    @Test
    void tasksListRunUnknownFailingAndAlreadyRunning() throws Exception {
        Fixture.slowEntered = new CountDownLatch(1);
        Fixture.slowRelease = new CountDownLatch(1);
        try (HotSwapServer server = start(options().enableTasks())) {
            int port = server.port();
            assertEquals(
                    List.of("boom", "slow", "tick"),
                    json(send(port, "GET", "/_jolt/dev/tasks", null)).get("tasks"));

            int ticks = Fixture.TICKS.get();
            HttpResponse<String> run = send(port, "POST", "/_jolt/dev/tasks/tick/run", null);
            assertEquals(200, run.statusCode(), run.body());
            assertEquals("tick", json(run).get("name"));
            assertEquals(true, json(run).get("ok"));
            assertNotNull(json(run).get("durationMs"));
            assertEquals(ticks + 1, Fixture.TICKS.get());

            assertEquals(404, send(port, "POST", "/_jolt/dev/tasks/nope/run", null).statusCode());

            HttpResponse<String> boom = send(port, "POST", "/_jolt/dev/tasks/boom/run", null);
            assertEquals(500, boom.statusCode());
            assertEquals(false, json(boom).get("ok"));
            String error = (String) json(boom).get("error");
            assertTrue(error.startsWith("java.lang.IllegalStateException: kaput"), error);
            assertFalse(error.contains("\n"));

            CompletableFuture<HttpResponse<String>> slow =
                    sendAsync(port, "POST", "/_jolt/dev/tasks/slow/run");
            assertTrue(Fixture.slowEntered.await(5, TimeUnit.SECONDS));
            assertEquals(409, send(port, "POST", "/_jolt/dev/tasks/slow/run", null).statusCode());
            Fixture.slowRelease.countDown();
            assertEquals(200, slow.get(5, TimeUnit.SECONDS).statusCode());
        } finally {
            Fixture.slowRelease.countDown();
        }
    }

    @Test
    void faultStatusInjectionExpiresAfterCountAndShowsInTraces() throws Exception {
        try (HotSwapServer server = start(options().enableFaults())) {
            int port = server.port();
            HttpResponse<String> created =
                    send(
                            port,
                            "POST",
                            "/_jolt/dev/faults",
                            "{\"path\":\"/hello\",\"status\":503,\"count\":2}");
            assertEquals(201, created.statusCode(), created.body());
            String id = (String) json(created).get("id");
            assertNotNull(id);
            assertEquals(2L, ((Number) json(created).get("remaining")).longValue());

            for (int i = 0; i < 2; i++) {
                HttpResponse<String> res = send(port, "GET", "/hello", null);
                assertEquals(503, res.statusCode());
                assertEquals("Injected fault", json(res).get("error"));
                assertEquals(id, json(res).get("faultId"));
            }
            assertEquals("hi", send(port, "GET", "/hello", null).body());
            assertEquals(
                    List.of(), json(send(port, "GET", "/_jolt/dev/faults", null)).get("faults"));

            List<?> traces =
                    JSON.read(
                            send(port, "GET", "/_jolt/dev/traces?status=503", null)
                                    .body()
                                    .getBytes(StandardCharsets.UTF_8),
                            List.class);
            assertEquals(2, traces.size());
        }
    }

    @Test
    void faultLatencyAndMethodPrefixMatching() throws Exception {
        try (HotSwapServer server = start(options().enableFaults())) {
            int port = server.port();
            assertEquals(
                    201,
                    send(
                                    port,
                                    "POST",
                                    "/_jolt/dev/faults",
                                    "{\"path\":\"/hello\",\"latencyMs\":300}")
                            .statusCode());
            long t0 = System.nanoTime();
            HttpResponse<String> slow = send(port, "GET", "/hello", null);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertEquals(200, slow.statusCode());
            assertEquals("hi", slow.body());
            assertTrue(elapsedMs >= 300, "elapsed " + elapsedMs);

            assertEquals(
                    201,
                    send(
                                    port,
                                    "POST",
                                    "/_jolt/dev/faults",
                                    "{\"method\":\"POST\",\"path\":\"/items/*\",\"status\":418,\"count\":5}")
                            .statusCode());
            assertEquals(200, send(port, "GET", "/items/1", null).statusCode());
            assertEquals(418, send(port, "POST", "/items/1", null).statusCode());
            assertEquals(418, send(port, "POST", "/items", null).statusCode());
            assertEquals(404, send(port, "POST", "/itemsx", null).statusCode());
            assertEquals(
                    3L,
                    ((Number)
                                    ((Map<?, ?>)
                                                    ((List<?>)
                                                                    json(send(
                                                                                    port,
                                                                                    "GET",
                                                                                    "/_jolt/dev/faults",
                                                                                    null))
                                                                            .get("faults"))
                                                            .get(0))
                                            .get("remaining"))
                            .longValue());
        }
    }

    @Test
    void faultDeleteOneAllLimitAndValidation() throws Exception {
        try (HotSwapServer server = start(options().enableFaults())) {
            int port = server.port();
            String id =
                    (String)
                            json(send(
                                            port,
                                            "POST",
                                            "/_jolt/dev/faults",
                                            "{\"path\":\"/hello\",\"status\":500}"))
                                    .get("id");
            assertEquals(200, send(port, "DELETE", "/_jolt/dev/faults/" + id, null).statusCode());
            assertEquals(404, send(port, "DELETE", "/_jolt/dev/faults/" + id, null).statusCode());
            assertEquals("hi", send(port, "GET", "/hello", null).body());

            for (int i = 0; i < DevFaults.MAX_ACTIVE; i++) {
                assertEquals(
                        201,
                        send(
                                        port,
                                        "POST",
                                        "/_jolt/dev/faults",
                                        "{\"path\":\"/x" + i + "\",\"status\":500}")
                                .statusCode());
            }
            assertEquals(
                    409,
                    send(port, "POST", "/_jolt/dev/faults", "{\"path\":\"/over\",\"status\":500}")
                            .statusCode());
            HttpResponse<String> cleared = send(port, "DELETE", "/_jolt/dev/faults", null);
            assertEquals(32L, ((Number) json(cleared).get("cleared")).longValue());
            assertEquals(
                    List.of(), json(send(port, "GET", "/_jolt/dev/faults", null)).get("faults"));

            for (String bad :
                    List.of(
                            "{\"status\":500}",
                            "{\"path\":\"/a\"}",
                            "{\"path\":\"/a\",\"status\":200}",
                            "{\"path\":\"/a\",\"latencyMs\":30001}",
                            "{\"path\":\"/a\",\"status\":500,\"count\":0}",
                            "{\"path\":\"/a*\",\"status\":500}",
                            "{\"path\":\"a\",\"status\":500}",
                            "{\"path\":\"/_jolt/dev/status\",\"status\":500}",
                            "{\"path\":\"/a\",\"status\":500,\"method\":\"get\"}",
                            "{\"path\":\"/a\",\"status\":500,\"extra\":1}",
                            "nope")) {
                HttpResponse<String> res = send(port, "POST", "/_jolt/dev/faults", bad);
                assertEquals(400, res.statusCode(), bad + " -> " + res.body());
                assertTrue(res.headers().firstValue("Content-Type").orElse("").contains("json"));
            }
        }
    }

    @Test
    void concurrentRequestsNeverConsumeMoreThanCount() throws Exception {
        try (HotSwapServer server = start(options().enableFaults())) {
            int port = server.port();
            assertEquals(
                    201,
                    send(
                                    port,
                                    "POST",
                                    "/_jolt/dev/faults",
                                    "{\"path\":\"/hello\",\"status\":503,\"count\":5}")
                            .statusCode());
            List<CompletableFuture<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                calls.add(sendAsync(port, "GET", "/hello"));
            }
            int faulted = 0;
            int ok = 0;
            for (CompletableFuture<HttpResponse<String>> call : calls) {
                int status = call.get(10, TimeUnit.SECONDS).statusCode();
                if (status == 503) {
                    faulted++;
                } else if (status == 200) {
                    ok++;
                }
            }
            assertEquals(5, faulted);
            assertEquals(19, ok);
        }
    }

    @Test
    void captureRedactsSecretsAndGeneratesCompilingPassingTests() throws Exception {
        try (HotSwapServer server = start(options().capture(10))) {
            int port = server.port();
            HttpResponse<String> post =
                    send(
                            port,
                            "POST",
                            "/todos?x=1",
                            "{\"title\":\"x \\\"q\\\" \\u00e9\",\"password\":\""
                                    + SECRET_PASSWORD
                                    + "\"}",
                            "Content-Type",
                            "application/json",
                            "Authorization",
                            "Bearer " + SECRET_BEARER,
                            "Cookie",
                            "sid=" + SECRET_COOKIE,
                            "X-Api-Key",
                            SECRET_API_KEY,
                            "Idempotency-Key",
                            "idem-1");
            assertEquals(201, post.statusCode(), post.body());
            String postId = post.headers().firstValue("X-Request-Id").orElseThrow();

            HttpResponse<String> me =
                    send(port, "GET", "/me", null, "Authorization", "Bearer " + SECRET_BEARER);
            assertEquals(200, me.statusCode());
            String meId = me.headers().firstValue("X-Request-Id").orElseThrow();

            List<?> traces =
                    JSON.read(
                            send(port, "GET", "/_jolt/dev/traces?requestId=" + postId, null)
                                    .body()
                                    .getBytes(StandardCharsets.UTF_8),
                            List.class);
            assertEquals(1, traces.size());

            HttpResponse<String> postTest =
                    send(port, "GET", "/_jolt/dev/traces/" + postId + "/test", null);
            assertEquals(200, postTest.statusCode(), postTest.body());
            assertTrue(
                    postTest.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .startsWith("text/plain"));
            String postSource = postTest.body();
            String meSource = send(port, "GET", "/_jolt/dev/traces/" + meId + "/test", null).body();

            for (String source : List.of(postSource, meSource)) {
                for (String secret :
                        List.of(SECRET_BEARER, SECRET_COOKIE, SECRET_API_KEY, SECRET_PASSWORD)) {
                    assertFalse(source.contains(secret), secret + " leaked into " + source);
                }
                assertFalse(source.contains("Cookie"));
                assertFalse(source.contains("X-Api-Key"));
                assertTrue(source.contains(".bearer(\"<token>\")"), source);
            }
            assertTrue(postSource.contains("void regressionPostTodos()"), postSource);
            assertTrue(postSource.contains(".post(\"/todos?x=1\")"), postSource);
            assertTrue(postSource.contains(".header(\"Idempotency-Key\", \"idem-1\")"), postSource);
            assertTrue(postSource.contains("<redacted>"), postSource);
            assertTrue(postSource.contains(".expect(201)"), postSource);
            assertTrue(
                    postSource.contains(".jsonEquals(\"title\", \"x \\\"q\\\" \\u00e9\")"),
                    postSource);
            assertTrue(postSource.contains(".jsonEquals(\"count\", 3)"), postSource);
            assertTrue(postSource.contains(".jsonEquals(\"done\", false)"), postSource);
            assertFalse(postSource.contains("\"id\""), postSource);
            assertFalse(postSource.contains("createdAt"), postSource);
            assertFalse(postSource.contains("\"ref\""), postSource);
            assertFalse(postSource.contains("\"password\", "), postSource);
            assertTrue(meSource.contains(".jsonEquals(\"user\", \"ada\")"), meSource);
            assertFalse(meSource.contains("issued-token-value"), meSource);

            runGenerated(postSource, meSource);

            assertEquals(
                    404, send(port, "GET", "/_jolt/dev/traces/unknown/test", null).statusCode());
        }
        assertThrows(IllegalArgumentException.class, () -> options().capture(0));
        assertThrows(IllegalArgumentException.class, () -> options().capture(1001));
    }

    @Test
    void captureEvictsOldestBeyondCapacity() throws Exception {
        try (HotSwapServer server = start(options().capture(1))) {
            int port = server.port();
            String first =
                    send(port, "GET", "/hello", null)
                            .headers()
                            .firstValue("X-Request-Id")
                            .orElseThrow();
            String second =
                    send(port, "GET", "/hello", null)
                            .headers()
                            .firstValue("X-Request-Id")
                            .orElseThrow();
            assertEquals(
                    404,
                    send(port, "GET", "/_jolt/dev/traces/" + first + "/test", null).statusCode());
            assertEquals(
                    200,
                    send(port, "GET", "/_jolt/dev/traces/" + second + "/test", null).statusCode());
        }
    }

    private void runGenerated(String... methods) throws Exception {
        Path srcRoot = Files.createDirectories(tempDir.resolve("gen-src/gen"));
        Path out = Files.createDirectories(tempDir.resolve("gen-out"));
        StringBuilder body = new StringBuilder();
        for (String m : methods) {
            body.append(m.indent(4));
        }
        Path file = srcRoot.resolve("GeneratedRegressionTest.java");
        Files.writeString(
                file,
                "package gen;\n\nimport in.jolt.App;\nimport in.jolt.test.JoltTest;\n"
                        + "import org.junit.jupiter.api.Test;\n\npublic class GeneratedRegressionTest {\n"
                        + "    public App app;\n\n"
                        + body
                        + "}\n",
                StandardCharsets.UTF_8);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc =
                javac.run(
                        null,
                        err,
                        err,
                        "-d",
                        out.toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        file.toString());
        assertEquals(0, rc, err.toString(StandardCharsets.UTF_8) + "\n" + Files.readString(file));

        Matcher names = Pattern.compile("void (\\w+)\\(\\)").matcher(String.join("\n", methods));
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {out.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> type = loader.loadClass("gen.GeneratedRegressionTest");
            Object instance = type.getConstructor().newInstance();
            type.getField("app").set(instance, Fixture.app());
            int ran = 0;
            while (names.find()) {
                Method m = type.getDeclaredMethod(names.group(1));
                m.setAccessible(true);
                m.invoke(instance);
                ran++;
            }
            assertEquals(methods.length, ran);
        }
    }

    private HotSwapOptions options() throws Exception {
        Path srcDir = tempDir.resolve("wave4-src");
        Path pkg = Files.createDirectories(srcDir.resolve("example"));
        Files.writeString(
                pkg.resolve("Wave4App.java"),
                """
                package example;

                public final class Wave4App {
                    public static in.jolt.App app() {
                        return in.jolt.dev.HotSwapServerWave4Test.Fixture.app();
                    }
                }
                """,
                StandardCharsets.UTF_8);
        return HotSwapOptions.of("example.Wave4App", srcDir).port(0);
    }

    private static HotSwapServer start(HotSwapOptions options) {
        HotSwapServer server = Dev.hotSwap(options);
        assertEquals("OK", server.status().status(), String.valueOf(server.status().lastError()));
        return server;
    }

    private HttpResponse<String> send(
            int port, String method, String path, String body, String... headers) throws Exception {
        return http.send(
                request(port, method, path, body, headers), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> sendAsync(
            int port, String method, String path) {
        return http.sendAsync(
                request(port, method, path, null), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest request(
            int port, String method, String path, String body, String... headers) {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10))
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body));
        boolean typed = false;
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
            typed |= headers[i].equalsIgnoreCase("Content-Type");
        }
        if (body != null && !typed) {
            b.header("Content-Type", "application/json");
        }
        return b.build();
    }

    private static String raw(
            int port, String method, String path, String host, String contentType, String body)
            throws Exception {
        String crlf = "\r\n";
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        StringBuilder head = new StringBuilder(method + " " + path + " HTTP/1.1" + crlf);
        head.append("Host: ").append(host).append(crlf);
        if (contentType != null) {
            head.append("Content-Type: ").append(contentType).append(crlf);
        }
        head.append("Content-Length: ").append(payload.length).append(crlf);
        head.append("Connection: close").append(crlf).append(crlf);
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(head.toString().getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().write(payload);
            socket.getOutputStream().flush();
            String response =
                    new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return response.substring(0, response.indexOf(crlf));
        }
    }

    private static Map<?, ?> json(HttpResponse<String> res) {
        return JSON.read(res.body().getBytes(StandardCharsets.UTF_8), Map.class);
    }
}
