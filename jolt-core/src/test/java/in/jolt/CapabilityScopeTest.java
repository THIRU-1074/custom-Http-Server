package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.test.JoltTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class CapabilityScopeTest {

    record Caller(String id, String role) {}

    record Tenant(String id) {}

    record CreateItem(String name) {}

    record ItemOut(String caller, String name) {}

    sealed interface ItemOutcome permits ItemCreated, ItemEmpty, ItemDenied {}

    record ItemCreated(String id, String caller) implements ItemOutcome {}

    record ItemEmpty() implements ItemOutcome {}

    record ItemDenied(String reason) implements ItemOutcome {}

    private static final OutcomeMap<ItemOutcome> OUTCOMES =
            OutcomeMap.of(ItemOutcome.class)
                    .on(ItemCreated.class, 201)
                    .onNoContent(ItemEmpty.class)
                    .on(ItemDenied.class, 403)
                    .build();

    private static Capability<Caller> headerCaller() {
        return Capability.of(
                "caller",
                (req, res, next) -> {
                    String id = req.header("X-Caller");
                    if (id == null) {
                        throw new HttpException(401, "Missing X-Caller");
                    }
                    req.attr("caller", new Caller(id, req.header("X-Role")));
                    next.run();
                },
                req -> (Caller) req.attr("caller"));
    }

    @Test
    void capabilityValidatesArgumentsAndRefineChainsGuard() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> Capability.of(null, req -> "x"));
        assertThrows(IllegalArgumentException.class, () -> Capability.of("  ", req -> "x"));
        assertThrows(NullPointerException.class, () -> Capability.of("ok", null, req -> "x"));
        assertThrows(NullPointerException.class, () -> Capability.of("ok", null));

        Capability<String> base = Capability.of("auth", req -> req.header("X-User"));
        assertThrows(IllegalArgumentException.class, () -> base.refine(" ", (req, res, n) -> {}));
        assertThrows(NullPointerException.class, () -> base.refine("admin", null));

        List<String> order = new ArrayList<>();
        Capability<String> parent =
                Capability.of(
                        "auth",
                        (req, res, next) -> {
                            order.add("outer");
                            next.run();
                        },
                        req -> "ada");
        Capability<String> refined =
                parent.refine(
                        "admin",
                        (req, res, next) -> {
                            order.add("inner");
                            next.run();
                        });
        assertEquals("auth:admin", refined.name());

        App app = Jolt.create();
        app.scoped(refined, r -> r.get("/who", (cap, p) -> Map.of("user", cap)));
        JoltTest.of(app).get("/who").expect(200).body("{\"user\":\"ada\"}");
        assertEquals(List.of("outer", "inner"), order);
    }

    @Test
    void scopedRoutesSupportAllVerbShapesAndNullGuardRejection() {
        AtomicBoolean extracted = new AtomicBoolean();
        Capability<Caller> cap =
                Capability.of(
                        "caller",
                        (req, res, next) -> {
                            String id = req.header("X-Caller");
                            if (id == null) {
                                throw new HttpException(401, "Missing X-Caller");
                            }
                            req.attr("caller", new Caller(id, "user"));
                            next.run();
                        },
                        req -> {
                            extracted.set(true);
                            return (Caller) req.attr("caller");
                        });

        App app = Jolt.create();
        app.scoped(
                cap,
                r -> {
                    r.get("/me", (c, p) -> c).tool("Current caller");
                    r.get("/empty", (c, p) -> null);
                    r.post(
                            "/items",
                            CreateItem.class,
                            (c, p, in) -> new ItemOut(c.id(), in.name()));
                    r.put(
                            "/items/:id",
                            CreateItem.class,
                            (c, p, in) -> Reply.status(202, new ItemOut(p.param("id"), in.name())));
                    r.patch(
                            "/items/:id",
                            CreateItem.class,
                            (c, p, in) -> new ItemOut(c.id(), p.param("id") + ":" + in.name()));
                    r.delete("/items/:id", (c, p) -> {});
                    r.get("/raw", (c, req, res) -> res.status(200).text("raw:" + c.id()));
                });

        JoltTest t = JoltTest.of(app);
        t.get("/me").expect(401);
        assertFalse(extracted.get());

        t.get("/me").header("X-Caller", "u1").expect(200).body("{\"id\":\"u1\",\"role\":\"user\"}");
        assertTrue(extracted.get());

        t.get("/empty").header("X-Caller", "u1").expect(204).body("");
        t.post("/items")
                .header("X-Caller", "u1")
                .json(new CreateItem("pen"))
                .expect(200)
                .body("{\"caller\":\"u1\",\"name\":\"pen\"}");
        t.post("/items").header("X-Caller", "u1").text("bad").expect(400);
        t.put("/items/9")
                .header("X-Caller", "u1")
                .json(new CreateItem("book"))
                .expect(202)
                .body("{\"caller\":\"9\",\"name\":\"book\"}");
        t.patch("/items/9")
                .header("X-Caller", "u1")
                .json(new CreateItem("pad"))
                .expect(200)
                .body("{\"caller\":\"u1\",\"name\":\"9:pad\"}");
        t.delete("/items/9").header("X-Caller", "u1").expect(204).body("");
        t.get("/raw").header("X-Caller", "u1").expect(200).body("raw:u1");

        RouteSpec first = app.routeSpecs().get(0);
        assertEquals("GET", first.method());
        assertEquals("/me", first.path());
        assertEquals("Current caller", first.tool());
        assertEquals("caller", first.capability());
        assertNull(first.inputType());
        assertNull(first.outcomes());
        assertEquals(new Route("GET", "/me", "Current caller"), app.routes().get(0));

        RouteSpec postSpec = app.routeSpecs().get(2);
        assertEquals(CreateItem.class, postSpec.inputType());
    }

    @Test
    void nullExtractedCapabilityFailsWithIllegalStateException() {
        Capability<String> broken = Capability.of("broken", req -> null);
        App app = Jolt.create();
        app.onError(
                IllegalStateException.class, e -> Reply.status(500, Map.of("err", e.getMessage())));
        app.scoped(broken, r -> r.get("/boom", (c, p) -> c));

        JoltTest.of(app)
                .get("/boom")
                .expect(500)
                .body("{\"err\":\"Capability 'broken' extracted null\"}");
    }

    @Test
    void nestedScopesAndPrefixScopesChainGuardsAndRecordSpecs() {
        Capability<Tenant> tenantCap =
                Capability.of(
                        "tenant",
                        (req, res, next) -> {
                            String tid = req.header("X-Tenant");
                            if (tid == null) {
                                throw new HttpException(400, "Missing tenant");
                            }
                            req.attr("tenant", new Tenant(tid));
                            next.run();
                        },
                        req -> (Tenant) req.attr("tenant"));
        Capability<Caller> adminCap =
                headerCaller()
                        .refine(
                                "admin",
                                (req, res, next) -> {
                                    Caller c = (Caller) req.attr("caller");
                                    if (!"admin".equals(c.role())) {
                                        throw new HttpException(403, "Admin only");
                                    }
                                    next.run();
                                });

        App app = Jolt.create();
        app.scoped(
                "/api",
                tenantCap,
                t ->
                        t.scoped(
                                adminCap,
                                a -> {
                                    a.get(
                                            "/check",
                                            OUTCOMES,
                                            (c, p) -> new ItemCreated("1", c.id()));
                                    a.post(
                                            "/create",
                                            CreateItem.class,
                                            OUTCOMES,
                                            (c, p, in) ->
                                                    in.name().equals("bad")
                                                            ? new ItemDenied("nope")
                                                            : new ItemCreated(in.name(), c.id()));
                                }));

        JoltTest client = JoltTest.of(app);
        client.get("/api/check").expect(400);
        client.get("/api/check").header("X-Tenant", "t1").expect(401);
        client.get("/api/check")
                .header("X-Tenant", "t1")
                .header("X-Caller", "u1")
                .header("X-Role", "user")
                .expect(403);
        client.get("/api/check")
                .header("X-Tenant", "t1")
                .header("X-Caller", "u1")
                .header("X-Role", "admin")
                .expect(201)
                .body("{\"id\":\"1\",\"caller\":\"u1\"}");
        client.post("/api/create")
                .header("X-Tenant", "t1")
                .header("X-Caller", "u1")
                .header("X-Role", "admin")
                .json(new CreateItem("bad"))
                .expect(403)
                .body("{\"reason\":\"nope\"}");

        List<RouteSpec> specs = app.routeSpecs();
        assertEquals(2, specs.size());
        assertEquals("/api/check", specs.get(0).path());
        assertEquals("tenant:caller:admin", specs.get(0).capability());
        assertEquals(OUTCOMES, specs.get(0).outcomes());
        assertEquals("/api/create", specs.get(1).path());
        assertEquals(CreateItem.class, specs.get(1).inputType());
        assertEquals(OUTCOMES, specs.get(1).outcomes());
    }

    @Test
    void samePrefixSiblingScopesSupportDifferentMethodsAnd405Allow() {
        Capability<String> readCap = Capability.of("read", req -> "reader");
        Capability<String> adminCap = Capability.of("admin", req -> "admin");

        App app = Jolt.create();
        app.scoped(
                "/todos",
                readCap,
                r -> {
                    r.get("/", (c, p) -> Map.of("list", c));
                    r.get("/:id", (c, p) -> Map.of("id", p.param("id"), "by", c));
                });
        app.scoped("/todos", adminCap, r -> r.delete("/:id", (c, p) -> {}));

        JoltTest t = JoltTest.of(app);
        t.get("/todos").expect(200).body("{\"list\":\"reader\"}");
        t.get("/todos/42")
                .expect(200)
                .bodyContains("\"id\":\"42\"")
                .bodyContains("\"by\":\"reader\"");
        t.delete("/todos/42").expect(204).body("");
        t.post("/todos/42").expect(405).header("Allow", "DELETE, GET");

        List<RouteSpec> specs = app.routeSpecs();
        assertEquals(
                List.of("/todos", "/todos/:id", "/todos/:id"),
                specs.stream().map(RouteSpec::path).toList());
        assertEquals(
                List.of("read", "read", "admin"),
                specs.stream().map(RouteSpec::capability).toList());
    }

    @Test
    void guardShortCircuitStopsExtractorAndHandler() {
        AtomicBoolean extracted = new AtomicBoolean();
        AtomicBoolean handled = new AtomicBoolean();
        Capability<String> cap =
                Capability.of(
                        "gate",
                        (req, res, next) -> res.status(403).text("blocked"),
                        req -> {
                            extracted.set(true);
                            return "ok";
                        });

        App app = Jolt.create();
        app.scoped(
                cap,
                r ->
                        r.get(
                                "/secret",
                                (c, p) -> {
                                    handled.set(true);
                                    return Map.of("ok", true);
                                }));

        JoltTest.of(app).get("/secret").expect(403).body("blocked");
        assertFalse(extracted.get());
        assertFalse(handled.get());
    }

    @Test
    void scopedToolRequiresOwnRouteBeforeAndAfterNestedScope() {
        Capability<String> outer = Capability.of("outer", req -> "o");
        Capability<String> inner = Capability.of("inner", req -> "i");

        App app = Jolt.create();
        app.get("/prior", (req, res) -> res.text("ok"));
        assertThrows(
                IllegalStateException.class,
                () -> app.scoped(outer, r -> r.tool("must not tag prior app route")));
        assertNull(app.routes().get(0).tool());

        assertThrows(
                IllegalStateException.class,
                () ->
                        app.scoped(
                                outer,
                                r ->
                                        r.get("/a", (c, p) -> "a")
                                                .scoped(inner, i -> i.get("/b", (c, p) -> "b"))
                                                .tool("must not tag nested route")));
        assertNull(app.routes().get(2).tool());
    }
}
