package in.jolt;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.internal.json.Json;
import in.jolt.test.RouteAudit;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContractsVerifyAndRouteAuditTest {

    record Order(String id, int total) {}

    record CreateOrder(String sku, int qty) {}

    sealed interface OrderOutcome permits OrderCreated, OrderRejected {}

    record OrderCreated(String id) implements OrderOutcome {}

    record OrderRejected(String reason) implements OrderOutcome {}

    private static final OutcomeMap<OrderOutcome> ORDER_OUTCOMES =
            OutcomeMap.of(OrderOutcome.class)
                    .on(OrderCreated.class, 201)
                    .on(OrderRejected.class, 422)
                    .build();

    private static Feature ordersFeature(Capability<String> auth) {
        return new Feature() {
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
                ctx.routes()
                        .get("/list", (req, res) -> res.json(List.of()))
                        .returns(Order.class)
                        .tool("List orders");
                ctx.routes()
                        .scoped(
                                auth,
                                r -> {
                                    r.post(
                                                    "/",
                                                    CreateOrder.class,
                                                    ORDER_OUTCOMES,
                                                    (cap, p, body) -> new OrderCreated("o-1"))
                                            .tool("Create order")
                                            .previewable();
                                    r.delete("/:id", (cap, p) -> {});
                                });
            }
        };
    }

    @Test
    @SuppressWarnings("unchecked")
    void openApiEmitsFeatureAndPreviewableExtensionsAndRespectsTitle() {
        Capability<String> jwt = Capability.of("jwt", req -> "u1");
        App app = Jolt.create();
        app.feature(ordersFeature(jwt));
        app.get("/health", (req, res) -> res.text("ok"));

        String defaultJson = Contracts.openApi(app);
        Map<String, Object> defaultDoc = (Map<String, Object>) Json.parse(defaultJson);
        assertEquals("Jolt App", ((Map<String, Object>) defaultDoc.get("info")).get("title"));

        String titledJson = Contracts.openApi(app, "Order Service");
        Map<String, Object> doc = (Map<String, Object>) Json.parse(titledJson);
        assertEquals("Order Service", ((Map<String, Object>) doc.get("info")).get("title"));

        Map<String, Object> paths = (Map<String, Object>) doc.get("paths");
        Map<String, Object> listOp =
                (Map<String, Object>) ((Map<String, Object>) paths.get("/orders/list")).get("get");
        assertEquals("orders", listOp.get("x-jolt-feature"));
        assertNull(listOp.get("x-jolt-previewable"));
        assertNull(listOp.get("x-jolt-capability"));
        assertTrue(((Map<?, ?>) listOp.get("responses")).containsKey("200"));

        Map<String, Object> createOp =
                (Map<String, Object>) ((Map<String, Object>) paths.get("/orders")).get("post");
        assertEquals("orders", createOp.get("x-jolt-feature"));
        assertEquals(Boolean.TRUE, createOp.get("x-jolt-previewable"));
        assertEquals("jwt", createOp.get("x-jolt-capability"));
        assertTrue(createOp.containsKey("requestBody"));
        assertTrue(((Map<?, ?>) createOp.get("responses")).containsKey("201"));
        assertTrue(((Map<?, ?>) createOp.get("responses")).containsKey("422"));

        Map<String, Object> healthOp =
                (Map<String, Object>) ((Map<String, Object>) paths.get("/health")).get("get");
        assertNull(healthOp.get("x-jolt-feature"));
        assertNull(healthOp.get("x-jolt-previewable"));
    }

    @Test
    void verifyAndVerifyOpenApiPassOnMatchAndNormalizeCrlf(@TempDir Path tempDir)
            throws IOException {
        Capability<String> jwt = Capability.of("jwt", req -> "u1");
        App app = Jolt.create();
        app.feature(ordersFeature(jwt));

        Path tsOut = tempDir.resolve("client.ts");
        Path llmsOut = tempDir.resolve("llms.txt");
        Path openApiOut = tempDir.resolve("openapi.json");

        Contracts.write(app, tsOut, llmsOut);
        Files.writeString(openApiOut, Contracts.openApi(app, "Orders API"), StandardCharsets.UTF_8);

        assertDoesNotThrow(() -> Contracts.verify(app, tsOut, llmsOut));
        assertDoesNotThrow(() -> Contracts.verifyOpenApi(app, openApiOut, "Orders API"));
        assertDoesNotThrow(() -> Contracts.verify(app, null, llmsOut));
        assertDoesNotThrow(() -> Contracts.verify(app, tsOut, null));

        String tsCrlf = Contracts.typescript(app).replace("\n", "\r\n");
        String llmsCrlf = Contracts.llmsTxt(app, "Orders API").replace("\n", "\r\n");
        String openApiCrlf = Contracts.openApi(app).replace("\n", "\r\n");
        Files.writeString(tsOut, tsCrlf, StandardCharsets.UTF_8);
        Files.writeString(llmsOut, llmsCrlf, StandardCharsets.UTF_8);
        Files.writeString(openApiOut, openApiCrlf, StandardCharsets.UTF_8);

        assertDoesNotThrow(() -> Contracts.verify(app, tsOut, llmsOut, "Orders API"));
        assertDoesNotThrow(() -> Contracts.verifyOpenApi(app, openApiOut));
    }

    @Test
    void verifyReportsMissingFilesAndCompactCappedDriftDiff(@TempDir Path tempDir)
            throws IOException {
        App app = Jolt.create();
        app.get("/orders", (req, res) -> res.json(List.of())).returns(Order.class);

        Path missingTs = tempDir.resolve("missing.ts");
        Path missingLlms = tempDir.resolve("missing-llms.txt");
        Path missingOpenApi = tempDir.resolve("missing-openapi.json");

        AssertionError missingTsErr =
                assertThrows(AssertionError.class, () -> Contracts.verify(app, missingTs, null));
        assertTrue(missingTsErr.getMessage().contains("Contract file missing: " + missingTs));
        assertTrue(missingTsErr.getMessage().contains("expected "));
        assertTrue(missingTsErr.getMessage().contains(" lines)"));

        AssertionError missingLlmsErr =
                assertThrows(AssertionError.class, () -> Contracts.verify(app, null, missingLlms));
        assertTrue(missingLlmsErr.getMessage().contains("Contract file missing: " + missingLlms));

        AssertionError missingOpenApiErr =
                assertThrows(
                        AssertionError.class, () -> Contracts.verifyOpenApi(app, missingOpenApi));
        assertTrue(
                missingOpenApiErr
                        .getMessage()
                        .contains("Contract file missing: " + missingOpenApi));

        Path tsOut = tempDir.resolve("client.ts");
        Path llmsOut = tempDir.resolve("llms.txt");
        Path openApiOut = tempDir.resolve("openapi.json");
        Contracts.write(app, tsOut, llmsOut);
        Files.writeString(openApiOut, Contracts.openApi(app), StandardCharsets.UTF_8);

        app.post("/orders", CreateOrder.class, (req, body) -> new Order("2", body.qty()))
                .returns(Order.class);

        AssertionError llmsDrift =
                assertThrows(AssertionError.class, () -> Contracts.verify(app, null, llmsOut));
        String llmsMsg = llmsDrift.getMessage();
        assertTrue(llmsMsg.startsWith("Contract drift detected in " + llmsOut + ":\n"));
        assertTrue(llmsMsg.contains("- ") || llmsMsg.contains("+ "));

        AssertionError openApiDrift =
                assertThrows(AssertionError.class, () -> Contracts.verifyOpenApi(app, openApiOut));
        assertTrue(
                openApiDrift
                        .getMessage()
                        .startsWith("Contract drift detected in " + openApiOut + ":\n"));

        StringBuilder staleTs = new StringBuilder();
        for (int i = 1; i <= 50; i++) {
            staleTs.append("stale line ").append(i).append('\n');
        }
        Files.writeString(tsOut, staleTs.toString(), StandardCharsets.UTF_8);

        AssertionError cappedDrift =
                assertThrows(AssertionError.class, () -> Contracts.verify(app, tsOut, null));
        String cappedMsg = cappedDrift.getMessage();
        assertTrue(cappedMsg.contains("- 1: stale line 1"));
        assertTrue(cappedMsg.contains("+ 1: /* Generated by Jolt Contracts."));
        assertTrue(cappedMsg.contains("more lines differ)"));
        long diffLines =
                cappedMsg
                        .lines()
                        .filter(line -> line.startsWith("- ") || line.startsWith("+ "))
                        .count();
        assertEquals(40L, diffLines);
    }

    @Test
    void routeAuditPassesForCompliantAppAndExemptsInternalRoutes() {
        Capability<String> jwt = Capability.of("jwt", req -> "u1");
        App app = Jolt.create(JoltConfig.defaults().problemJson(true));
        app.exposeRoutes();
        app.exposeMetrics();
        app.exposeAgentMap();
        app.feature(ordersFeature(jwt));

        RouteAudit audit =
                RouteAudit.of(app)
                        .requireCapabilityOnMutations()
                        .requireTypedContracts()
                        .requireFeatureOwnership()
                        .requireProblemJson();

        assertEquals(List.of(), audit.violations());
        assertDoesNotThrow(audit::assertClean);
    }

    @Test
    void routeAuditDetectsIndividualRuleFailuresAndAggregatesViolations() {
        Capability<String> jwt = Capability.of("jwt", req -> "u1");
        App app = Jolt.create();
        app.post("/raw-post", (req, res) -> res.text("ok"));
        app.put("/raw-put", (req, res) -> res.text("ok"));
        app.patch("/raw-patch", (req, res) -> res.text("ok"));
        app.delete("/raw-delete", (req, res) -> res.status(204));
        app.get("/untyped-get", (req, res) -> res.text("ok"));
        app.route(
                "DELETE",
                "/typed-delete-no-out",
                (req, res) -> res.status(204),
                "jwt",
                CreateOrder.class,
                null);
        app.scoped(
                jwt,
                r -> r.get("/scoped-no-feature", (c, p) -> new Order("1", 1)).returns(Order.class));

        List<String> mutationViolations =
                RouteAudit.of(app).requireCapabilityOnMutations().violations();
        assertEquals(4, mutationViolations.size());
        assertTrue(mutationViolations.stream().anyMatch(v -> v.contains("POST /raw-post")));
        assertTrue(mutationViolations.stream().anyMatch(v -> v.contains("PUT /raw-put")));
        assertTrue(mutationViolations.stream().anyMatch(v -> v.contains("PATCH /raw-patch")));
        assertTrue(mutationViolations.stream().anyMatch(v -> v.contains("DELETE /raw-delete")));

        List<String> typedViolations = RouteAudit.of(app).requireTypedContracts().violations();
        assertTrue(typedViolations.stream().anyMatch(v -> v.contains("GET /untyped-get")));
        assertTrue(
                typedViolations.stream().anyMatch(v -> v.contains("DELETE /typed-delete-no-out")));
        assertFalse(typedViolations.stream().anyMatch(v -> v.contains("DELETE /raw-delete")));

        List<String> featureViolations = RouteAudit.of(app).requireFeatureOwnership().violations();
        assertEquals(7, featureViolations.size());
        assertTrue(featureViolations.stream().anyMatch(v -> v.contains("GET /scoped-no-feature")));

        List<String> problemViolations = RouteAudit.of(app).requireProblemJson().violations();
        assertEquals(1, problemViolations.size());
        assertTrue(problemViolations.get(0).contains("problemJson"));

        RouteAudit all =
                RouteAudit.of(app)
                        .requireCapabilityOnMutations()
                        .requireTypedContracts()
                        .requireFeatureOwnership()
                        .requireProblemJson();
        List<String> allViolations = all.violations();
        AssertionError err = assertThrows(AssertionError.class, all::assertClean);
        String msg = err.getMessage();
        assertTrue(
                msg.startsWith(
                        "RouteAudit failed with " + allViolations.size() + " violation(s):\n"));
        assertTrue(msg.contains("1. "));
        assertTrue(msg.contains(allViolations.size() + ". "));
    }

    @Test
    void routeAuditAllowlistSupportsExactAndTrailingWildcardPatterns() {
        App app = Jolt.create(JoltConfig.defaults().problemJson(true));
        app.get("/health", (req, res) -> res.text("ok"));
        app.get("/health/live", (req, res) -> res.text("ok"));
        app.post("/public", (req, res) -> res.text("ok"));
        app.post("/public/webhooks/stripe", (req, res) -> res.text("ok"));
        app.post("/public-extra", (req, res) -> res.text("ok"));

        RouteAudit audit =
                RouteAudit.of(app)
                        .requireCapabilityOnMutations("/public/*")
                        .requireTypedContracts("/health", "/public/*")
                        .requireFeatureOwnership("/health", "/public/*")
                        .requireProblemJson();

        List<String> violations = audit.violations();
        assertFalse(violations.stream().anyMatch(v -> v.contains("GET /health:")));
        assertFalse(violations.stream().anyMatch(v -> v.contains("POST /public:")));
        assertFalse(violations.stream().anyMatch(v -> v.contains("POST /public/webhooks/stripe:")));
        assertTrue(violations.stream().anyMatch(v -> v.contains("GET /health/live:")));
        assertTrue(violations.stream().anyMatch(v -> v.contains("POST /public-extra:")));
    }

    @Test
    void routeAuditRulesAreOptInAndRejectNullArguments() {
        App app = Jolt.create();
        app.post("/unguarded", (req, res) -> res.text("ok"));

        RouteAudit empty = RouteAudit.of(app);
        assertEquals(List.of(), empty.violations());
        assertDoesNotThrow(empty::assertClean);

        assertThrows(NullPointerException.class, () -> RouteAudit.of(null));
        assertThrows(
                NullPointerException.class,
                () -> RouteAudit.of(app).requireCapabilityOnMutations((String[]) null));
        assertThrows(
                NullPointerException.class,
                () -> RouteAudit.of(app).requireTypedContracts((String) null));
    }
}
