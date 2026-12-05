package in.jolt.mcp;

import in.jolt.App;
import in.jolt.Contracts;
import in.jolt.HttpException;
import in.jolt.HttpStatus;
import in.jolt.JsonMapper;
import in.jolt.OutcomeMap;
import in.jolt.Request;
import in.jolt.Response;
import in.jolt.RouteSpec;
import in.jolt.internal.contract.Schemas;
import in.jolt.internal.http.ConnectionHandler;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Exposes routes tagged with {@code .tool("description")} as MCP tools over Streamable HTTP
 * (JSON-RPC 2.0 via POST). Tool calls run through the app's normal middleware and routing.
 */
public final class Mcp {

    private static final String PROTOCOL = "2025-06-18";
    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "PATCH");

    private final App app;
    private final McpOptions options;
    private final JsonMapper mapper;

    private Mcp(App app, McpOptions options) {
        this.app = app;
        this.options = options;
        this.mapper = app.config().jsonMapper();
    }

    /** Registers the MCP endpoint at {@code path}. Nothing is exposed until you call this. */
    public static void expose(App app, String path, McpOptions options) {
        Mcp mcp = new Mcp(app, options);
        app.use(
                path,
                (req, res, next) -> {
                    String origin = req.header("Origin");
                    if (origin != null && !options.allowedOrigins().contains(origin)) {
                        throw new HttpException(
                                HttpStatus.FORBIDDEN,
                                "Origin "
                                        + origin
                                        + " not allowed; add it to McpOptions.allowOrigins");
                    }
                    next.run();
                });
        if (options.auth() != null) {
            app.use(path, options.auth());
        }
        app.post(path, mcp::handle);
    }

    private void handle(Request req, Response res) {
        Map<?, ?> msg;
        try {
            msg = mapper.read(req.body(), Map.class);
        } catch (IllegalArgumentException e) {
            res.json(error(null, -32700, "Parse error: " + e.getMessage()));
            return;
        }
        Object id = msg.get("id");
        String method = String.valueOf(msg.get("method"));
        if (!msg.containsKey("id")) {
            res.status(HttpStatus.ACCEPTED).send(new byte[0]);
            return;
        }
        Map<?, ?> params = msg.get("params") instanceof Map<?, ?> p ? p : Map.of();
        switch (method) {
            case "initialize" -> {
                Map<String, Object> caps = new LinkedHashMap<>();
                caps.put("tools", Map.of());
                if (options.resourcesExposed()) {
                    caps.put("resources", Map.of());
                }
                res.json(
                        result(
                                id,
                                Map.of(
                                        "protocolVersion", PROTOCOL,
                                        "capabilities", caps,
                                        "serverInfo",
                                                Map.of("name", options.name(), "version", "1"))));
            }
            case "ping" -> res.json(result(id, Map.of()));
            case "tools/list" -> res.json(result(id, Map.of("tools", listTools())));
            case "tools/call" -> res.json(callTool(req, id, params));
            case "resources/list" ->
                    res.json(
                            options.resourcesExposed()
                                    ? result(id, Map.of("resources", listResources()))
                                    : error(id, -32601, "Method not found: " + method));
            case "resources/read" ->
                    res.json(
                            options.resourcesExposed()
                                    ? readResource(id, params)
                                    : error(id, -32601, "Method not found: " + method));
            default -> res.json(error(id, -32601, "Method not found: " + method));
        }
    }

    private Map<String, String> toolNames(List<RouteSpec> tools) {
        Map<String, String> names = new LinkedHashMap<>();
        Set<String> used = new HashSet<>();
        for (RouteSpec r : tools) {
            StringBuilder n = new StringBuilder(r.method().toLowerCase());
            for (String seg : r.path().split("/")) {
                if (!seg.isEmpty()) {
                    n.append('_').append(seg.replaceAll("[^A-Za-z0-9]", ""));
                }
            }
            String name = n.toString();
            for (int i = 2; !used.add(name); i++) {
                name = n + "_" + i;
            }
            names.put(name, r.method() + " " + r.path());
        }
        return names;
    }

    private List<RouteSpec> tools() {
        return app.routeSpecs().stream().filter(r -> r.tool() != null).toList();
    }

    private List<Object> listTools() {
        List<RouteSpec> tools = tools();
        List<Object> out = new ArrayList<>();
        int i = 0;
        for (String name : toolNames(tools).keySet()) {
            RouteSpec r = tools.get(i++);
            Map<String, Object> props = new LinkedHashMap<>();
            List<String> required = new ArrayList<>();
            for (String p : pathParams(r.path())) {
                props.put(p, Map.of("type", "string"));
                required.add(p);
            }
            props.put("query", Map.of("type", "object", "description", "Query parameters"));
            if (BODY_METHODS.contains(r.method())) {
                if (r.inputType() != null) {
                    Map<String, Object> bodySchema =
                            new LinkedHashMap<>(Schemas.jsonSchema(r.inputType()));
                    bodySchema.putIfAbsent("description", "JSON request body");
                    props.put("body", bodySchema);
                    required.add("body");
                } else {
                    props.put("body", Map.of("type", "object", "description", "JSON request body"));
                }
            }
            if (r.previewable()) {
                props.put(
                        "dryRun",
                        Map.of("type", "boolean", "description", "Preview without committing"));
                props.put(
                        "confirmToken",
                        Map.of("type", "string", "description", "Signed token from dryRun"));
            }
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", name);
            tool.put("description", toolDescription(r));
            tool.put(
                    "inputSchema",
                    Map.of("type", "object", "properties", props, "required", required));
            Map<String, Object> outSchema = outputSchemaFor(r);
            if (outSchema != null && "object".equals(outSchema.get("type"))) {
                tool.put("outputSchema", outSchema);
            }
            tool.put("annotations", annotationsFor(r));
            out.add(tool);
        }
        return out;
    }

    private static String toolDescription(RouteSpec r) {
        StringBuilder desc = new StringBuilder(r.tool());
        if (r.feature() != null) {
            String tag = "[feature:" + r.feature() + "]";
            if (desc.indexOf(tag) < 0) {
                if (!desc.isEmpty()) {
                    desc.append(' ');
                }
                desc.append(tag);
            }
        }
        if (r.capability() != null) {
            String tag = "[auth:" + r.capability() + "]";
            if (desc.indexOf(tag) < 0) {
                if (!desc.isEmpty()) {
                    desc.append(' ');
                }
                desc.append(tag);
            }
        }
        return desc.toString();
    }

    private static Map<String, Object> outputSchemaFor(RouteSpec r) {
        if (r.outcomes() != null) {
            OutcomeMap<?> outcomes = r.outcomes();
            List<Class<?>> successTypes = new ArrayList<>();
            for (Map.Entry<? extends Class<?>, Integer> e : outcomes.statuses().entrySet()) {
                int status = e.getValue();
                if (status >= 200 && status < 300 && status != 204) {
                    successTypes.add(e.getKey());
                }
            }
            if (successTypes.isEmpty()) {
                for (Map.Entry<? extends Class<?>, Integer> e : outcomes.statuses().entrySet()) {
                    if (e.getValue() != 204) {
                        successTypes.add(e.getKey());
                    }
                }
            }
            return successTypes.size() == 1 ? Schemas.jsonSchema(successTypes.get(0)) : null;
        }
        if (r.outputType() != null) {
            return Schemas.jsonSchema(r.outputType());
        }
        return null;
    }

    private static Map<String, Object> annotationsFor(RouteSpec r) {
        String method = r.method();
        boolean readOnly = "GET".equals(method) || "HEAD".equals(method);
        boolean destructive = "DELETE".equals(method);
        boolean idempotent = readOnly || "PUT".equals(method) || destructive;
        Map<String, Object> annotations = new LinkedHashMap<>();
        annotations.put("readOnlyHint", readOnly);
        annotations.put("destructiveHint", destructive);
        annotations.put("idempotentHint", idempotent);
        annotations.put("openWorldHint", false);
        return annotations;
    }

    private Map<String, Object> callTool(Request outer, Object id, Map<?, ?> params) {
        List<RouteSpec> tools = tools();
        Map<String, String> names = toolNames(tools);
        String target = names.get(String.valueOf(params.get("name")));
        if (target == null) {
            return error(id, -32602, "Unknown tool: " + params.get("name"));
        }
        RouteSpec route = null;
        for (RouteSpec r : tools) {
            if ((r.method() + " " + r.path()).equals(target)) {
                route = r;
            }
        }
        Map<?, ?> args = params.get("arguments") instanceof Map<?, ?> a ? a : Map.of();
        if (args.containsKey("dryRun") || args.containsKey("confirmToken")) {
            if (!route.previewable()) {
                return error(id, -32602, "Tool is not previewable");
            }
            Object dryArg = args.get("dryRun");
            if (dryArg != null && !(dryArg instanceof Boolean)) {
                return error(id, -32602, "Invalid dryRun: must be a boolean");
            }
            Object tokArg = args.get("confirmToken");
            if (tokArg != null && (!(tokArg instanceof String tok) || hasControlChars(tok))) {
                return error(id, -32602, "Invalid confirmToken");
            }
        }
        StringBuilder path = new StringBuilder();
        for (String seg : route.path().split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            if (seg.startsWith(":")) {
                Object v = args.get(seg.substring(1));
                String s = v == null ? null : String.valueOf(v);
                if (s == null || s.contains("/") || hasControlChars(s)) {
                    return error(id, -32602, "Missing or invalid argument: " + seg.substring(1));
                }
                seg = s;
            }
            path.append('/').append(seg);
        }
        StringBuilder query = new StringBuilder();
        if (args.get("query") instanceof Map<?, ?> q) {
            q.forEach(
                    (k, v) -> {
                        if (!query.isEmpty()) {
                            query.append('&');
                        }
                        query.append(URLEncoder.encode(String.valueOf(k), StandardCharsets.UTF_8))
                                .append('=')
                                .append(
                                        URLEncoder.encode(
                                                String.valueOf(v), StandardCharsets.UTF_8));
                    });
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (String h : List.of("Authorization", "Cookie")) {
            if (outer.header(h) != null) {
                headers.put(h, outer.header(h));
            }
        }
        if (Boolean.TRUE.equals(args.get("dryRun"))) {
            headers.put("Prefer", "dry-run");
        }
        if (args.get("confirmToken") instanceof String tok && !tok.isBlank()) {
            headers.put("X-Confirm-Token", tok);
        }
        byte[] body = null;
        if (args.get("body") != null) {
            body = mapper.write(args.get("body"));
            headers.put("Content-Type", "application/json");
        }
        Request inner =
                new Request(
                        route.method(),
                        path.length() == 0 ? "/" : path.toString(),
                        query.toString(),
                        headers,
                        body,
                        mapper);
        Response out = ConnectionHandler.respond(app.dispatcher(), app.config(), inner);
        boolean failed = out.statusCode() >= 400;
        String text = new String(out.body(), StandardCharsets.UTF_8);
        if (failed) {
            text = "HTTP " + out.statusCode() + ": " + text;
        }
        Map<String, Object> callResult = new LinkedHashMap<>();
        callResult.put("content", List.of(Map.of("type", "text", "text", text)));
        callResult.put("isError", failed);
        if (!failed && (isJsonContentType(out) || text.stripLeading().startsWith("{"))) {
            String trimmed = text.stripLeading();
            if (trimmed.startsWith("{")) {
                try {
                    Map<?, ?> structured = mapper.read(out.body(), Map.class);
                    if (structured != null) {
                        callResult.put("structuredContent", structured);
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
        return result(id, callResult);
    }

    private static boolean isJsonContentType(Response out) {
        for (Map.Entry<String, String> h : out.headers()) {
            if ("Content-Type".equalsIgnoreCase(h.getKey())
                    && h.getValue() != null
                    && h.getValue().toLowerCase(Locale.ROOT).contains("application/json")) {
                return true;
            }
        }
        return false;
    }

    private static List<Map<String, Object>> listResources() {
        return List.of(
                Map.of(
                        "uri", "jolt://llms.txt",
                        "name", "Agent Route Map",
                        "description", "Compact Jolt agent route and schema map",
                        "mimeType", "text/markdown"),
                Map.of(
                        "uri", "jolt://openapi.json",
                        "name", "OpenAPI 3.1 Spec",
                        "description", "OpenAPI 3.1 specification for registered routes",
                        "mimeType", "application/json"),
                Map.of(
                        "uri", "jolt://routes",
                        "name", "Registered Route Specs",
                        "description", "Registered Jolt routes and metadata",
                        "mimeType", "application/json"));
    }

    private Map<String, Object> readResource(Object id, Map<?, ?> params) {
        String uri = params.get("uri") instanceof String s ? s : null;
        if (uri == null) {
            return error(id, -32602, "Unknown resource: null");
        }
        String mime;
        String content;
        switch (uri) {
            case "jolt://llms.txt" -> {
                mime = "text/markdown";
                content = Contracts.llmsTxt(app, options.name());
            }
            case "jolt://openapi.json" -> {
                mime = "application/json";
                content = app.openApi();
            }
            case "jolt://routes" -> {
                mime = "application/json";
                content = new String(mapper.write(routeSummaries()), StandardCharsets.UTF_8);
            }
            default -> {
                return error(id, -32602, "Unknown resource: " + uri);
            }
        }
        return result(
                id,
                Map.of("contents", List.of(Map.of("uri", uri, "mimeType", mime, "text", content))));
    }

    private List<Map<String, Object>> routeSummaries() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (RouteSpec r : app.routeSpecs()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("method", r.method());
            entry.put("path", r.path());
            if (r.tool() != null) {
                entry.put("tool", r.tool());
            }
            if (r.feature() != null) {
                entry.put("feature", r.feature());
            }
            if (r.capability() != null) {
                entry.put("capability", r.capability());
            }
            entry.put("previewable", r.previewable());
            out.add(entry);
        }
        return out;
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static List<String> pathParams(String path) {
        List<String> out = new ArrayList<>();
        for (String seg : path.split("/")) {
            if (seg.startsWith(":")) {
                out.add(seg.substring(1));
            }
        }
        return out;
    }

    private static Map<String, Object> result(Object id, Object result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    private static Map<String, Object> error(Object id, int code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", Map.of("code", code, "message", message));
        return m;
    }
}
