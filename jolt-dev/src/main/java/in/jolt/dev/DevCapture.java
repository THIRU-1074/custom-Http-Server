package in.jolt.dev;

import in.jolt.Request;
import in.jolt.Response;
import in.jolt.internal.json.Json;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Bounded ring of redacted exchanges and the JoltTest regression generator built on them. */
final class DevCapture {

    static final int MAX_BODY = 8 * 1024;
    static final String REDACTED = "<redacted>";
    private static final int MAX_HEADER_VALUE = 200;
    private static final int MAX_ASSERTIONS = 10;
    private static final int MAX_METHOD_NAME = 60;
    private static final List<String> ALLOWED_HEADERS =
            List.of("Content-Type", "Accept", "Prefer", "Idempotency-Key");
    private static final Set<String> NEVER_HEADERS =
            Set.of("authorization", "cookie", "set-cookie", "x-confirm-token");
    private static final Pattern SENSITIVE_HEADER =
            Pattern.compile(
                    "token|secret|key|auth|session|password|cookie", Pattern.CASE_INSENSITIVE);
    private static final List<String> SENSITIVE_KEY_PARTS =
            List.of(
                    "token",
                    "secret",
                    "key",
                    "auth",
                    "session",
                    "password",
                    "passwd",
                    "cookie",
                    "credential",
                    "signature",
                    "jwt");
    private static final Set<String> SENSITIVE_KEY_WORDS = Set.of("sig", "otp", "pin");
    private static final Pattern KEY_WORD_BREAK =
            Pattern.compile("[-_.\\s]+|(?<=[a-z0-9])(?=[A-Z])");
    private static final Pattern UUID =
            Pattern.compile(
                    "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern ISO_INSTANT =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?.*");

    record Exchange(
            String requestId,
            String method,
            String path,
            String rawQuery,
            String requestContentType,
            Map<String, String> requestHeaders,
            boolean bearer,
            String requestBody,
            int status,
            String responseContentType,
            String responseBody) {}

    private final Map<String, Exchange> ring;

    DevCapture(int capacity) {
        this.ring =
                new LinkedHashMap<>(16, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Exchange> eldest) {
                        return size() > capacity;
                    }
                };
    }

    void record(Request req, Response res) {
        String id = req.id();
        if (id == null) {
            return;
        }
        Exchange e = exchange(req, res);
        synchronized (ring) {
            ring.remove(id);
            ring.put(id, e);
        }
    }

    Exchange get(String id) {
        synchronized (ring) {
            return ring.get(id);
        }
    }

    static Exchange exchange(Request req, Response res) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : ALLOWED_HEADERS) {
            String value = req.header(name);
            if (value != null && storableHeader(name)) {
                headers.put(name, clean(value, MAX_HEADER_VALUE));
            }
        }
        String auth = req.header("Authorization");
        boolean bearer = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7);
        String reqType = req.header("Content-Type");
        String resType = null;
        String resBody = null;
        if (!res.isStreaming()) {
            resType = responseHeader(res, "Content-Type");
            resBody = body(res.body(), resType);
        }
        return new Exchange(
                req.id(),
                req.method(),
                req.path(),
                redactQuery(req.rawQuery()),
                reqType == null ? null : clean(reqType, MAX_HEADER_VALUE),
                Collections.unmodifiableMap(headers),
                bearer,
                body(req.body(), reqType),
                res.statusCode(),
                resType == null ? null : clean(resType, MAX_HEADER_VALUE),
                resBody);
    }

    static boolean storableHeader(String name) {
        if ("Idempotency-Key".equalsIgnoreCase(name)) {
            return true;
        }
        return !NEVER_HEADERS.contains(name.toLowerCase(Locale.ROOT))
                && !SENSITIVE_HEADER.matcher(name).find();
    }

    static boolean sensitiveKey(String key) {
        String flat = key.replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
        for (String part : SENSITIVE_KEY_PARTS) {
            if (flat.contains(part)) {
                return true;
            }
        }
        for (String word : KEY_WORD_BREAK.split(key)) {
            if (SENSITIVE_KEY_WORDS.contains(word.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    static Object redact(Object value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String key = String.valueOf(e.getKey());
                out.put(key, sensitiveKey(key) ? REDACTED : redact(e.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            for (Object o : l) {
                out.add(redact(o));
            }
            return out;
        }
        return value;
    }

    static String testSource(Exchange e) {
        StringBuilder sb = new StringBuilder();
        sb.append("@Test\nvoid ").append(methodName(e.method(), e.path())).append("() {\n");
        sb.append("    JoltTest.of(app)\n");
        String target = encodePath(e.path()) + (e.rawQuery().isEmpty() ? "" : "?" + e.rawQuery());
        sb.append("            .").append(call(e.method(), target)).append('\n');
        for (Map.Entry<String, String> h : e.requestHeaders().entrySet()) {
            sb.append("            .header(")
                    .append(literal(h.getKey()))
                    .append(", ")
                    .append(literal(h.getValue()))
                    .append(")\n");
        }
        if (e.bearer()) {
            sb.append("            .bearer(\"<token>\")\n");
        }
        if (e.requestBody() != null && !e.requestBody().isEmpty()) {
            sb.append("            .body(")
                    .append(literal(e.requestBody()))
                    .append(".getBytes(java.nio.charset.StandardCharsets.UTF_8))\n");
        }
        sb.append("            .expect(").append(e.status()).append(')');
        for (Map.Entry<String, Object> a : assertions(e).entrySet()) {
            sb.append("\n            .jsonEquals(")
                    .append(literal(a.getKey()))
                    .append(", ")
                    .append(valueLiteral(a.getValue()))
                    .append(')');
        }
        sb.append(";\n}\n");
        return sb.toString();
    }

    static String methodName(String method, String path) {
        StringBuilder sb = new StringBuilder("regression");
        sb.append(capitalize(method.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "")));
        boolean any = false;
        for (String part : path.split("[^A-Za-z0-9]+")) {
            if (!part.isEmpty()) {
                sb.append(capitalize(part));
                any = true;
            }
        }
        if (!any) {
            sb.append("Root");
        }
        return sb.length() > MAX_METHOD_NAME ? sb.substring(0, MAX_METHOD_NAME) : sb.toString();
    }

    static String literal(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20 || c == 0x7f) {
                        sb.append(String.format("\\%03o", (int) c));
                    } else if (c > 0x7e) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static Map<String, Object> assertions(Exchange e) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (e.responseBody() == null || !isJson(e.responseContentType())) {
            return out;
        }
        Object parsed;
        try {
            parsed = Json.parse(e.responseBody());
        } catch (RuntimeException ex) {
            return out;
        }
        if (!(parsed instanceof Map<?, ?> m)) {
            return out;
        }
        for (Map.Entry<?, ?> entry : m.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object v = entry.getValue();
            if (volatileKey(key) || key.isEmpty() || key.contains(".")) {
                continue;
            }
            boolean scalar =
                    v == null || v instanceof Boolean || v instanceof Long || v instanceof Double;
            if (v instanceof String s) {
                scalar = !REDACTED.equals(s) && !UUID.matcher(s).find() && !looksInstant(s);
            }
            if (scalar) {
                out.put(key, v);
                if (out.size() == MAX_ASSERTIONS) {
                    break;
                }
            }
        }
        return out;
    }

    private static boolean volatileKey(String key) {
        return key.equals("id")
                || key.equals("requestId")
                || key.endsWith("At")
                || key.endsWith("Time")
                || key.equalsIgnoreCase("timestamp");
    }

    private static boolean looksInstant(String s) {
        return ISO_INSTANT.matcher(s).matches();
    }

    private static String valueLiteral(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof String s) {
            return literal(s);
        }
        if (v instanceof Long l) {
            return l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE ? l.toString() : l + "L";
        }
        return v.toString();
    }

    private static String call(String method, String target) {
        String lit = literal(target);
        return switch (method) {
            case "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS" ->
                    method.toLowerCase(Locale.ROOT) + "(" + lit + ")";
            default -> "call(" + literal(method) + ", " + lit + ")";
        };
    }

    private static String encodePath(String path) {
        StringBuilder sb = new StringBuilder(path.length());
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c <= 0x20 || c >= 0x7f || c == '%' || c == '?' || c == '#') {
                sb.append('%').append(String.format("%02X", c));
            } else {
                sb.append((char) c);
            }
        }
        return sb.toString();
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static String body(byte[] raw, String contentType) {
        if (raw == null || raw.length == 0 || raw.length > MAX_BODY) {
            return null;
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        if (isJson(contentType)) {
            try {
                return Json.write(redact(Json.parse(text)));
            } catch (RuntimeException e) {
                return null;
            }
        }
        return isText(contentType) ? text : null;
    }

    private static String redactQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(rawQuery.length());
        for (String pair : rawQuery.split("&", -1)) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            int eq = pair.indexOf('=');
            String name = eq < 0 ? pair : pair.substring(0, eq);
            String decoded;
            try {
                decoded = URLDecoder.decode(name, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                decoded = name;
            }
            if (sensitiveKey(decoded)) {
                sb.append(name).append("=%3Credacted%3E");
            } else {
                sb.append(pair);
            }
        }
        return sb.toString();
    }

    private static String responseHeader(Response res, String name) {
        for (Map.Entry<String, String> h : res.headers()) {
            if (name.equalsIgnoreCase(h.getKey())) {
                return h.getValue();
            }
        }
        return null;
    }

    private static String media(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semi = contentType.indexOf(';');
        return (semi < 0 ? contentType : contentType.substring(0, semi))
                .strip()
                .toLowerCase(Locale.ROOT);
    }

    private static boolean isJson(String contentType) {
        String m = media(contentType);
        return m.equals("application/json") || m.endsWith("+json");
    }

    private static boolean isText(String contentType) {
        String m = media(contentType);
        return m.startsWith("text/") && !m.equals("text/event-stream");
    }

    private static String clean(String value, int max) {
        StringBuilder sb = new StringBuilder(Math.min(value.length(), max));
        for (int i = 0; i < value.length() && sb.length() < max; i++) {
            char c = value.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? ' ' : c);
        }
        return sb.toString();
    }
}
