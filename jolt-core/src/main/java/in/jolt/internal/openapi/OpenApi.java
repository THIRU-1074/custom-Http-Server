package in.jolt.internal.openapi;

import in.jolt.HttpStatus;
import in.jolt.OutcomeMap;
import in.jolt.Route;
import in.jolt.RouteSpec;
import in.jolt.internal.contract.Schemas;
import in.jolt.internal.json.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Builds a minimal OpenAPI 3.1 document from registered routes. */
public final class OpenApi {

    private OpenApi() {}

    public static String generate(List<Route> routes, String title) {
        Map<String, Map<String, Object>> paths = new LinkedHashMap<>();
        for (Route r : routes) {
            Map<String, Object> op = baseOperation(r.path(), r.tool(), paths, r.method());
            op.put("responses", Map.of("200", Map.of("description", "OK")));
        }
        return finish(title, paths);
    }

    public static String generateSpecs(List<RouteSpec> specs, String title) {
        Map<String, Map<String, Object>> paths = new LinkedHashMap<>();
        for (RouteSpec spec : specs) {
            Map<String, Object> op = baseOperation(spec.path(), spec.tool(), paths, spec.method());
            if (spec.capability() != null) {
                op.put("x-jolt-capability", spec.capability());
            }
            if (spec.feature() != null) {
                op.put("x-jolt-feature", spec.feature());
            }
            if (spec.previewable()) {
                op.put("x-jolt-previewable", true);
            }
            if (spec.inputType() != null) {
                op.put(
                        "requestBody",
                        Map.of(
                                "required",
                                true,
                                "content",
                                Map.of(
                                        "application/json",
                                        Map.of("schema", Schemas.jsonSchema(spec.inputType())))));
            }
            op.put("responses", buildResponses(spec));
        }
        return finish(title, paths);
    }

    private static Map<String, Object> baseOperation(
            String rawPath, String tool, Map<String, Map<String, Object>> paths, String method) {
        List<Object> params = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (Schemas.Segment seg : Schemas.parsePath(rawPath)) {
            if (seg.literal() != null) {
                sb.append('/').append(seg.literal());
            } else {
                sb.append("/{").append(seg.paramName()).append('}');
                params.add(
                        Map.of(
                                "name",
                                seg.paramName(),
                                "in",
                                "path",
                                "required",
                                true,
                                "schema",
                                Map.of("type", "string")));
            }
        }
        Map<String, Object> op = new LinkedHashMap<>();
        if (tool != null) {
            op.put("summary", tool);
        }
        if (!params.isEmpty()) {
            op.put("parameters", params);
        }
        paths.computeIfAbsent(sb.isEmpty() ? "/" : sb.toString(), k -> new LinkedHashMap<>())
                .put(method.toLowerCase(Locale.ROOT), op);
        return op;
    }

    private static Map<String, Object> buildResponses(RouteSpec spec) {
        OutcomeMap<?> outcomes = spec.outcomes();
        if (outcomes != null) {
            Map<Integer, List<Class<?>>> byStatus = new LinkedHashMap<>();
            for (Map.Entry<? extends Class<?>, Integer> e : outcomes.statuses().entrySet()) {
                byStatus.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
            }
            Map<String, Object> responses = new LinkedHashMap<>();
            for (Map.Entry<Integer, List<Class<?>>> e : byStatus.entrySet()) {
                int status = e.getKey();
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("description", HttpStatus.reasonFor(status));
                if (status != 204) {
                    List<Class<?>> types = e.getValue();
                    Map<String, Object> schema;
                    if (types.size() == 1) {
                        schema = Schemas.jsonSchema(types.get(0));
                    } else {
                        List<Map<String, Object>> variants = new ArrayList<>(types.size());
                        for (Class<?> t : types) {
                            variants.add(Schemas.jsonSchema(t));
                        }
                        schema = Map.of("oneOf", variants);
                    }
                    resp.put("content", Map.of("application/json", Map.of("schema", schema)));
                }
                responses.put(Integer.toString(status), resp);
            }
            return responses;
        }
        if (spec.outputType() != null) {
            return Map.of(
                    "200",
                    Map.of(
                            "description",
                            "OK",
                            "content",
                            Map.of(
                                    "application/json",
                                    Map.of("schema", Schemas.jsonSchema(spec.outputType())))));
        }
        return Map.of("200", Map.of("description", "OK"));
    }

    private static String finish(String title, Map<String, Map<String, Object>> paths) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("openapi", "3.1.0");
        doc.put("info", Map.of("title", title, "version", "1.0.0"));
        doc.put("paths", paths);
        return Json.write(doc);
    }
}
