package in.jolt.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.App;
import in.jolt.Capability;
import in.jolt.Feature;
import in.jolt.FeatureContext;
import in.jolt.HttpException;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.JsonMapper;
import in.jolt.OutcomeMap;
import in.jolt.PlanApply;
import in.jolt.PlanContext;
import in.jolt.Reply;
import in.jolt.Request;
import in.jolt.Server;
import in.jolt.Validate;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class McpTest {

    record Todo(String title) {}

    private final HttpClient http = HttpClient.newHttpClient();
    private Server server;

    @BeforeEach
    void start() {
        App app = Jolt.create();
        app.use(
                "/todos",
                (req, res, next) -> {
                    if (!"Bearer ok".equals(req.header("Authorization"))) {
                        throw new HttpException(401, "Unauthorized");
                    }
                    next.run();
                });
        app.get("/todos/:id", (req, res) -> res.json(new Todo("todo " + req.param("id"))))
                .tool("Fetch a todo by id");
        app.post("/todos", (req, res) -> res.status(201).json(req.body(Todo.class)))
                .tool("Create a todo");
        app.get("/secret", (req, res) -> res.text("hidden"));
        Mcp.expose(app, "/mcp", McpOptions.defaults().allowOrigins("http://localhost:3000"));
        server = app.listen(0);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private HttpResponse<String> rpc(String json, String... headers) throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/mcp"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void initializeReportsToolsCapability() throws Exception {
        var r = rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"protocolVersion\":\"2025-06-18\""));
        assertTrue(r.body().contains("\"tools\":{}"));
    }

    @Test
    void listsOnlyTaggedRoutes() throws Exception {
        String body = rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").body();
        assertTrue(body.contains("\"name\":\"get_todos_id\""), body);
        assertTrue(body.contains("\"name\":\"post_todos\""), body);
        assertTrue(body.contains("Fetch a todo by id"));
        assertFalse(body.contains("secret"));
        assertFalse(body.contains("mcp"));
    }

    @Test
    void callDispatchesThroughMiddlewareWithForwardedAuth() throws Exception {
        String call =
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"get_todos_id\",\"arguments\":{\"id\":\"7\"}}}";
        String denied = rpc(call).body();
        assertTrue(denied.contains("\"isError\":true"), denied);
        assertTrue(denied.contains("HTTP 401"), denied);

        String ok = rpc(call, "Authorization", "Bearer ok").body();
        assertTrue(ok.contains("\"isError\":false"), ok);
        assertTrue(ok.contains("todo 7"), ok);
    }

    @Test
    void callPostsJsonBody() throws Exception {
        String ok =
                rpc(
                                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":"
                                        + "{\"name\":\"post_todos\",\"arguments\":{\"body\":{\"title\":\"x\"}}}}",
                                "Authorization",
                                "Bearer ok")
                        .body();
        assertTrue(ok.contains("\"isError\":false"), ok);
        assertTrue(ok.contains("title"), ok);
    }

    @Test
    void untaggedRouteIsNotCallable() throws Exception {
        String body =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"get_secret\"}}")
                        .body();
        assertTrue(body.contains("\"code\":-32602"), body);
    }

    @Test
    void foreignOriginIsRejected() throws Exception {
        var r =
                rpc(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}",
                        "Origin",
                        "http://evil.example");
        assertEquals(403, r.statusCode());
        var ok =
                rpc(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}",
                        "Origin",
                        "http://localhost:3000");
        assertEquals(200, ok.statusCode());
    }

    @Test
    void notificationsGet202AndUnknownMethodsError() throws Exception {
        assertEquals(
                202,
                rpc("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").statusCode());
        assertTrue(
                rpc("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"nope\"}")
                        .body()
                        .contains("-32601"));
        assertTrue(rpc("{bad").body().contains("-32700"));
        assertTrue(
                rpc("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ping\"}")
                        .body()
                        .contains("result"));
    }

    @Test
    void mcpAuthMiddlewareGuardsTheEndpoint() throws Exception {
        server.close();
        App app = Jolt.create();
        app.get("/x", (req, res) -> res.text("x")).tool("x");
        Mcp.expose(
                app,
                "/mcp",
                McpOptions.defaults()
                        .auth(
                                (req, res, next) -> {
                                    if (req.header("X-Key") == null) {
                                        throw new HttpException(401, "key required");
                                    }
                                    next.run();
                                }));
        server = app.listen(0);
        assertEquals(401, rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").statusCode());
        assertEquals(
                200,
                rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", "X-Key", "1")
                        .statusCode());
    }

    @Test
    void getIsNotAllowed() throws IOException, InterruptedException {
        var r =
                http.send(
                        HttpRequest.newBuilder(
                                        URI.create("http://127.0.0.1:" + server.port() + "/mcp"))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(405, r.statusCode());
    }

    @Test
    void asyncActionTaggedAsToolWorksViaMcpListAndCall() throws Exception {
        server.close();
        App app = Jolt.create();
        app.action(
                        "/jobs",
                        Todo.class,
                        (in, ctx) -> Map.of("job", ctx.step("run", String.class, in::title)))
                .tool("Start job");
        Mcp.expose(app, "/mcp", McpOptions.defaults());
        server = app.listen(0);

        String list = rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").body();
        assertTrue(list.contains("\"name\":\"post_jobs\""), list);
        assertTrue(list.contains("Start job"), list);

        String call =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"post_jobs\",\"arguments\":{\"body\":{\"title\":\"migrate\"},\"query\":{\"wait\":\"5\"}}}}")
                        .body();
        assertTrue(call.contains("\"isError\":false"), call);
        assertTrue(call.contains("done"), call);
        assertTrue(call.contains("migrate"), call);
    }

    @Test
    @SuppressWarnings("unchecked")
    void previewableToolAdvertisesSchemaAndSupportsDryRunThenConfirmToken() throws Exception {
        server.close();
        List<String> persisted = new CopyOnWriteArrayList<>();
        App app = Jolt.create();
        JsonMapper mapper = app.config().jsonMapper();
        app.use(PlanApply.hmacSha256("0123456789abcdef0123456789abcdef").requireConfirmation());
        app.post(
                        "/orders",
                        Todo.class,
                        (params, body) -> {
                            PlanContext ctx = PlanApply.of((Request) params);
                            ctx.effect("order.create", body.title());
                            if (!ctx.isDryRun()) {
                                persisted.add(body.title());
                            }
                            return Map.of("title", body.title(), "committed", !ctx.isDryRun());
                        })
                .previewable()
                .tool("Create an order");
        Mcp.expose(app, "/mcp", McpOptions.defaults());
        server = app.listen(0);

        String list = rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").body();
        assertTrue(list.contains("\"name\":\"post_orders\""), list);
        assertTrue(list.contains("\"dryRun\""), list);
        assertTrue(list.contains("\"confirmToken\""), list);

        String dryCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"post_orders\",\"arguments\":{\"body\":{\"title\":\"buy\"},\"dryRun\":true}}}")
                        .body();
        Map<?, ?> dryRpc = mapper.read(dryCall.getBytes(), Map.class);
        Map<?, ?> dryResult = (Map<?, ?>) dryRpc.get("result");
        assertEquals(Boolean.FALSE, dryResult.get("isError"), dryCall);
        assertTrue(persisted.isEmpty());

        List<?> content = (List<?>) dryResult.get("content");
        String text = String.valueOf(((Map<?, ?>) content.get(0)).get("text"));
        Map<?, ?> plan = mapper.read(text.getBytes(), Map.class);
        assertEquals(Boolean.TRUE, plan.get("dryRun"));
        String token = (String) plan.get("confirmToken");
        assertTrue(token != null && !token.isBlank());

        String applyCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"post_orders\",\"arguments\":{\"body\":{\"title\":\"buy\"},\"confirmToken\":\""
                                + token
                                + "\"}}}")
                        .body();
        Map<?, ?> applyRpc = mapper.read(applyCall.getBytes(), Map.class);
        Map<?, ?> applyResult = (Map<?, ?>) applyRpc.get("result");
        assertEquals(Boolean.FALSE, applyResult.get("isError"), applyCall);
        assertEquals(List.of("buy"), persisted);

        String badTokenCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"post_orders\",\"arguments\":{\"body\":{\"title\":\"buy\"},\"confirmToken\":\"bad\\r\\ntok\"}}}")
                        .body();
        assertTrue(badTokenCall.contains("\"code\":-32602"), badTokenCall);
    }

    @Test
    void nonPreviewableToolRejectsDryRunAndConfirmTokenWithInvalidParams() throws Exception {
        String dry =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"post_todos\",\"arguments\":{\"body\":{\"title\":\"x\"},\"dryRun\":true}}}")
                        .body();
        assertTrue(dry.contains("\"code\":-32602"), dry);

        String tok =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"post_todos\",\"arguments\":{\"body\":{\"title\":\"x\"},\"confirmToken\":\"abc\"}}}")
                        .body();
        assertTrue(tok.contains("\"code\":-32602"), tok);
    }

    static final class DomainConflict extends RuntimeException {
        DomainConflict(String message) {
            super(message);
        }
    }

    static final class DomainNotFound extends RuntimeException {
        DomainNotFound(String message) {
            super(message);
        }
    }

    @Test
    void mappedDomainErrorsReturnMappedStatusAndJsonOrProblemJson() throws Exception {
        server.close();
        App app = Jolt.create();
        app.onError(
                DomainConflict.class,
                e -> Reply.status(409, Map.of("code", "conflict", "message", e.getMessage())));
        app.get(
                        "/items/:id",
                        (req, res) -> {
                            throw new DomainConflict("item " + req.param("id") + " locked");
                        })
                .tool("Fetch item");
        Mcp.expose(app, "/mcp", McpOptions.defaults());
        server = app.listen(0);

        String conflictCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"get_items_id\",\"arguments\":{\"id\":\"9\"}}}")
                        .body();
        JsonMapper mapper = app.config().jsonMapper();
        Map<?, ?> conflictResult =
                (Map<?, ?>) mapper.read(conflictCall.getBytes(), Map.class).get("result");
        assertEquals(Boolean.TRUE, conflictResult.get("isError"), conflictCall);
        String conflictText =
                String.valueOf(
                        ((Map<?, ?>) ((List<?>) conflictResult.get("content")).get(0)).get("text"));
        assertTrue(conflictText.startsWith("HTTP 409: "), conflictText);
        Map<?, ?> conflictBody =
                mapper.read(conflictText.substring("HTTP 409: ".length()).getBytes(), Map.class);
        assertEquals("conflict", conflictBody.get("code"));
        assertEquals("item 9 locked", conflictBody.get("message"));

        server.close();
        App problemApp = Jolt.create(JoltConfig.defaults().problemJson(true));
        problemApp.onError(
                DomainNotFound.class,
                e -> Reply.status(404, Map.of("detail", e.getMessage(), "code", "missing")));
        problemApp
                .get(
                        "/items/:id",
                        (req, res) -> {
                            throw new DomainNotFound("item " + req.param("id") + " missing");
                        })
                .tool("Fetch item");
        Mcp.expose(problemApp, "/mcp", McpOptions.defaults());
        server = problemApp.listen(0);

        String notFoundCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"get_items_id\",\"arguments\":{\"id\":\"42\"}}}")
                        .body();
        Map<?, ?> notFoundResult =
                (Map<?, ?>) mapper.read(notFoundCall.getBytes(), Map.class).get("result");
        assertEquals(Boolean.TRUE, notFoundResult.get("isError"), notFoundCall);
        String notFoundText =
                String.valueOf(
                        ((Map<?, ?>) ((List<?>) notFoundResult.get("content")).get(0)).get("text"));
        assertTrue(notFoundText.startsWith("HTTP 404: "), notFoundText);
        Map<?, ?> problemBody =
                mapper.read(notFoundText.substring("HTTP 404: ".length()).getBytes(), Map.class);
        assertEquals(404L, ((Number) problemBody.get("status")).longValue());
        assertEquals("Not Found", problemBody.get("title"));
        assertEquals("item 42 missing", problemBody.get("detail"));
        assertEquals("missing", problemBody.get("code"));
    }

    @Test
    void validationErrorsPreservePerFieldErrorsOverMcp() throws Exception {
        server.close();
        App app = Jolt.create();
        app.post(
                        "/items",
                        Todo.class,
                        Validate.with((in, r) -> r.notBlank("title", in.title()), (p, in) -> in))
                .tool("Create item");
        app.post(
                        "/checks",
                        (req, res) -> {
                            Validate.check(r -> r.notBlank("name", req.query("name")));
                            res.text("ok");
                        })
                .tool("Check query");
        Mcp.expose(app, "/mcp", McpOptions.defaults());
        server = app.listen(0);

        JsonMapper mapper = app.config().jsonMapper();
        String withCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"post_items\",\"arguments\":{\"body\":{\"title\":\"   \"}}}}")
                        .body();
        Map<?, ?> withResult =
                (Map<?, ?>) mapper.read(withCall.getBytes(), Map.class).get("result");
        assertEquals(Boolean.TRUE, withResult.get("isError"), withCall);
        String withText =
                String.valueOf(
                        ((Map<?, ?>) ((List<?>) withResult.get("content")).get(0)).get("text"));
        assertTrue(withText.startsWith("HTTP 422: "), withText);
        Map<?, ?> withBody =
                mapper.read(withText.substring("HTTP 422: ".length()).getBytes(), Map.class);
        Map<?, ?> withErrors = (Map<?, ?>) withBody.get("errors");
        assertTrue(withErrors.containsKey("title"), withText);

        String checkCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"post_checks\",\"arguments\":{}}}")
                        .body();
        Map<?, ?> checkResult =
                (Map<?, ?>) mapper.read(checkCall.getBytes(), Map.class).get("result");
        assertEquals(Boolean.TRUE, checkResult.get("isError"), checkCall);
        String checkText =
                String.valueOf(
                        ((Map<?, ?>) ((List<?>) checkResult.get("content")).get(0)).get("text"));
        assertTrue(checkText.startsWith("HTTP 422: "), checkText);
        Map<?, ?> checkBody =
                mapper.read(checkText.substring("HTTP 422: ".length()).getBytes(), Map.class);
        Map<?, ?> checkErrors = (Map<?, ?>) checkBody.get("errors");
        assertTrue(checkErrors.containsKey("name"), checkText);
    }

    @Test
    void unmappedExceptionsReturnGeneric500WithoutLeakingDetails() throws Exception {
        server.close();
        App app = Jolt.create();
        app.get(
                        "/boom",
                        (req, res) -> {
                            throw new IllegalStateException("secret db password leaked");
                        })
                .tool("Trigger failure");
        Mcp.expose(app, "/mcp", McpOptions.defaults());
        server = app.listen(0);

        String call =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"get_boom\",\"arguments\":{}}}")
                        .body();
        Map<?, ?> result =
                (Map<?, ?>)
                        app.config().jsonMapper().read(call.getBytes(), Map.class).get("result");
        assertEquals(Boolean.TRUE, result.get("isError"), call);
        String text =
                String.valueOf(((Map<?, ?>) ((List<?>) result.get("content")).get(0)).get("text"));
        assertEquals("HTTP 500: Internal Server Error", text);
        assertFalse(text.contains("secret db password leaked"), text);
    }

    record NewTodo(String title, boolean urgent) {}

    sealed interface TodoLookup permits TodoFound, TodoMissing {}

    record TodoFound(String title) implements TodoLookup {}

    record TodoMissing(String error) implements TodoLookup {}

    sealed interface MultiSuccess permits FirstVariant, SecondVariant {}

    record FirstVariant(String a) implements MultiSuccess {}

    record SecondVariant(String b) implements MultiSuccess {}

    @Test
    @SuppressWarnings("unchecked")
    void typedBodyInputSchemaEmitsRecordPropertiesAndRequiresBody() throws Exception {
        server.close();
        App app = Jolt.create();
        app.post("/todos", NewTodo.class, (req, in) -> new Todo(in.title())).tool("Create a todo");
        Mcp.expose(app, "/mcp", McpOptions.defaults());
        server = app.listen(0);

        JsonMapper mapper = app.config().jsonMapper();
        String list = rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").body();
        Map<String, Map<?, ?>> byName = toolsByName(mapper, list);
        Map<?, ?> postTodos = byName.get("post_todos");
        assertNotNull(postTodos, list);

        Map<?, ?> inputSchema = (Map<?, ?>) postTodos.get("inputSchema");
        List<?> required = (List<?>) inputSchema.get("required");
        assertTrue(required.contains("body"), list);

        Map<?, ?> props = (Map<?, ?>) inputSchema.get("properties");
        Map<?, ?> body = (Map<?, ?>) props.get("body");
        assertEquals("object", body.get("type"), list);
        assertEquals("JSON request body", body.get("description"), list);

        Map<?, ?> bodyProps = (Map<?, ?>) body.get("properties");
        Map<?, ?> titleSchema = (Map<?, ?>) bodyProps.get("title");
        assertEquals("string", titleSchema.get("type"), list);
        Map<?, ?> urgentSchema = (Map<?, ?>) bodyProps.get("urgent");
        assertEquals("boolean", urgentSchema.get("type"), list);
        List<?> bodyRequired = (List<?>) body.get("required");
        assertTrue(bodyRequired.contains("title"), list);
        assertTrue(bodyRequired.contains("urgent"), list);
    }

    @Test
    @SuppressWarnings("unchecked")
    void outputSchemaAndStructuredContentWorkForReturnsAndOutcomes() throws Exception {
        server.close();
        App app = Jolt.create();
        OutcomeMap<TodoLookup> lookupOutcomes =
                OutcomeMap.of(TodoLookup.class)
                        .on(TodoFound.class, 200)
                        .on(TodoMissing.class, 404)
                        .build();
        OutcomeMap<MultiSuccess> multiOutcomes =
                OutcomeMap.of(MultiSuccess.class)
                        .on(FirstVariant.class, 200)
                        .on(SecondVariant.class, 201)
                        .build();

        app.get("/todos/:id", (req, res) -> res.json(new Todo("item " + req.param("id"))))
                .returns(Todo.class)
                .tool("Get todo");
        app.get(
                        "/lookup/:id",
                        lookupOutcomes,
                        req ->
                                "missing".equals(req.param("id"))
                                        ? new TodoMissing("not found")
                                        : new TodoFound("found " + req.param("id")))
                .tool("Lookup todo");
        app.get("/multi", multiOutcomes, req -> new FirstVariant("one")).tool("Multi outcome");
        app.get("/list", (req, res) -> res.json(List.of("a", "b")))
                .returns(List.class)
                .tool("List tags");
        Mcp.expose(app, "/mcp", McpOptions.defaults());
        server = app.listen(0);

        JsonMapper mapper = app.config().jsonMapper();
        String list = rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").body();
        Map<String, Map<?, ?>> byName = toolsByName(mapper, list);

        Map<?, ?> getTodoOut = (Map<?, ?>) byName.get("get_todos_id").get("outputSchema");
        assertNotNull(getTodoOut, list);
        assertEquals("object", getTodoOut.get("type"));
        assertEquals(
                "string",
                ((Map<?, ?>) ((Map<?, ?>) getTodoOut.get("properties")).get("title")).get("type"));

        Map<?, ?> lookupOut = (Map<?, ?>) byName.get("get_lookup_id").get("outputSchema");
        assertNotNull(lookupOut, list);
        assertEquals("object", lookupOut.get("type"));
        assertEquals(
                "string",
                ((Map<?, ?>) ((Map<?, ?>) lookupOut.get("properties")).get("title")).get("type"));

        assertNull(byName.get("get_multi").get("outputSchema"), list);
        assertNull(byName.get("get_list").get("outputSchema"), list);

        String okCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"get_todos_id\",\"arguments\":{\"id\":\"5\"}}}")
                        .body();
        Map<?, ?> okResult =
                (Map<?, ?>)
                        mapper.read(okCall.getBytes(StandardCharsets.UTF_8), Map.class)
                                .get("result");
        assertEquals(Boolean.FALSE, okResult.get("isError"), okCall);
        assertNotNull(okResult.get("content"), okCall);
        Map<?, ?> structured = (Map<?, ?>) okResult.get("structuredContent");
        assertNotNull(structured, okCall);
        assertEquals("item 5", structured.get("title"));

        String arrayCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"get_list\",\"arguments\":{}}}")
                        .body();
        Map<?, ?> arrayResult =
                (Map<?, ?>)
                        mapper.read(arrayCall.getBytes(StandardCharsets.UTF_8), Map.class)
                                .get("result");
        assertEquals(Boolean.FALSE, arrayResult.get("isError"), arrayCall);
        assertFalse(arrayResult.containsKey("structuredContent"), arrayCall);

        String errCall =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":"
                                + "{\"name\":\"get_lookup_id\",\"arguments\":{\"id\":\"missing\"}}}")
                        .body();
        Map<?, ?> errResult =
                (Map<?, ?>)
                        mapper.read(errCall.getBytes(StandardCharsets.UTF_8), Map.class)
                                .get("result");
        assertEquals(Boolean.TRUE, errResult.get("isError"), errCall);
        assertFalse(errResult.containsKey("structuredContent"), errCall);
    }

    @Test
    @SuppressWarnings("unchecked")
    void annotationsAndMetadataReflectHttpMethodsFeatureAndCapability() throws Exception {
        server.close();
        App app = Jolt.create();
        Capability<String> admin = Capability.of("admin", req -> "admin-user");
        app.feature(
                new Feature() {
                    @Override
                    public String name() {
                        return "todos";
                    }

                    @Override
                    public String basePath() {
                        return "/todos";
                    }

                    @Override
                    public void register(FeatureContext ctx) {
                        ctx.routes().get("/", (req, res) -> res.json(Map.of())).tool("List todos");
                        ctx.routes()
                                .post("/", NewTodo.class, (req, in) -> new Todo(in.title()))
                                .tool("Create todo [feature:todos]");
                        ctx.routes()
                                .put("/:id", NewTodo.class, (req, in) -> new Todo(in.title()))
                                .tool("Replace todo");
                        ctx.routes()
                                .scoped(
                                        admin,
                                        r ->
                                                r.delete("/:id", (cap, req) -> {})
                                                        .tool("Delete todo"));
                    }
                });
        Mcp.expose(app, "/mcp", McpOptions.defaults());
        server = app.listen(0);

        JsonMapper mapper = app.config().jsonMapper();
        String list = rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").body();
        Map<String, Map<?, ?>> byName = toolsByName(mapper, list);

        Map<?, ?> getAnn = (Map<?, ?>) byName.get("get_todos").get("annotations");
        assertEquals(Boolean.TRUE, getAnn.get("readOnlyHint"));
        assertEquals(Boolean.FALSE, getAnn.get("destructiveHint"));
        assertEquals(Boolean.TRUE, getAnn.get("idempotentHint"));
        assertEquals(Boolean.FALSE, getAnn.get("openWorldHint"));
        assertEquals("List todos [feature:todos]", byName.get("get_todos").get("description"));

        Map<?, ?> postAnn = (Map<?, ?>) byName.get("post_todos").get("annotations");
        assertEquals(Boolean.FALSE, postAnn.get("readOnlyHint"));
        assertEquals(Boolean.FALSE, postAnn.get("destructiveHint"));
        assertEquals(Boolean.FALSE, postAnn.get("idempotentHint"));
        assertEquals(Boolean.FALSE, postAnn.get("openWorldHint"));
        assertEquals("Create todo [feature:todos]", byName.get("post_todos").get("description"));

        Map<?, ?> putAnn = (Map<?, ?>) byName.get("put_todos_id").get("annotations");
        assertEquals(Boolean.FALSE, putAnn.get("readOnlyHint"));
        assertEquals(Boolean.FALSE, putAnn.get("destructiveHint"));
        assertEquals(Boolean.TRUE, putAnn.get("idempotentHint"));
        assertEquals(Boolean.FALSE, putAnn.get("openWorldHint"));

        Map<?, ?> delAnn = (Map<?, ?>) byName.get("delete_todos_id").get("annotations");
        assertEquals(Boolean.FALSE, delAnn.get("readOnlyHint"));
        assertEquals(Boolean.TRUE, delAnn.get("destructiveHint"));
        assertEquals(Boolean.TRUE, delAnn.get("idempotentHint"));
        assertEquals(Boolean.FALSE, delAnn.get("openWorldHint"));
        assertEquals(
                "Delete todo [feature:todos] [auth:admin]",
                byName.get("delete_todos_id").get("description"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void resourcesAreOptInAndServeLlmsOpenApiAndRoutes() throws Exception {
        JsonMapper mapper = JoltConfig.defaults().jsonMapper();

        String initDisabled =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}")
                        .body();
        Map<?, ?> initDisabledCaps =
                (Map<?, ?>)
                        ((Map<?, ?>)
                                        mapper.read(
                                                        initDisabled.getBytes(
                                                                StandardCharsets.UTF_8),
                                                        Map.class)
                                                .get("result"))
                                .get("capabilities");
        assertFalse(initDisabledCaps.containsKey("resources"), initDisabled);
        assertTrue(
                rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"resources/list\"}")
                        .body()
                        .contains("-32601"));
        assertTrue(
                rpc("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"resources/read\",\"params\":{\"uri\":\"jolt://llms.txt\"}}")
                        .body()
                        .contains("-32601"));

        server.close();
        App app = Jolt.create();
        app.post("/todos", NewTodo.class, (req, in) -> new Todo(in.title()))
                .returns(Todo.class)
                .tool("Create a todo");
        Mcp.expose(app, "/mcp", McpOptions.defaults().name("todo-api").exposeResources());
        server = app.listen(0);

        String initEnabled =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"initialize\",\"params\":{}}")
                        .body();
        Map<?, ?> initEnabledCaps =
                (Map<?, ?>)
                        ((Map<?, ?>)
                                        mapper.read(
                                                        initEnabled.getBytes(
                                                                StandardCharsets.UTF_8),
                                                        Map.class)
                                                .get("result"))
                                .get("capabilities");
        assertTrue(initEnabledCaps.containsKey("resources"), initEnabled);

        String resList =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"resources/list\"}").body();
        List<Map<?, ?>> resources =
                (List<Map<?, ?>>)
                        ((Map<?, ?>)
                                        mapper.read(
                                                        resList.getBytes(StandardCharsets.UTF_8),
                                                        Map.class)
                                                .get("result"))
                                .get("resources");
        assertEquals(3, resources.size(), resList);
        List<String> uris = resources.stream().map(r -> String.valueOf(r.get("uri"))).toList();
        assertTrue(uris.contains("jolt://llms.txt"), resList);
        assertTrue(uris.contains("jolt://openapi.json"), resList);
        assertTrue(uris.contains("jolt://routes"), resList);

        String llmsRead =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"resources/read\",\"params\":{\"uri\":\"jolt://llms.txt\"}}")
                        .body();
        Map<?, ?> llmsEntry = firstResourceContent(mapper, llmsRead);
        assertEquals("jolt://llms.txt", llmsEntry.get("uri"));
        assertEquals("text/markdown", llmsEntry.get("mimeType"));
        String llmsText = String.valueOf(llmsEntry.get("text"));
        assertTrue(llmsText.contains("# todo-api"), llmsText);
        assertTrue(llmsText.contains("POST /todos"), llmsText);

        String openApiRead =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"resources/read\",\"params\":{\"uri\":\"jolt://openapi.json\"}}")
                        .body();
        Map<?, ?> openApiEntry = firstResourceContent(mapper, openApiRead);
        assertEquals("application/json", openApiEntry.get("mimeType"));
        Map<?, ?> openApiDoc =
                mapper.read(
                        String.valueOf(openApiEntry.get("text")).getBytes(StandardCharsets.UTF_8),
                        Map.class);
        assertTrue(openApiDoc.containsKey("openapi"), String.valueOf(openApiEntry.get("text")));

        String routesRead =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":14,\"method\":\"resources/read\",\"params\":{\"uri\":\"jolt://routes\"}}")
                        .body();
        Map<?, ?> routesEntry = firstResourceContent(mapper, routesRead);
        assertEquals("application/json", routesEntry.get("mimeType"));
        List<?> routesJson =
                mapper.read(
                        String.valueOf(routesEntry.get("text")).getBytes(StandardCharsets.UTF_8),
                        List.class);
        assertTrue(
                routesJson.stream()
                        .anyMatch(
                                e ->
                                        e instanceof Map<?, ?> m
                                                && "POST".equals(m.get("method"))
                                                && "/todos".equals(m.get("path"))
                                                && "Create a todo".equals(m.get("tool"))),
                String.valueOf(routesEntry.get("text")));

        String unknownRead =
                rpc("{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"resources/read\",\"params\":{\"uri\":\"jolt://missing\"}}")
                        .body();
        assertTrue(unknownRead.contains("-32602"), unknownRead);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<?, ?>> toolsByName(JsonMapper mapper, String jsonRpcBody) {
        Map<?, ?> rpc = mapper.read(jsonRpcBody.getBytes(StandardCharsets.UTF_8), Map.class);
        Map<?, ?> result = (Map<?, ?>) rpc.get("result");
        List<Map<?, ?>> tools = (List<Map<?, ?>>) result.get("tools");
        Map<String, Map<?, ?>> out = new LinkedHashMap<>();
        for (Map<?, ?> t : tools) {
            out.put(String.valueOf(t.get("name")), t);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> firstResourceContent(JsonMapper mapper, String jsonRpcBody) {
        Map<?, ?> rpc = mapper.read(jsonRpcBody.getBytes(StandardCharsets.UTF_8), Map.class);
        Map<?, ?> result = (Map<?, ?>) rpc.get("result");
        List<Map<?, ?>> contents = (List<Map<?, ?>>) result.get("contents");
        return contents.get(0);
    }
}
