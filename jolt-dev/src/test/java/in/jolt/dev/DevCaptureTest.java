package in.jolt.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.JoltConfig;
import in.jolt.JsonMapper;
import in.jolt.Request;
import in.jolt.RequestId;
import in.jolt.Response;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DevCaptureTest {

    private static final JsonMapper JSON = JoltConfig.defaults().jsonMapper();

    @Test
    void exchangeKeepsAllowlistedHeadersAndRedactsSecrets() throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json");
        headers.put("Authorization", "Bearer tok-SECRET-1");
        headers.put("Cookie", "sid=cookie-SECRET-2");
        headers.put("X-Api-Key", "key-SECRET-3");
        headers.put("X-Session-Id", "sess-SECRET-4");
        headers.put("X-Confirm-Token", "confirm-SECRET-5");
        headers.put("Idempotency-Key", "idem-7");
        String body =
                "{\"name\":\"n\",\"Password\":\"pw-SECRET-6\",\"nested\":{\"apiKey\":\"k-SECRET-7\","
                        + "\"list\":[{\"access_token\":\"at-SECRET-8\"}]},\"refresh_token\":\"rt-SECRET-9\"}";
        Request req =
                new Request(
                        "POST",
                        "/login",
                        "token=q-SECRET-10&x=1",
                        headers,
                        body.getBytes(StandardCharsets.UTF_8),
                        JSON);
        Response res = new Response(JSON);
        RequestId.middleware()
                .handle(
                        req,
                        res,
                        () ->
                                res.status(200)
                                        .header("Set-Cookie", "sid=set-SECRET-11")
                                        .json(Map.of("ok", true, "secret", "s-SECRET-12")));

        DevCapture.Exchange e = DevCapture.exchange(req, res);
        assertEquals(req.id(), e.requestId());
        assertEquals(
                List.of("Content-Type", "Accept", "Idempotency-Key"),
                List.copyOf(e.requestHeaders().keySet()));
        assertTrue(e.bearer());
        assertEquals("token=%3Credacted%3E&x=1", e.rawQuery());
        assertTrue(e.requestBody().contains("\"name\":\"n\""));
        String all = e.toString() + DevCapture.testSource(e);
        assertFalse(all.contains("SECRET"), all);
        assertTrue(all.contains(DevCapture.REDACTED));
    }

    @Test
    void broadKeyRuleRedactsQueryAndBodyKeysButKeepsOrdinaryOnes() {
        String body =
                "{\"sessionId\":\"S1-SECRET\",\"apiKey\":\"S2-SECRET\",\"privateKey\":\"S3-SECRET\","
                        + "\"accessKey\":\"S4-SECRET\",\"x_auth\":\"S5-SECRET\",\"otp\":\"S6-SECRET\","
                        + "\"user-pin\":\"S7-SECRET\",\"jwt\":\"S8-SECRET\",\"credentials\":\"S9-SECRET\","
                        + "\"title\":\"t\",\"status\":\"open\",\"count\":2,\"shipping\":\"fast\","
                        + "\"design\":\"d\"}";
        Request req =
                new Request(
                        "POST",
                        "/x",
                        "key=AIza-SECRET&sig=Q-SECRET&X-Signature=Z-SECRET&title=t&status=1&count=2",
                        Map.of("Content-Type", "application/json"),
                        body.getBytes(StandardCharsets.UTF_8),
                        JSON);
        Response res = new Response(JSON);
        res.status(200)
                .json(Map.of("sessionId", "9f3a-SECRET", "status", "ok", "pinned", "no-SECRET"));
        DevCapture.Exchange e = DevCapture.exchange(req, res);
        assertEquals(
                "key=%3Credacted%3E&sig=%3Credacted%3E&X-Signature=%3Credacted%3E"
                        + "&title=t&status=1&count=2",
                e.rawQuery());
        String src = DevCapture.testSource(e);
        String all = e.toString() + src;
        assertFalse(all.replace("no-SECRET", "").contains("SECRET"), all);
        assertTrue(e.requestBody().contains("\"title\":\"t\""), e.requestBody());
        assertTrue(e.requestBody().contains("\"status\":\"open\""), e.requestBody());
        assertTrue(e.requestBody().contains("\"count\":2"), e.requestBody());
        assertTrue(e.requestBody().contains("\"shipping\":\"fast\""), e.requestBody());
        assertTrue(e.requestBody().contains("\"design\":\"d\""), e.requestBody());
        assertTrue(src.contains(".jsonEquals(\"status\", \"ok\")"), src);
        assertFalse(src.contains(".jsonEquals(\"sessionId\""), src);
    }

    @Test
    void sensitiveHeaderRule() {
        assertTrue(DevCapture.storableHeader("Content-Type"));
        assertTrue(DevCapture.storableHeader("Idempotency-Key"));
        for (String name :
                List.of(
                        "Authorization",
                        "Cookie",
                        "Set-Cookie",
                        "X-Confirm-Token",
                        "X-Api-Key",
                        "X-Auth-User",
                        "X-Session",
                        "X-Password",
                        "Client-Secret")) {
            assertFalse(DevCapture.storableHeader(name), name);
        }
    }

    @Test
    void oversizedAndBinaryBodiesAreNotStored() {
        byte[] big = new byte[DevCapture.MAX_BODY + 1];
        java.util.Arrays.fill(big, (byte) 'a');
        Request req =
                new Request("POST", "/x", "", Map.of("Content-Type", "text/plain"), big, JSON);
        Response res = new Response(JSON);
        res.status(200).send(new byte[] {1, 2, 3});
        DevCapture.Exchange e = DevCapture.exchange(req, res);
        assertNull(e.requestBody());
        assertNull(e.responseBody());
        assertFalse(e.bearer());
    }

    @Test
    void literalEscapesQuotesBackslashesControlAndNonAscii() {
        assertEquals(
                "\"a\\\"b\\\\c\\n\\t\\001\\177\\u00e9\\ud83d\\ude00\"",
                DevCapture.literal("a\"b\\c\n\t\u0001\u007f\u00e9\ud83d\ude00"));
    }

    @Test
    void methodNamesAreBoundedJavaIdentifiers() {
        assertEquals(
                "regressionPostTodosIdItems", DevCapture.methodName("POST", "/todos/:id/items"));
        assertEquals("regressionGetRoot", DevCapture.methodName("GET", "/"));
        String longName = DevCapture.methodName("GET", "/" + "segment/".repeat(20));
        assertEquals(60, longName.length());
        assertTrue(longName.matches("[A-Za-z][A-Za-z0-9]*"));
    }

    @Test
    void generatorAssertsStableScalarsOnly() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", 1);
        body.put("requestId", "abc");
        body.put("createdAt", "x");
        body.put("startTime", "x");
        body.put("timestamp", 5);
        body.put("ref", "123e4567-e89b-12d3-a456-426614174000");
        body.put("when", "2026-01-01T00:00:00Z");
        body.put("token", "t");
        body.put("nested", Map.of("a", 1));
        body.put("big", 5_000_000_000L);
        body.put("ratio", 1.5);
        body.put("name", "n");
        body.put("none", null);
        Request req = new Request("DELETE", "/a b", "", Map.of(), new byte[0], JSON);
        Response res = new Response(JSON);
        res.status(200).json(body);
        String src = DevCapture.testSource(DevCapture.exchange(req, res));
        assertTrue(src.contains(".delete(\"/a%20b\")"), src);
        assertTrue(src.contains(".expect(200)"), src);
        assertTrue(src.contains(".jsonEquals(\"big\", 5000000000L)"), src);
        assertTrue(src.contains(".jsonEquals(\"ratio\", 1.5)"), src);
        assertTrue(src.contains(".jsonEquals(\"name\", \"n\")"), src);
        assertTrue(src.contains(".jsonEquals(\"none\", null)"), src);
        for (String skipped :
                List.of(
                        "\"id\"",
                        "requestId",
                        "createdAt",
                        "startTime",
                        "timestamp",
                        "\"ref\"",
                        "\"when\"",
                        "\"token\"",
                        "nested")) {
            assertFalse(src.contains(skipped), skipped + " in " + src);
        }
    }

    @Test
    void ringEvictsOldest() throws Exception {
        DevCapture capture = new DevCapture(2);
        String[] ids = new String[3];
        for (int i = 0; i < 3; i++) {
            Request req = new Request("GET", "/p" + i, "", Map.of(), new byte[0], JSON);
            Response res = new Response(JSON);
            RequestId.middleware().handle(req, res, () -> res.text("ok"));
            capture.record(req, res);
            ids[i] = req.id();
        }
        assertNull(capture.get(ids[0]));
        assertEquals("/p1", capture.get(ids[1]).path());
        assertEquals("/p2", capture.get(ids[2]).path());
    }
}
