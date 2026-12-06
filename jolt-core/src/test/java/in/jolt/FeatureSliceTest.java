package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.test.JoltTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class FeatureSliceTest {

    record Invoice(String id, int amount) {}

    record CreateInvoice(int amount) {}

    record Booking(String code) {}

    sealed interface BillingOutcome permits InvoicePaid, InvoiceRejected {}

    record InvoicePaid(String id) implements BillingOutcome {}

    record InvoiceRejected(String reason) implements BillingOutcome {}

    static final class DomainFailure extends RuntimeException {
        DomainFailure(String message) {
            super(message);
        }
    }

    static final class OtherFailure extends RuntimeException {
        OtherFailure(String message) {
            super(message);
        }
    }

    private static final OutcomeMap<BillingOutcome> BILLING_OUTCOMES =
            OutcomeMap.of(BillingOutcome.class)
                    .on(InvoicePaid.class, 201)
                    .on(InvoiceRejected.class, 422)
                    .build();

    @Test
    void registersMultipleSlicesWithScopedRoutesNestedRoutersAndContracts() {
        Capability<String> auth = Capability.of("jwt", req -> "user-1");
        App app = Jolt.create();
        app.get("/ping", (req, res) -> res.text("pong"));

        Feature billing =
                new Feature() {
                    @Override
                    public String name() {
                        return "billing-v1";
                    }

                    @Override
                    public String basePath() {
                        return "/api/billing/";
                    }

                    @Override
                    public String migrationsPath() {
                        return "db/features/billing";
                    }

                    @Override
                    public void register(FeatureContext ctx) {
                        assertEquals("billing-v1", ctx.name());
                        assertEquals("/api/billing", ctx.basePath());

                        AppMetrics.Counter created =
                                ctx.counter(
                                        "invoices_created_total",
                                        "Invoices created",
                                        Map.of("currency", "USD"));
                        ctx.gauge(
                                "queue_depth", "Pending invoices", Map.of("tier", "fast"), () -> 3);

                        ctx.routes()
                                .get(
                                        "/invoices",
                                        (req, res) -> res.json(List.of(new Invoice("i1", 10))))
                                .returns(Invoice.class)
                                .tool("List invoices");

                        ctx.routes()
                                .scoped(
                                        auth,
                                        r ->
                                                r.post(
                                                        "/pay",
                                                        CreateInvoice.class,
                                                        BILLING_OUTCOMES,
                                                        (cap, req, in) -> {
                                                            created.increment();
                                                            return in.amount() <= 0
                                                                    ? new InvoiceRejected(
                                                                            "non-positive")
                                                                    : new InvoicePaid(
                                                                            cap
                                                                                    + ":"
                                                                                    + in.amount());
                                                        }));

                        Router nested = new Router();
                        nested.get("/status", (req, res) -> res.text("nested-ok"));
                        ctx.routes().use("/v2", nested);

                        ctx.onError(
                                DomainFailure.class,
                                (e, req) ->
                                        Reply.status(
                                                409,
                                                Map.of(
                                                        "error",
                                                        e.getMessage(),
                                                        "path",
                                                        req.path())));
                        ctx.routes()
                                .get(
                                        "/fail",
                                        (req, res) -> {
                                            throw new DomainFailure("card declined");
                                        });
                    }
                };

        Feature booking =
                new Feature() {
                    @Override
                    public String name() {
                        return "booking";
                    }

                    @Override
                    public String basePath() {
                        return "/api/booking";
                    }

                    @Override
                    public void register(FeatureContext ctx) {
                        ctx.routes()
                                .get("/seats", (req, res) -> res.json(new Booking("A1")))
                                .returns(Booking.class);
                    }
                };

        app.feature(billing, booking);
        app.exposeMetrics();
        app.exposeAgentMap("Multi Slice App");

        JoltTest t = JoltTest.of(app);
        t.get("/ping").expect(200).body("pong");
        t.get("/api/billing/invoices").expect(200).bodyContains("\"id\":\"i1\"");
        t.post("/api/billing/pay")
                .json(new CreateInvoice(42))
                .expect(201)
                .body("{\"id\":\"user-1:42\"}");
        t.post("/api/billing/pay")
                .json(new CreateInvoice(0))
                .expect(422)
                .body("{\"reason\":\"non-positive\"}");
        t.get("/api/billing/v2/status").expect(200).body("nested-ok");
        t.get("/api/billing/fail")
                .expect(409)
                .bodyContains("card declined")
                .bodyContains("/api/billing/fail");
        t.get("/api/booking/seats").expect(200).body("{\"code\":\"A1\"}");

        String metrics = t.get("/_jolt/metrics").expect(200).text();
        assertTrue(metrics.contains("billing_v1_invoices_created_total{currency=\"USD\"} 2"));
        assertTrue(metrics.contains("billing_v1_queue_depth{tier=\"fast\"} 3"));

        List<FeatureInfo> infos = app.features();
        assertEquals(2, infos.size());
        assertEquals("billing-v1", infos.get(0).name());
        assertEquals("/api/billing", infos.get(0).basePath());
        assertEquals("db/features/billing", infos.get(0).migrationsPath());
        assertEquals(4, infos.get(0).routes().size());
        assertThrows(
                UnsupportedOperationException.class,
                () -> infos.get(0).routes().add(infos.get(0).routes().get(0)));
        assertEquals("booking", infos.get(1).name());
        assertNull(infos.get(1).migrationsPath());

        RouteSpec pingSpec =
                app.routeSpecs().stream()
                        .filter(s -> s.path().equals("/ping"))
                        .findFirst()
                        .orElseThrow();
        assertNull(pingSpec.feature());
        RouteSpec nestedSpec =
                app.routeSpecs().stream()
                        .filter(s -> s.path().equals("/api/billing/v2/status"))
                        .findFirst()
                        .orElseThrow();
        assertEquals("billing-v1", nestedSpec.feature());

        String llms = Contracts.llmsTxt(app, "Multi Slice App");
        assertTrue(llms.contains("- GET /ping\n"));
        assertTrue(
                llms.contains(
                        "- GET /api/billing/invoices [feature:billing-v1] [out:Invoice] - List invoices"));
        assertTrue(
                llms.contains(
                        "- POST /api/billing/pay [feature:billing-v1] [auth:jwt] [in:CreateInvoice] [outcomes:201:InvoicePaid,422:InvoiceRejected]"));
        assertTrue(llms.contains("- GET /api/billing/v2/status [feature:billing-v1]"));
        assertTrue(llms.contains("- GET /api/booking/seats [feature:booking] [out:Booking]"));
        assertEquals(llms, t.get("/.well-known/llms.txt").expect(200).text());

        String ts = Contracts.typescript(app);
        assertTrue(ts.contains("getApiBillingInvoices("));
        assertTrue(ts.contains("getApiBookingSeats("));
        assertTrue(app.openApi().contains("/api/billing/invoices"));
    }

    @Test
    void rootBasePathSliceWorksWithNonCollidingAppRoutes() {
        App app = Jolt.create();
        app.get("/healthz", (req, res) -> res.text("ok"));
        app.feature(
                new Feature() {
                    @Override
                    public String name() {
                        return "home";
                    }

                    @Override
                    public String basePath() {
                        return "/";
                    }

                    @Override
                    public void register(FeatureContext ctx) {
                        assertEquals("/", ctx.basePath());
                        ctx.routes().get("/", (req, res) -> res.text("home"));
                        ctx.routes().get("/about", (req, res) -> res.text("about"));
                    }
                });

        JoltTest t = JoltTest.of(app);
        t.get("/").expect(200).body("home");
        t.get("/about").expect(200).body("about");
        t.get("/healthz").expect(200).body("ok");
        assertEquals("/", app.features().get(0).basePath());
    }

    @Test
    void healthLifecycleAndScheduledTasksAreNamespacedAndRunOnListen() throws Exception {
        App app = Jolt.create();
        List<String> events = new ArrayList<>();
        AtomicBoolean started = new AtomicBoolean();
        CountDownLatch taskRan = new CountDownLatch(2);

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
                        ctx.health("db", () -> true);
                        ctx.health("queue", () -> false, Duration.ofMillis(200));
                        ctx.counter("processed", "Processed orders").increment();
                        ctx.gauge("active", "Active orders", () -> 7);
                        ctx.onStart(() -> events.add("start"));
                        ctx.lifecycle(() -> started.set(true), () -> events.add("pair-stop"));
                        ctx.onStop(() -> events.add("stop"));
                        ctx.every("sync", Duration.ofMillis(20), taskRan::countDown);
                        ctx.after("warmup", Duration.ofMillis(10), taskRan::countDown);
                    }
                });
        app.exposeMetrics();

        JoltTest.Result health = JoltTest.of(app).get("/_jolt/health").expect(503);
        health.bodyContains("\"orders.db\":\"UP\"").bodyContains("\"orders.queue\":\"DOWN\"");

        Server server = app.listen(0);
        try {
            assertTrue(started.get());
            assertTrue(taskRan.await(2, TimeUnit.SECONDS));
            String metrics = JoltTest.of(app).get("/_jolt/metrics").expect(200).text();
            assertTrue(metrics.contains("orders_processed 1"));
            assertTrue(metrics.contains("orders_active 7"));
            assertTrue(metrics.contains("jolt_task_runs_total{task=\"orders.sync\"}"));
            assertTrue(metrics.contains("jolt_task_runs_total{task=\"orders.warmup\"}"));
        } finally {
            server.close();
        }
        assertEquals(List.of("start", "stop", "pair-stop"), events);
    }

    @Test
    void validatesNamesBasePathsOverlapsCollisionsAndRollsBackFailures() {
        App app = Jolt.create();
        assertThrows(NullPointerException.class, () -> app.feature((Feature[]) null));
        assertThrows(NullPointerException.class, () -> app.feature((Feature) null));

        for (String badName :
                List.of("", "Billing", "1abc", "bad name", "billing\n", "a".repeat(65))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> app.feature(feature(badName, "/ok", ctx -> {})));
        }
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        app.feature(
                                new Feature() {
                                    @Override
                                    public String name() {
                                        return null;
                                    }

                                    @Override
                                    public String basePath() {
                                        return "/ok";
                                    }

                                    @Override
                                    public void register(FeatureContext ctx) {}
                                }));

        assertThrows(NullPointerException.class, () -> app.feature(feature("ok", null, ctx -> {})));
        assertThrows(
                IllegalArgumentException.class,
                () -> app.feature(feature("ok", "no-leading-slash", ctx -> {})));
        assertThrows(
                IllegalArgumentException.class,
                () -> app.feature(feature("ok", "/api/../evil", ctx -> {})));

        app.feature(
                feature(
                        "billing",
                        "/api/billing",
                        ctx -> {
                            ctx.onError(
                                    DomainFailure.class, e -> Reply.status(400, e.getMessage()));
                            ctx.routes().get("/ping", (req, res) -> res.text("ok"));
                        }));

        // Duplicate name
        assertThrows(
                IllegalStateException.class,
                () -> app.feature(feature("billing", "/other", ctx -> {})));

        // Overlapping basePaths (exact, prefix, root)
        var exactOverlap =
                assertThrows(
                        IllegalStateException.class,
                        () -> app.feature(feature("billing2", "/api/billing/", ctx -> {})));
        assertTrue(exactOverlap.getMessage().contains("billing"));
        assertTrue(exactOverlap.getMessage().contains("billing2"));
        assertTrue(exactOverlap.getMessage().contains("/api/billing"));

        var childOverlap =
                assertThrows(
                        IllegalStateException.class,
                        () -> app.feature(feature("sub", "/api/billing/sub", ctx -> {})));
        assertTrue(childOverlap.getMessage().contains("billing"));
        assertTrue(childOverlap.getMessage().contains("sub"));

        var parentOverlap =
                assertThrows(
                        IllegalStateException.class,
                        () -> app.feature(feature("api", "/api", ctx -> {})));
        assertTrue(parentOverlap.getMessage().contains("api"));
        assertTrue(parentOverlap.getMessage().contains("billing"));

        assertThrows(
                IllegalStateException.class, () -> app.feature(feature("root", "/", ctx -> {})));

        // Non-overlapping sibling prefix succeeds
        app.feature(
                feature(
                        "bill",
                        "/api/bill",
                        ctx -> ctx.routes().get("/x", (req, res) -> res.text("x"))));
        assertEquals(2, app.features().size());

        // Error mapper collision across features leaves no partial routes or feature entry
        assertThrows(
                IllegalStateException.class,
                () ->
                        app.feature(
                                feature(
                                        "conflicts",
                                        "/conflicts",
                                        ctx -> {
                                            ctx.routes()
                                                    .get("/hello", (req, res) -> res.text("hi"));
                                            ctx.onError(
                                                    DomainFailure.class,
                                                    e -> Reply.status(500, "stolen"));
                                        })));
        assertEquals(2, app.features().size());
        JoltTest.of(app).get("/conflicts/hello").expect(404);

        // Route collision with existing App route rolls back staged error mapper and routes
        app.get("/taken/home", (req, res) -> res.text("existing"));
        var routeCollision =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                app.feature(
                                        feature(
                                                "taken",
                                                "/taken",
                                                ctx -> {
                                                    ctx.onError(
                                                            OtherFailure.class,
                                                            e -> Reply.status(418, "teapot"));
                                                    ctx.routes()
                                                            .get(
                                                                    "/fresh",
                                                                    (req, res) ->
                                                                            res.text("fresh"));
                                                    ctx.routes()
                                                            .get(
                                                                    "/home",
                                                                    (req, res) -> res.text("dup"));
                                                })));
        assertTrue(routeCollision.getMessage().contains("GET"));
        assertTrue(routeCollision.getMessage().contains("/taken/home"));
        assertEquals(2, app.features().size());
        JoltTest.of(app).get("/taken/fresh").expect(404);
        assertNull(app.mapError(new OtherFailure("x"), null));

        // Failure inside register(ctx) allows retry with same name and basePath
        assertThrows(
                IllegalStateException.class,
                () ->
                        app.feature(
                                feature(
                                        "retryable",
                                        "/retryable",
                                        ctx -> {
                                            ctx.onError(
                                                    OtherFailure.class,
                                                    e -> Reply.status(418, "tmp"));
                                            throw new IllegalStateException("boom");
                                        })));
        app.feature(
                feature(
                        "retryable",
                        "/retryable",
                        ctx -> {
                            ctx.onError(OtherFailure.class, e -> Reply.status(418, "final"));
                            ctx.routes().get("/ok", (req, res) -> res.text("ok"));
                        }));
        JoltTest.of(app).get("/retryable/ok").expect(200).body("ok");
        assertEquals(418, app.mapError(new OtherFailure("x"), null).status());
    }

    @Test
    void rejectsBlankMetricHealthAndTaskNamesInsideContext() {
        App app = Jolt.create();
        assertThrows(
                IllegalArgumentException.class,
                () -> app.feature(feature("f1", "/f1", ctx -> ctx.health(" ", () -> true))));
        assertThrows(
                IllegalArgumentException.class,
                () -> app.feature(feature("f2", "/f2", ctx -> ctx.counter("", "help"))));
        assertThrows(
                IllegalArgumentException.class,
                () -> app.feature(feature("f3", "/f3", ctx -> ctx.gauge(null, "help", () -> 1))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        app.feature(
                                feature(
                                        "f4",
                                        "/f4",
                                        ctx -> ctx.every(" ", Duration.ofSeconds(1), () -> {}))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        app.feature(
                                feature(
                                        "f5",
                                        "/f5",
                                        ctx -> ctx.after("", Duration.ofSeconds(1), () -> {}))));
        assertFalse(app.features().stream().anyMatch(f -> f.name().startsWith("f")));
    }

    @Test
    void failedRegistrationLeaksNothingAndCanBeRetried() throws Exception {
        App app = Jolt.create();
        app.exposeMetrics();
        List<String> starts = new ArrayList<>();

        assertThrows(
                IllegalStateException.class,
                () ->
                        app.feature(
                                feature(
                                        "atomic",
                                        "/atomic",
                                        ctx -> {
                                            ctx.health("db", () -> false);
                                            ctx.counter("hits", "Hits").increment();
                                            ctx.gauge("depth", "Depth", () -> 9);
                                            ctx.onStart(() -> starts.add("failed"));
                                            ctx.every("tick", Duration.ofMillis(20), () -> {});
                                            ctx.onError(
                                                    OtherFailure.class,
                                                    e -> Reply.status(418, "leaked"));
                                            ctx.routes().get("/ping", (req, res) -> res.text("no"));
                                            throw new IllegalStateException("register failed");
                                        })));

        assertTrue(app.features().isEmpty());
        JoltTest.of(app).get("/atomic/ping").expect(404);
        assertNull(app.mapError(new OtherFailure("x"), null));
        JoltTest.of(app).get("/_jolt/health").expect(200).body("{\"status\":\"UP\"}");
        String metricsBefore = JoltTest.of(app).get("/_jolt/metrics").expect(200).text();
        assertFalse(metricsBefore.contains("atomic_hits"));
        assertFalse(metricsBefore.contains("atomic_depth"));
        assertFalse(metricsBefore.contains("atomic.tick"));

        CountDownLatch taskRan = new CountDownLatch(1);
        app.feature(
                feature(
                        "atomic",
                        "/atomic",
                        ctx -> {
                            ctx.health("db", () -> true);
                            ctx.counter("hits", "Hits").increment();
                            ctx.gauge("depth", "Depth", () -> 2);
                            ctx.onStart(() -> starts.add("ok"));
                            ctx.every("tick", Duration.ofMillis(15), taskRan::countDown);
                            ctx.onError(OtherFailure.class, e -> Reply.status(418, "ok"));
                            ctx.routes().get("/ping", (req, res) -> res.text("ok"));
                        }));

        JoltTest.of(app).get("/atomic/ping").expect(200).body("ok");
        JoltTest.of(app).get("/_jolt/health").expect(200).bodyContains("\"atomic.db\":\"UP\"");

        Server server = app.listen(0);
        try {
            assertTrue(taskRan.await(2, TimeUnit.SECONDS));
            String metricsAfter = JoltTest.of(app).get("/_jolt/metrics").expect(200).text();
            assertTrue(metricsAfter.contains("atomic_hits 1"));
            assertTrue(metricsAfter.contains("atomic_depth 2"));
            assertTrue(metricsAfter.contains("jolt_task_runs_total{task=\"atomic.tick\"}"));
        } finally {
            server.close();
        }
        assertEquals(List.of("ok"), starts);
    }

    @Test
    void duplicateRouteWithinSameFeatureThrowsIllegalStateException() {
        App app = Jolt.create();
        var ex =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                app.feature(
                                        feature(
                                                "dup",
                                                "/dup",
                                                ctx -> {
                                                    ctx.routes()
                                                            .get(
                                                                    "/items",
                                                                    (req, res) -> res.text("1"));
                                                    ctx.routes()
                                                            .get(
                                                                    "/items",
                                                                    (req, res) -> res.text("2"));
                                                })));
        assertTrue(ex.getMessage().contains("GET"));
        assertTrue(ex.getMessage().contains("/dup/items"));
        assertTrue(app.features().isEmpty());
        JoltTest.of(app).get("/dup/items").expect(404);
    }

    @Test
    void featureRootRouteJoinsBasePathWithoutTrailingSlash() {
        App app = Jolt.create();
        app.feature(
                feature(
                        "billing",
                        "/api/billing",
                        ctx -> ctx.routes().get("/", (req, res) -> res.text("billing-root"))));

        JoltTest.of(app).get("/api/billing").expect(200).body("billing-root");
        assertEquals("/api/billing", app.features().get(0).routes().get(0).path());
        assertEquals("/api/billing", app.routeSpecs().get(0).path());
        String llms = Contracts.llmsTxt(app);
        assertTrue(llms.contains("- GET /api/billing [feature:billing]\n"));
        assertFalse(llms.contains("/api/billing/"));
    }

    private static Feature feature(
            String name, String basePath, java.util.function.Consumer<FeatureContext> fn) {
        return new Feature() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String basePath() {
                return basePath;
            }

            @Override
            public void register(FeatureContext ctx) {
                fn.accept(ctx);
            }
        };
    }
}
