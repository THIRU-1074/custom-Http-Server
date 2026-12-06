package in.jolt.test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.App;
import in.jolt.HttpException;
import in.jolt.HttpStatus;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.Validate;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JoltTestTest {

    record Todo(String title) {}

    private JoltTest t;

    @BeforeEach
    void setUp() {
        App app = Jolt.create();
        app.use(
                (req, res, next) -> {
                    res.header("X-Seen", "yes");
                    next.run();
                });
        app.get("/hello/:name", (req, res) -> res.text("hi " + req.param("name")));
        app.get("/q", (req, res) -> res.text(req.query("a") + "|" + req.header("X-Token")));
        app.post("/todos", (req, res) -> res.status(201).json(req.body(Todo.class)));
        app.put("/raw", (req, res) -> res.send(req.body()));
        app.delete("/v", (req, res) -> res.text(req.method()));
        app.patch("/v", (req, res) -> res.text(req.method()));
        app.head("/v", (req, res) -> res.text(req.method()));
        app.options("/v", (req, res) -> res.text(req.method()));
        app.get("/teapot", (req, res) -> res.status(418).text("short"));
        app.get(
                "/fail",
                (req, res) -> {
                    throw new HttpException(409, "nope");
                });
        app.get("/boom", (req, res) -> res.text(null));
        t = JoltTest.of(app);
    }

    @Test
    void errorRepliesKeepMiddlewareHeadersLikeTheSocketPath() {
        t.get("/fail").expect(409).body("nope").header("x-seen", "yes");
        t.get("/boom").expect(500).header("x-seen", "yes");
    }

    @Test
    void runsMiddlewareAndRoutesWithPathParams() {
        t.get("/hello/Ada").expect(200).body("hi Ada").header("x-seen", "yes");
    }

    @Test
    void decodesPathAndPassesQueryAndHeaders() {
        t.get("/hello/caf%C3%A9").expect(200).body("hi café");
        t.get("/q?a=x%20y").header("X-Token", "k").expect(200).body("x y|k");
    }

    @Test
    void jsonBodiesRoundTrip() {
        var r = t.post("/todos").json(new Todo("milk")).expect(201);
        assertEquals(new Todo("milk"), r.json(Todo.class));
        r.header("Content-Type", "application/json; charset=utf-8").bodyContains("milk");
    }

    @Test
    void rawAndTextBodiesAreSent() {
        var r = t.put("/raw").body(new byte[] {0, (byte) 0xFF}).expect(200);
        assertArrayEquals(new byte[] {0, (byte) 0xFF}, r.bytes());
        t.put("/raw").text("plain").expect(200).body("plain");
    }

    @Test
    void errorsMapLikeTheServer() {
        t.get("/nowhere").expect(404).bodyContains("No route GET /nowhere");
        t.get("/fail").expect(409).body("nope");
        t.post("/todos").text("{").expect(400);
        t.get("/teapot").expect(418).body("short");
        t.get("/nowhere").expect(HttpStatus.NOT_FOUND);
    }

    @Test
    void unhandledExceptionsBecome500() {
        t.get("/boom").expect(500).body("Internal Server Error");
    }

    @Test
    void failedAssertionsThrowAssertionErrorWithContext() {
        var e = assertThrows(AssertionError.class, () -> t.get("/hello/x").expect(201));
        assertEquals(
                "GET /hello/x: expected status <201> but was <200>, body=hi x", e.getMessage());
        assertThrows(AssertionError.class, () -> t.get("/hello/x").expect(200).body("no"));
        assertThrows(AssertionError.class, () -> t.get("/hello/x").expect(200).header("A", "b"));
        assertThrows(AssertionError.class, () -> t.get("/hello/x").expect(200).bodyContains("zz"));
    }

    @Test
    void missingHeaderIsNullAndPathMustBeAbsolute() {
        assertNull(t.get("/hello/x").send().header("Nope"));
        assertThrows(IllegalArgumentException.class, () -> t.get("x").send());
    }

    @Test
    void allVerbsAreAvailable() {
        t.delete("/v").expect(200).body("DELETE");
        t.patch("/v").expect(200).body("PATCH");
        t.head("/v").expect(200);
        t.options("/v").expect(200).body("OPTIONS");
        t.call("PATCH", "/v").expect(HttpStatus.OK);
    }

    @Test
    void fluentHeaderHelpersSendExpectedHeadersAndRejectNull() {
        App app = Jolt.create();
        app.post(
                "/inspect",
                (req, res) ->
                        res.text(
                                req.header("Authorization")
                                        + "|"
                                        + req.header("Idempotency-Key")
                                        + "|"
                                        + req.header("Prefer")
                                        + "|"
                                        + req.header("X-Confirm-Token")));
        JoltTest client = JoltTest.of(app);

        client.post("/inspect")
                .bearer("tok-1")
                .idempotencyKey("idem-1")
                .dryRun()
                .confirmToken("conf-1")
                .expect(200)
                .body("Bearer tok-1|idem-1|dry-run|conf-1");

        assertThrows(NullPointerException.class, () -> client.get("/inspect").bearer(null));
        assertThrows(NullPointerException.class, () -> client.get("/inspect").idempotencyKey(null));
        assertThrows(NullPointerException.class, () -> client.get("/inspect").confirmToken(null));
    }

    @Test
    void problemErrorAssertsFieldPresenceAndFragment() {
        App app = Jolt.create(JoltConfig.defaults().problemJson(true));
        app.post(
                "/items",
                Todo.class,
                Validate.with(
                        (in, r) ->
                                r.notBlank("title", in.title())
                                        .error("customer.email", "must be a valid email"),
                        (p, in) -> in));
        app.get(
                "/blank-err",
                (req, res) -> res.status(422).json(Map.of("errors", Map.of("title", "   "))));
        app.get("/no-errors", (req, res) -> res.status(422).json(Map.of("title", "Unprocessable")));
        JoltTest client = JoltTest.of(app);

        client.post("/items")
                .json(new Todo(""))
                .expect(422)
                .problemError("title")
                .problemError("title", "blank")
                .problemError("customer.email", "valid email");

        var missing =
                assertThrows(
                        AssertionError.class,
                        () ->
                                client.post("/items")
                                        .json(new Todo(""))
                                        .expect(422)
                                        .problemError("nope"));
        assertTrue(missing.getMessage().contains("errors.nope"), missing.getMessage());
        assertTrue(missing.getMessage().contains("body="), missing.getMessage());

        var wrongFrag =
                assertThrows(
                        AssertionError.class,
                        () ->
                                client.post("/items")
                                        .json(new Todo(""))
                                        .expect(422)
                                        .problemError("title", "xyz"));
        assertTrue(wrongFrag.getMessage().contains("xyz"), wrongFrag.getMessage());
        assertTrue(wrongFrag.getMessage().contains("body="), wrongFrag.getMessage());

        assertThrows(
                AssertionError.class,
                () -> client.get("/blank-err").expect(422).problemError("title"));
        assertThrows(
                AssertionError.class,
                () -> client.get("/no-errors").expect(422).problemError("title"));
    }

    @Test
    void statusFailureIncludesRequestIdAndBoundedSanitizedBody() {
        App app = Jolt.create();
        app.get(
                "/req-id",
                (req, res) ->
                        res.header("X-Request-Id", "req-abc-123")
                                .status(400)
                                .text("bad\r\n\tinput\u0007here"));
        app.get("/empty", (req, res) -> res.status(204).send(new byte[0]));
        app.get("/long", (req, res) -> res.status(400).text("x".repeat(600)));
        app.get("/exact512", (req, res) -> res.status(400).text("y".repeat(512)));
        app.get(
                "/img",
                (req, res) ->
                        res.header("Content-Type", "image/png")
                                .status(500)
                                .send(new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47}));
        app.get(
                "/nul",
                (req, res) ->
                        res.header("Content-Type", "text/plain")
                                .status(500)
                                .send(new byte[] {0x41, 0x00, 0x42}));
        app.get("/plain", (req, res) -> res.status(502).text("bad gateway\nupstream down"));
        JoltTest client = JoltTest.of(app);

        var reqIdErr = assertThrows(AssertionError.class, () -> client.get("/req-id").expect(200));
        assertEquals(
                "GET /req-id: expected status <200> but was <400>, requestId=req-abc-123, body=bad input here",
                reqIdErr.getMessage());

        var emptyErr = assertThrows(AssertionError.class, () -> client.get("/empty").expect(200));
        assertEquals("GET /empty: expected status <200> but was <204>", emptyErr.getMessage());

        var longErr = assertThrows(AssertionError.class, () -> client.get("/long").expect(200));
        assertEquals(
                "GET /long: expected status <200> but was <400>, body=" + "x".repeat(512) + "...",
                longErr.getMessage());

        var exactErr =
                assertThrows(AssertionError.class, () -> client.get("/exact512").expect(200));
        assertEquals(
                "GET /exact512: expected status <200> but was <400>, body=" + "y".repeat(512),
                exactErr.getMessage());
        assertFalse(exactErr.getMessage().endsWith("..."), exactErr.getMessage());

        var imgErr = assertThrows(AssertionError.class, () -> client.get("/img").expect(200));
        assertEquals(
                "GET /img: expected status <200> but was <500>, body=<binary 4 bytes>",
                imgErr.getMessage());

        var nulErr = assertThrows(AssertionError.class, () -> client.get("/nul").expect(200));
        assertEquals(
                "GET /nul: expected status <200> but was <500>, body=<binary 3 bytes>",
                nulErr.getMessage());

        var nonJsonErr =
                assertThrows(
                        AssertionError.class,
                        () -> client.get("/plain").send().jsonEquals("ok", true));
        assertEquals(
                "GET /plain: body is not valid JSON (status 502, body=bad gateway upstream down)",
                nonJsonErr.getMessage());
    }
}
