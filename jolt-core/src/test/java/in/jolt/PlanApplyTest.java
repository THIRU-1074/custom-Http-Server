package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.internal.json.Json;
import in.jolt.test.JoltTest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PlanApplyTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    record Transfer(String to, int amount) {}

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            this.now = this.now.plus(d);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJson(String body) {
        return (Map<String, Object>) Json.parse(body);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void dryRunPreviewsThenConfirmTokenAppliesAndRejectsReplay() {
        AtomicInteger commits = new AtomicInteger();
        List<Boolean> seenModes = new ArrayList<>();

        App app = Jolt.create();
        app.use(PlanApply.hmacSha256(SECRET));
        app.post(
                        "/transfers",
                        Transfer.class,
                        (params, body) -> {
                            PlanContext ctx = PlanApply.of((Request) params);
                            seenModes.add(ctx.isDryRun());
                            ctx.effect(
                                    "ledger.debit",
                                    Map.of("to", body.to(), "amount", body.amount()));
                            if (!ctx.isDryRun()) {
                                commits.incrementAndGet();
                            }
                            return Map.of(
                                    "to",
                                    body.to(),
                                    "amount",
                                    body.amount(),
                                    "committed",
                                    !ctx.isDryRun());
                        })
                .previewable()
                .tool("Transfer funds");

        JoltTest client = JoltTest.of(app);
        String payload = "{\"to\":\"alice\",\"amount\":50}";

        var dry =
                client.post("/transfers")
                        .header("Prefer", "return=minimal, DRY-RUN; level=full")
                        .header("Content-Type", "application/json")
                        .body(utf8(payload))
                        .expect(200);

        Map<String, Object> env = parseJson(dry.text());
        assertEquals(Boolean.TRUE, env.get("dryRun"));
        assertEquals(200L, env.get("previewStatus"));
        assertNotNull(env.get("expiresAt"));
        assertEquals(0, commits.get());
        assertEquals(List.of(true), seenModes);

        @SuppressWarnings("unchecked")
        Map<String, Object> preview = (Map<String, Object>) env.get("preview");
        assertEquals("alice", preview.get("to"));
        assertEquals(50L, preview.get("amount"));
        assertEquals(Boolean.FALSE, preview.get("committed"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> effects = (List<Map<String, Object>>) env.get("effects");
        assertEquals(1, effects.size());
        assertEquals("ledger.debit", effects.get(0).get("kind"));

        String token = (String) env.get("confirmToken");
        assertNotNull(token);

        var applied =
                client.post("/transfers")
                        .header("X-Confirm-Token", token)
                        .header("Content-Type", "application/json")
                        .body(utf8(payload))
                        .expect(200);

        Map<String, Object> liveBody = parseJson(applied.text());
        assertEquals(Boolean.TRUE, liveBody.get("committed"));
        assertEquals(1, commits.get());
        assertEquals(List.of(true, false), seenModes);

        client.post("/transfers")
                .header("X-Confirm-Token", token)
                .header("Content-Type", "application/json")
                .body(utf8(payload))
                .expect(409);
        assertEquals(1, commits.get());
    }

    @Test
    void tamperPathQueryOrScopeRejectedWithoutConsumingValidToken() {
        AtomicInteger commits = new AtomicInteger();

        App app = Jolt.create();
        app.use(PlanApply.hmacSha256(SECRET));
        app.post(
                        "/items/:id",
                        (req, res) -> {
                            PlanContext ctx = PlanApply.of(req);
                            if (!ctx.isDryRun()) {
                                commits.incrementAndGet();
                            }
                            res.status(201).json(Map.of("id", req.param("id")));
                        })
                .previewable();

        JoltTest client = JoltTest.of(app);
        String body = "{\"qty\":1}";
        var dry =
                client.post("/items/42?mode=fast")
                        .header("Authorization", "Bearer user-a")
                        .header("Prefer", "dry-run")
                        .header("Content-Type", "application/json")
                        .body(utf8(body))
                        .expect(200);
        Map<String, Object> env = parseJson(dry.text());
        String token = (String) env.get("confirmToken");
        assertEquals(201L, env.get("previewStatus"));

        client.post("/items/42?mode=fast")
                .header("Authorization", "Bearer user-a")
                .header("X-Confirm-Token", token)
                .header("Content-Type", "application/json")
                .body(utf8("{\"qty\":999}"))
                .expect(422);

        client.post("/items/99?mode=fast")
                .header("Authorization", "Bearer user-a")
                .header("X-Confirm-Token", token)
                .header("Content-Type", "application/json")
                .body(utf8(body))
                .expect(422);

        client.post("/items/42?mode=slow")
                .header("Authorization", "Bearer user-a")
                .header("X-Confirm-Token", token)
                .header("Content-Type", "application/json")
                .body(utf8(body))
                .expect(422);

        client.post("/items/42?mode=fast")
                .header("Authorization", "Bearer user-b")
                .header("X-Confirm-Token", token)
                .header("Content-Type", "application/json")
                .body(utf8(body))
                .expect(422);

        client.post("/items/42?mode=fast")
                .header("Authorization", "Bearer user-a")
                .header("X-Confirm-Token", "bad.token")
                .header("Content-Type", "application/json")
                .body(utf8(body))
                .expect(422);

        assertEquals(0, commits.get());

        client.post("/items/42?mode=fast")
                .header("Authorization", "Bearer user-a")
                .header("X-Confirm-Token", token)
                .header("Content-Type", "application/json")
                .body(utf8(body))
                .expect(201);
        assertEquals(1, commits.get());
    }

    @Test
    void expiredTokenAndCombinedHeadersAreRejected() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));

        App app = Jolt.create();
        app.use(PlanApply.hmacSha256(SECRET).ttl(Duration.ofSeconds(30)).clock(clock));
        app.post("/op", (req, res) -> res.text("done")).previewable();

        JoltTest client = JoltTest.of(app);
        var dry = client.post("/op").header("Prefer", "dry-run").expect(200);
        Map<String, Object> env = parseJson(dry.text());
        assertEquals("done", env.get("preview"));
        String token = (String) env.get("confirmToken");

        client.post("/op").header("Prefer", "dry-run").header("X-Confirm-Token", token).expect(400);

        clock.advance(Duration.ofSeconds(31));
        client.post("/op").header("X-Confirm-Token", token).expect(409);
    }

    @Test
    void requireConfirmationBlocksDirectCallsOnPreviewableRoutesOnly() {
        AtomicInteger nonPreviewCalls = new AtomicInteger();

        App app = Jolt.create();
        app.use(PlanApply.hmacSha256(SECRET).requireConfirmation());
        app.post("/danger", (req, res) -> res.status(204)).previewable();
        app.post(
                "/safe",
                (req, res) -> {
                    assertFalse(PlanApply.of(req).isDryRun());
                    nonPreviewCalls.incrementAndGet();
                    res.text("ok");
                });

        JoltTest client = JoltTest.of(app);
        client.post("/safe").expect(200).body("ok");
        assertEquals(1, nonPreviewCalls.get());

        client.post("/danger").expect(428);

        var dry = client.post("/danger").header("Prefer", "dry-run").expect(200);
        Map<String, Object> env = parseJson(dry.text());
        assertEquals(204L, env.get("previewStatus"));
        assertNull(env.get("preview"));
        String token = (String) env.get("confirmToken");

        client.post("/danger").header("X-Confirm-Token", token).expect(204);
    }

    @Test
    void failedDryRunIssuesNoTokenAndMaxTokensRejectsOverflow() {
        App app = Jolt.create();
        app.use(PlanApply.hmacSha256(SECRET).maxTokens(1));
        app.post("/fail", (req, res) -> res.status(400).json(Map.of("error", "bad input")))
                .previewable();
        app.post("/ok", (req, res) -> res.json(Map.of("ok", true))).previewable();

        JoltTest client = JoltTest.of(app);
        var failed = client.post("/fail").header("Prefer", "dry-run").expect(400);
        assertFalse(failed.text().contains("confirmToken"));

        client.post("/ok").header("Prefer", "dry-run").expect(200);
        client.post("/ok").header("Prefer", "dry-run").expect(503);
    }

    @Test
    void validationScopedRouterMountedPreviewableAndAgentMap() {
        assertThrows(IllegalArgumentException.class, () -> PlanApply.hmacSha256(null));
        assertThrows(IllegalArgumentException.class, () -> PlanApply.hmacSha256("too-short"));

        PlanApply mw = PlanApply.hmacSha256(SECRET);
        assertThrows(IllegalArgumentException.class, () -> mw.ttl(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> mw.ttl(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> mw.maxTokens(0));

        Router router = new Router();
        assertThrows(IllegalStateException.class, router::previewable);

        PlanContext live = PlanContext.live();
        assertThrows(IllegalArgumentException.class, () -> live.effect(" ", "x"));
        assertThrows(IllegalArgumentException.class, () -> live.effect(null, "x"));

        Capability<String> auth = Capability.of("jwt", req -> "u1");
        App app = Jolt.create();
        assertThrows(IllegalStateException.class, () -> app.scoped(auth, r -> r.previewable()));
        app.use(PlanApply.hmacSha256(SECRET).scope(req -> (String) req.attr("tenant")));

        Router sub = new Router();
        sub.post("/wipe", (req, res) -> res.json(Map.of("wiped", PlanApply.of(req).isDryRun())))
                .previewable()
                .tool("Wipe data");
        app.use("/admin", sub);

        app.scoped(
                auth,
                r ->
                        r.post(
                                        "/charge",
                                        (cap, params) ->
                                                Map.of(
                                                        "user",
                                                        cap,
                                                        "dry",
                                                        PlanApply.of((Request) params).isDryRun()))
                                .previewable()
                                .tool("Charge"));

        List<RouteSpec> specs = app.routeSpecs();
        assertTrue(specs.stream().anyMatch(s -> s.path().equals("/admin/wipe") && s.previewable()));
        assertTrue(specs.stream().anyMatch(s -> s.path().equals("/charge") && s.previewable()));

        String llms = Contracts.llmsTxt(app);
        assertTrue(llms.contains("POST /admin/wipe [previewable] - Wipe data"), llms);
        assertTrue(llms.contains("POST /charge [auth:jwt] [previewable] - Charge"), llms);
    }

    @Test
    void concurrentDuplicateConfirmTokenAllowsOnlyOneExecution() throws Exception {
        AtomicInteger commits = new AtomicInteger();
        App app = Jolt.create();
        app.use(PlanApply.hmacSha256(SECRET));
        app.post(
                        "/once",
                        (req, res) -> {
                            int n = PlanApply.of(req).isDryRun() ? 0 : commits.incrementAndGet();
                            res.json(Map.of("n", n));
                        })
                .previewable();

        JoltTest client = JoltTest.of(app);
        var dry = client.post("/once").header("Prefer", "dry-run").expect(200);
        String token = (String) parseJson(dry.text()).get("confirmToken");

        CyclicBarrier barrier = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Integer> f1 =
                    pool.submit(
                            () -> {
                                barrier.await();
                                return client.post("/once")
                                        .header("X-Confirm-Token", token)
                                        .send()
                                        .status();
                            });
            Future<Integer> f2 =
                    pool.submit(
                            () -> {
                                barrier.await();
                                return client.post("/once")
                                        .header("X-Confirm-Token", token)
                                        .send()
                                        .status();
                            });
            List<Integer> statuses = List.of(f1.get(), f2.get());
            assertTrue(statuses.contains(200) && statuses.contains(409), statuses.toString());
        }
        assertEquals(1, commits.get());
    }

    @Test
    void dryRunStripsHandlerHeadersAndCookiesWhilePreservingUpstreamHeaders() {
        App app = Jolt.create();
        app.use(RequestId.middleware());
        app.use(PlanApply.hmacSha256(SECRET));
        app.post(
                        "/leaky",
                        (req, res) ->
                                res.status(201)
                                        .cookie("session", "abc")
                                        .header("Location", "/created/1")
                                        .header("Cache-Control", "max-age=60")
                                        .json(Map.of("id", 1))
                                        .etag())
                .previewable();

        var dry =
                JoltTest.of(app)
                        .post("/leaky")
                        .header("X-Request-Id", "req-123")
                        .header("Prefer", "dry-run")
                        .expect(200);
        assertEquals("req-123", dry.header("X-Request-Id"));
        assertNull(dry.header("Set-Cookie"));
        assertNull(dry.header("ETag"));
        assertNull(dry.header("Location"));
        assertNull(dry.header("Cache-Control"));
    }

    @Test
    void staticNonPreviewableRouteNotShadowedAndHeadBehavior() {
        App app = Jolt.create();
        app.use(PlanApply.hmacSha256(SECRET).requireConfirmation());
        app.post("/items/:id", (req, res) -> res.json(Map.of("id", req.param("id")))).previewable();
        app.post("/items/public", (req, res) -> res.json(Map.of("public", true)));
        app.get("/report", (req, res) -> res.json(Map.of("ok", true))).previewable();

        JoltTest client = JoltTest.of(app);
        client.post("/items/public").expect(200).body("{\"public\":true}");
        client.post("/items/42").expect(428);

        client.head("/report").expect(428);
        client.head("/report").header("Prefer", "dry-run").expect(400);
    }

    @Test
    void lengthDelimitedMacPreventsNewlineBoundaryForgery() throws Exception {
        App app = Jolt.create();
        app.use(PlanApply.hmacSha256(SECRET));
        app.post("/*", (req, res) -> res.json(Map.of("path", req.path()))).previewable();

        Request dryReq =
                new Request(
                        "POST",
                        "/p\nq",
                        "r",
                        Map.of("Prefer", "dry-run"),
                        new byte[0],
                        app.config().jsonMapper());
        Response dryRes = new Response(app.config().jsonMapper());
        app.dispatch(dryReq, dryRes);
        assertEquals(200, dryRes.statusCode());
        String token =
                (String)
                        parseJson(new String(dryRes.body(), StandardCharsets.UTF_8))
                                .get("confirmToken");

        Request forgedReq =
                new Request(
                        "POST",
                        "/p",
                        "q\nr",
                        Map.of("X-Confirm-Token", token),
                        new byte[0],
                        app.config().jsonMapper());
        Response forgedRes = new Response(app.config().jsonMapper());
        HttpException err =
                assertThrows(HttpException.class, () -> app.dispatch(forgedReq, forgedRes));
        assertEquals(422, err.status());
    }
}
