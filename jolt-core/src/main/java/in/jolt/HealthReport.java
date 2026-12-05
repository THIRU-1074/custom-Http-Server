package in.jolt;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Snapshot of registered {@link App#health} checks evaluated by {@link App#healthReport()}. */
public record HealthReport(boolean up, Map<String, Boolean> checks) {

    public HealthReport {
        checks =
                checks == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(checks));
    }

    /** {@code "UP"} when all checks passed, {@code "DOWN"} otherwise. */
    public String status() {
        return up ? "UP" : "DOWN";
    }

    /** JSON-ready representation matching {@code /_jolt/health}. */
    public Map<String, Object> toMap() {
        if (checks.isEmpty()) {
            return Map.of("status", status());
        }
        Map<String, String> rendered = new LinkedHashMap<>();
        checks.forEach((name, ok) -> rendered.put(name, Boolean.TRUE.equals(ok) ? "UP" : "DOWN"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status());
        body.put("checks", Collections.unmodifiableMap(rendered));
        return Collections.unmodifiableMap(body);
    }
}
