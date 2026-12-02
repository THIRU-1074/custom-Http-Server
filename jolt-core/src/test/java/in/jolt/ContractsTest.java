package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.internal.contract.Schemas;
import in.jolt.internal.json.Json;
import in.jolt.internal.openapi.OpenApi;
import in.jolt.test.JoltTest;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContractsTest {

    enum BookingStatus {
        HOLD,
        CONFIRMED,
        CANCELLED
    }

    record Address(String city, String zip) {}

    record CreateBooking(
            UUID requestId,
            long showId,
            List<String> seats,
            Optional<String> coupon,
            Address billing,
            Address shipping,
            Map<String, Integer> extras,
            BookingStatus status,
            Instant createdAt,
            LocalDate eventDate,
            LocalTime startTime,
            BigDecimal amount,
            BigInteger sequence,
            boolean vip) {}

    record ShowItem(long id, String title) {}

    record ShowList(List<ShowItem> items) {}

    sealed interface BookingOutcome permits Booked, SoldOut, BookingCleared {}

    record Booked(UUID id, BookingStatus status) implements BookingOutcome {}

    record SoldOut(String reason) implements BookingOutcome {}

    record BookingCleared() implements BookingOutcome {}

    record TreeNode(String name, Optional<TreeNode> next, List<TreeNode> children) {}

    static final class ScopeA {
        record Duplicate(String a) {}
    }

    static final class ScopeB {
        record Duplicate(int b) {}
    }

    static sealed class ConcreteBase permits ConcreteLeaf {}

    static final class ConcreteLeaf extends ConcreteBase {}

    record ApiError(String message) {}

    sealed interface MultiErrorOutcome permits OkResult, BadSyntax, ExpiredToken {}

    record OkResult(String id) implements MultiErrorOutcome {}

    record BadSyntax(String field) implements MultiErrorOutcome {}

    record ExpiredToken(long expiredAt) implements MultiErrorOutcome {}

    private static final OutcomeMap<MultiErrorOutcome> MULTI_OUTCOMES =
            OutcomeMap.of(MultiErrorOutcome.class)
                    .on(OkResult.class, 200)
                    .on(BadSyntax.class, 400)
                    .on(ExpiredToken.class, 400)
                    .build();

    private static final OutcomeMap<BookingOutcome> BOOKING_OUTCOMES =
            OutcomeMap.of(BookingOutcome.class)
                    .on(Booked.class, 201)
                    .on(SoldOut.class, 409)
                    .onNoContent(BookingCleared.class)
                    .build();

    @Test
    void returnsFollowsRouteAndThrowsWhenMissingOrNull() {
        Router router = new Router();
        assertThrows(IllegalStateException.class, () -> router.returns(ShowList.class));
        assertThrows(NullPointerException.class, () -> router.returns(null));

        Capability<String> auth = Capability.of("jwt", req -> "u1");
        Capability<String> admin = Capability.of("admin", req -> "a1");
        App app = Jolt.create();
        app.get("/prior", (req, res) -> res.text("ok"));

        assertThrows(
                IllegalStateException.class,
                () -> app.scoped(auth, r -> r.returns(ShowList.class)));
        assertThrows(
                IllegalStateException.class,
                () ->
                        app.scoped(
                                auth,
                                r ->
                                        r.get("/a", (c, p) -> "a")
                                                .scoped(admin, sub -> sub.get("/b", (c, p) -> "b"))
                                                .returns(ShowList.class)));
        assertThrows(NullPointerException.class, () -> app.scoped(auth, r -> r.returns(null)));

        Router mounted = new Router();
        mounted.get("/shows", (req, res) -> res.json(new ShowList(List.of())))
                .returns(ShowList.class)
                .tool("List mounted shows");
        app.use("/v1", mounted);

        List<RouteSpec> specs = app.routeSpecs();
        RouteSpec mountedSpec = specs.get(specs.size() - 1);
        assertEquals("/v1/shows", mountedSpec.path());
        assertEquals(ShowList.class, mountedSpec.outputType());
        assertEquals("List mounted shows", mountedSpec.tool());
    }

    @Test
    void typescriptEmitsStrictClientTypesOutcomesCyclesAndSkipsInternalRoutes() {
        Capability<String> jwt = Capability.of("jwt", req -> "user-1");
        App app = Jolt.create();
        app.exposeRoutes();
        app.exposeMetrics();
        app.exposeAgentMap();

        app.get("/shows", (req, res) -> res.json(new ShowList(List.of())))
                .returns(ShowList.class)
                .tool("List shows");
        app.get("/shows/:id(\\d+)", (req, res) -> res.json(new ShowItem(1L, "Hamlet")))
                .returns(ShowItem.class);
        app.get("/files/:name?", (req, res) -> res.text("file"));
        app.get("/assets/*", (req, res) -> res.text("asset"));
        app.get("/items/:class", (req, res) -> res.text("reserved"));
        app.post("/tree", TreeNode.class, (req, tree) -> tree).returns(TreeNode.class);
        app.post("/dup-a", ScopeA.Duplicate.class, (req, d) -> d).returns(ScopeB.Duplicate.class);
        app.get("/api-v1/ping", (req, res) -> res.text("ok"));
        app.get("/api/v1-ping", (req, res) -> res.text("ok"));

        app.scoped(
                jwt,
                r ->
                        r.post(
                                        "/bookings",
                                        CreateBooking.class,
                                        BOOKING_OUTCOMES,
                                        (cap, p, body) ->
                                                new Booked(body.requestId(), body.status()))
                                .tool("Create booking"));

        String ts = Contracts.typescript(app);

        assertTrue(ts.startsWith("/* Generated by Jolt Contracts. Do not edit by hand. */"));
        assertTrue(ts.contains("export interface ApiError {"));
        assertTrue(ts.contains("export interface ClientOptions {"));
        assertTrue(
                ts.contains(
                        "export type BookingStatus = \"HOLD\" | \"CONFIRMED\" | \"CANCELLED\";"));
        assertTrue(ts.contains("export interface CreateBooking {"));
        assertTrue(ts.contains("coupon?: string;"));
        assertTrue(ts.contains("seats: string[];"));
        assertTrue(ts.contains("extras: Record<string, number>;"));
        assertTrue(ts.contains("billing: Address;"));
        assertTrue(
                ts.contains(
                        "export interface TreeNode {\n  name: string;\n  next?: TreeNode;\n  children: TreeNode[];\n}"));
        assertTrue(ts.contains("ScopeA_Duplicate"));
        assertTrue(ts.contains("ScopeB_Duplicate"));

        assertTrue(ts.contains("export type PostBookingsResult ="));
        assertTrue(ts.contains("| { status: 201; data: Booked }"));
        assertTrue(ts.contains("| { status: 409; data: SoldOut }"));
        assertTrue(ts.contains("| { status: 204; data: undefined }"));

        assertTrue(ts.contains("export function createClient(options: ClientOptions = {}) {"));
        assertTrue(ts.contains("Authorization"));
        assertTrue(ts.contains("Bearer ${token}"));
        assertTrue(ts.contains("getShows(opts?: RequestOptions): Promise<ShowList>"));
        assertTrue(
                ts.contains("getShowsById(id: string, opts?: RequestOptions): Promise<ShowItem>"));
        assertTrue(
                ts.contains(
                        "getFilesByName(name?: string, opts?: RequestOptions): Promise<unknown>"));
        assertTrue(
                ts.contains(
                        "getAssetsByPath(path: string, opts?: RequestOptions): Promise<unknown>"));
        assertTrue(ts.contains("getItemsByClass(class_: string, opts?: RequestOptions)"));
        assertTrue(ts.contains("encodeURIComponent(String(id))"));
        assertTrue(
                ts.contains(
                        "postBookings(body: CreateBooking, opts?: RequestOptions): Promise<PostBookingsResult>"));
        assertTrue(ts.contains("getApiV1Ping("));
        assertTrue(ts.contains("getApiV1Ping2("));

        assertFalse(ts.contains("_jolt"));
        assertFalse(ts.contains("well-known"));
    }

    @Test
    void agentMapFormatDeterminismAndOptInEndpoint() {
        Capability<String> jwt = Capability.of("jwt", req -> "u1");
        App app = Jolt.create();
        app.exposeRoutes();
        app.get("/shows", (req, res) -> res.json(new ShowList(List.of())))
                .returns(ShowList.class)
                .tool("List shows");
        app.scoped(
                jwt,
                r ->
                        r.post(
                                "/bookings",
                                CreateBooking.class,
                                BOOKING_OUTCOMES,
                                (c, p, b) -> new Booked(b.requestId(), BookingStatus.HOLD)));
        app.post("/tree", TreeNode.class, (req, t) -> t).returns(TreeNode.class);

        JoltTest.of(app).get("/.well-known/llms.txt").expect(404);

        app.exposeAgentMap("Ticket Service");
        app.exposeAgentMap("Ignored Second Title");

        String first = Contracts.llmsTxt(app, "Ticket Service");
        String second = Contracts.llmsTxt(app, "Ticket Service");
        assertEquals(first, second);
        assertTrue(first.startsWith("# Ticket Service\n\n## Routes\n"));
        assertTrue(first.contains("- GET /shows [out:ShowList] - List shows"));
        assertTrue(
                first.contains(
                        "- POST /bookings [auth:jwt] [in:CreateBooking] "
                                + "[outcomes:201:Booked,409:SoldOut,204:BookingCleared]"));
        assertTrue(first.contains("## Types\n"));
        assertTrue(first.contains("coupon?: string"));
        assertTrue(first.contains("- BookingStatus = HOLD | CONFIRMED | CANCELLED"));
        assertTrue(
                first.contains(
                        "- TreeNode { name: string, next?: TreeNode, children: TreeNode[] }"));
        assertFalse(first.contains("/_jolt/"));
        assertFalse(first.contains("/.well-known/"));

        JoltTest.Result res = JoltTest.of(app).get("/.well-known/llms.txt").expect(200);
        assertEquals("text/plain; charset=utf-8", res.header("Content-Type"));
        assertEquals(first, res.text());
    }

    @Test
    void exposeAgentMapGuardProtectsEndpoint() {
        Middleware guard =
                (req, res, next) -> {
                    if (!"secret".equals(req.header("X-Agent-Key"))) {
                        res.status(403).text("forbidden");
                        return;
                    }
                    next.run();
                };
        App app = Jolt.create();
        app.get("/shows", (req, res) -> res.json(new ShowList(List.of()))).returns(ShowList.class);
        app.exposeAgentMap(guard);
        app.exposeAgentMap("Ignored", (req, res, next) -> res.status(401).text("ignored"));

        JoltTest t = JoltTest.of(app);
        t.get("/.well-known/llms.txt").expect(403).body("forbidden");
        t.get("/.well-known/llms.txt")
                .header("X-Agent-Key", "secret")
                .expect(200)
                .body(Contracts.llmsTxt(app));

        App titled = Jolt.create();
        titled.get("/ping", (req, res) -> res.text("pong"));
        titled.exposeAgentMap("Protected Map", guard);
        JoltTest t2 = JoltTest.of(titled);
        t2.get("/.well-known/llms.txt").expect(403);
        t2.get("/.well-known/llms.txt")
                .header("X-Agent-Key", "secret")
                .expect(200)
                .body(Contracts.llmsTxt(titled, "Protected Map"));
    }

    @Test
    void writeCreatesFilesAndAvoidsUnchangedChurn(@TempDir Path tempDir) throws IOException {
        App app = Jolt.create();
        app.get("/shows", (req, res) -> res.json(new ShowList(List.of()))).returns(ShowList.class);

        Path tsOut = tempDir.resolve("nested/client/api.ts");
        Path llmsOut = tempDir.resolve("nested/docs/app-llms.txt");

        assertTrue(Contracts.write(app, tsOut, llmsOut));
        assertTrue(Files.exists(tsOut));
        assertTrue(Files.exists(llmsOut));
        assertEquals(Contracts.typescript(app), Files.readString(tsOut, StandardCharsets.UTF_8));
        assertEquals(Contracts.llmsTxt(app), Files.readString(llmsOut, StandardCharsets.UTF_8));

        assertFalse(Contracts.write(app, tsOut, llmsOut));
        assertFalse(Contracts.write(app, null, null));

        app.post("/shows", CreateBooking.class, (req, b) -> new ShowItem(1L, "x"))
                .returns(ShowItem.class);
        assertTrue(Contracts.write(app, tsOut, null));
        assertFalse(Contracts.write(app, tsOut, null));
        assertTrue(Contracts.write(app, null, llmsOut));
    }

    @Test
    @SuppressWarnings("unchecked")
    void openApiAndSchemasCoverInputOutcomesOutputCapabilityAndCycles() {
        Capability<String> jwt = Capability.of("jwt", req -> "u1");
        App app = Jolt.create();
        app.get("/shows/:id(\\d+)", (req, res) -> res.text("ok")).returns(ShowItem.class);
        app.get("/files/:name?", (req, res) -> res.text("ok"));
        app.get("/assets/*", (req, res) -> res.text("ok"));
        app.scoped(
                jwt,
                r ->
                        r.post(
                                        "/bookings",
                                        CreateBooking.class,
                                        BOOKING_OUTCOMES,
                                        (c, p, b) -> new Booked(b.requestId(), BookingStatus.HOLD))
                                .tool("Book seats"));

        Map<String, Object> doc = (Map<String, Object>) Json.parse(app.openApi());
        Map<String, Object> paths = (Map<String, Object>) doc.get("paths");
        assertTrue(paths.containsKey("/shows/{id}"));
        assertTrue(paths.containsKey("/files/{name}"));
        assertTrue(paths.containsKey("/assets/{path}"));

        Map<String, Object> getShow =
                (Map<String, Object>) ((Map<String, Object>) paths.get("/shows/{id}")).get("get");
        Map<String, Object> getShowResp = (Map<String, Object>) getShow.get("responses");
        Map<String, Object> okResp = (Map<String, Object>) getShowResp.get("200");
        assertNotNull(okResp.get("content"));

        Map<String, Object> postBooking =
                (Map<String, Object>) ((Map<String, Object>) paths.get("/bookings")).get("post");
        assertEquals("jwt", postBooking.get("x-jolt-capability"));
        assertEquals("Book seats", postBooking.get("summary"));

        Map<String, Object> reqBody = (Map<String, Object>) postBooking.get("requestBody");
        assertEquals(Boolean.TRUE, reqBody.get("required"));
        Map<String, Object> reqSchema =
                (Map<String, Object>)
                        ((Map<String, Object>)
                                        ((Map<String, Object>) reqBody.get("content"))
                                                .get("application/json"))
                                .get("schema");
        Map<String, Object> props = (Map<String, Object>) reqSchema.get("properties");
        assertEquals(Map.of("type", "string", "format", "uuid"), props.get("requestId"));
        assertEquals(Map.of("type", "string", "format", "date-time"), props.get("createdAt"));
        assertEquals(Map.of("type", "string", "format", "date"), props.get("eventDate"));
        assertEquals(Map.of("type", "string", "format", "time"), props.get("startTime"));
        assertEquals(Map.of("type", "integer"), props.get("showId"));
        assertEquals(Map.of("type", "integer"), props.get("sequence"));
        assertEquals(Map.of("type", "number"), props.get("amount"));
        assertEquals(Map.of("type", "boolean"), props.get("vip"));
        assertEquals(
                Map.of("type", "string", "enum", List.of("HOLD", "CONFIRMED", "CANCELLED")),
                props.get("status"));
        assertEquals(
                Map.of("type", "object", "additionalProperties", Map.of("type", "integer")),
                props.get("extras"));
        assertTrue(((Map<?, ?>) props.get("billing")).containsKey("properties"));
        assertTrue(((Map<?, ?>) props.get("shipping")).containsKey("properties"));

        List<?> required = (List<?>) reqSchema.get("required");
        assertTrue(required.contains("showId"));
        assertFalse(required.contains("coupon"));

        Map<String, Object> responses = (Map<String, Object>) postBooking.get("responses");
        assertTrue(((Map<?, ?>) responses.get("201")).containsKey("content"));
        assertTrue(((Map<?, ?>) responses.get("409")).containsKey("content"));
        assertNull(((Map<?, ?>) responses.get("204")).get("content"));

        Map<String, Object> treeSchema = Schemas.jsonSchema(TreeNode.class);
        Map<String, Object> treeProps = (Map<String, Object>) treeSchema.get("properties");
        assertEquals(Map.of(), treeProps.get("next"));
        assertEquals(Map.of("type", "array", "items", Map.of()), treeProps.get("children"));

        Map<String, Object> sealedSchema = Schemas.jsonSchema(BookingOutcome.class);
        assertEquals(3, ((List<?>) sealedSchema.get("oneOf")).size());

        String legacy = OpenApi.generate(List.of(new Route("GET", "/legacy", null)), "Legacy");
        assertTrue(legacy.contains("\"/legacy\""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void reviewRegressionEdgeCasesAreHandledCleanly() {
        Capability<String> trickyCap = Capability.of("cap*/auth", req -> "u1");
        App app = Jolt.create();
        app.get("/:name?", (req, res) -> res.text("root-opt"));
        app.get("/cfg/:opts", (req, res) -> res.text("opts"));
        app.post("/items/:body", ShowItem.class, (req, b) -> b).returns(ShowItem.class);
        app.get("/v`1/${x}\\y/ping", (req, res) -> res.text("escaped"));
        app.get("/concrete-sealed", (req, res) -> res.text("ok")).returns(ConcreteBase.class);
        app.get("/api-err", (req, res) -> res.text("err")).returns(ApiError.class);
        app.scoped(
                trickyCap,
                r ->
                        r.post(
                                        "/multi",
                                        ShowItem.class,
                                        MULTI_OUTCOMES,
                                        (c, p, b) -> new OkResult(b.title()))
                                .tool("Tool */ note"));

        String ts = Contracts.typescript(app);
        assertTrue(ts.contains("as unknown as T;"));
        assertTrue(ts.contains("const path = `${name !== undefined"));
        assertTrue(ts.contains("|| \"/\";"));
        assertTrue(ts.contains("getCfgByOpts(opts2: string, opts?: RequestOptions)"));
        assertTrue(
                ts.contains(
                        "postItemsByBody(body2: string, body: ShowItem, opts?: RequestOptions)"));
        assertTrue(ts.contains("/v\\`1/\\${x}\\\\y/ping"));
        assertTrue(ts.contains("Tool * / note [auth: cap* /auth]"));
        assertFalse(ts.contains("export type ConcreteBase = ConcreteBase"));
        assertTrue(
                ts.contains(
                        "getConcreteSealed(opts?: RequestOptions): Promise<Record<string, unknown>>"));
        assertTrue(ts.contains("export interface ContractsTest_ApiError {"));
        assertTrue(
                ts.contains("getApiErr(opts?: RequestOptions): Promise<ContractsTest_ApiError>"));

        String llms = Contracts.llmsTxt(app);
        assertFalse(llms.contains("- ConcreteBase = ConcreteBase"));
        assertTrue(llms.contains("- GET /concrete-sealed [out:object]"));

        assertEquals(Map.of("type", "object"), Schemas.jsonSchema(ConcreteBase.class));

        Map<String, Object> doc = (Map<String, Object>) Json.parse(app.openApi());
        Map<String, Object> paths = (Map<String, Object>) doc.get("paths");
        Map<String, Object> postMulti =
                (Map<String, Object>) ((Map<String, Object>) paths.get("/multi")).get("post");
        Map<String, Object> responses = (Map<String, Object>) postMulti.get("responses");
        Map<String, Object> badReq = (Map<String, Object>) responses.get("400");
        Map<String, Object> badSchema =
                (Map<String, Object>)
                        ((Map<String, Object>)
                                        ((Map<String, Object>) badReq.get("content"))
                                                .get("application/json"))
                                .get("schema");
        assertEquals(2, ((List<?>) badSchema.get("oneOf")).size());
    }
}
