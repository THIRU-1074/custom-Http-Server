package in.jolt.dev;

import in.jolt.HttpException;
import in.jolt.HttpStatus;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/** Bounded set of injected faults; each match claims one use under the lock. */
final class DevFaults {

    static final int MAX_ACTIVE = 32;
    private static final int MAX_PATH = 512;
    private static final int MAX_LATENCY_MS = 30_000;
    private static final int MAX_COUNT = 1000;
    private static final Pattern METHOD = Pattern.compile("[A-Z]{1,16}");
    private static final Set<String> KEYS =
            Set.of("method", "path", "status", "latencyMs", "count");

    private final List<Active> active = new ArrayList<>();
    private final AtomicLong seq = new AtomicLong();

    record Fault(String id, String method, String path, Integer status, int latencyMs, int count) {

        boolean matches(String reqMethod, String reqPath) {
            if (method != null && !method.equals(reqMethod)) {
                return false;
            }
            if (path.endsWith("/*")) {
                String base = path.substring(0, path.length() - 2);
                return reqPath.equals(base) || reqPath.startsWith(base + "/");
            }
            return path.equals(reqPath);
        }
    }

    private static final class Active {
        final Fault fault;
        int remaining;

        Active(Fault fault) {
            this.fault = fault;
            this.remaining = fault.count();
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", fault.id());
            m.put("method", fault.method());
            m.put("path", fault.path());
            m.put("status", fault.status());
            m.put("latencyMs", fault.latencyMs());
            m.put("count", fault.count());
            m.put("remaining", remaining);
            return m;
        }
    }

    synchronized Map<String, Object> add(Map<?, ?> body) {
        Fault parsed = parse(body);
        if (active.size() >= MAX_ACTIVE) {
            throw new HttpException(
                    HttpStatus.CONFLICT, "At most " + MAX_ACTIVE + " faults may be active");
        }
        Fault fault =
                new Fault(
                        "f" + seq.incrementAndGet(),
                        parsed.method(),
                        parsed.path(),
                        parsed.status(),
                        parsed.latencyMs(),
                        parsed.count());
        Active a = new Active(fault);
        active.add(a);
        return a.toMap();
    }

    synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>(active.size());
        for (Active a : active) {
            out.add(a.toMap());
        }
        return out;
    }

    synchronized int clear() {
        int n = active.size();
        active.clear();
        return n;
    }

    synchronized boolean remove(String id) {
        return active.removeIf(a -> a.fault.id().equals(id));
    }

    /** Claims one use of the first matching fault, dropping it when its uses run out. */
    synchronized Fault claim(String method, String path) {
        for (int i = 0; i < active.size(); i++) {
            Active a = active.get(i);
            if (a.fault.matches(method, path)) {
                a.remaining--;
                if (a.remaining <= 0) {
                    active.remove(i);
                }
                return a.fault;
            }
        }
        return null;
    }

    private static Fault parse(Map<?, ?> body) {
        if (body == null) {
            throw bad("Body must be a JSON object");
        }
        for (Object key : body.keySet()) {
            if (!KEYS.contains(key)) {
                throw bad("Unknown fault field: " + key);
            }
        }
        String method = null;
        Object rawMethod = body.get("method");
        if (rawMethod != null) {
            if (!(rawMethod instanceof String m) || !METHOD.matcher(m).matches()) {
                throw bad("method must be an upper-case HTTP method such as GET");
            }
            method = m;
        }
        if (!(body.get("path") instanceof String path)) {
            throw bad("path is required");
        }
        validatePath(path);
        Integer status = null;
        if (body.get("status") != null) {
            status = intField(body.get("status"), "status", 400, 599);
        }
        Integer latency = null;
        if (body.get("latencyMs") != null) {
            latency = intField(body.get("latencyMs"), "latencyMs", 0, MAX_LATENCY_MS);
        }
        if (status == null && latency == null) {
            throw bad("At least one of status or latencyMs is required");
        }
        int count =
                body.get("count") == null ? 1 : intField(body.get("count"), "count", 1, MAX_COUNT);
        return new Fault(null, method, path, status, latency == null ? 0 : latency, count);
    }

    private static void validatePath(String path) {
        if (path.isEmpty() || path.charAt(0) != '/' || path.length() > MAX_PATH) {
            throw bad("path must start with '/' and be at most " + MAX_PATH + " characters");
        }
        if (path.startsWith("/_jolt/dev/")) {
            throw bad("Faults cannot target /_jolt/dev/ paths");
        }
        int star = path.indexOf('*');
        if (star >= 0 && (star != path.length() - 1 || !path.endsWith("/*"))) {
            throw bad("Only a trailing /* wildcard is supported");
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw bad("path must not contain control characters");
            }
        }
    }

    private static int intField(Object raw, String name, int min, int max) {
        if (!(raw instanceof Long || raw instanceof Integer)) {
            throw bad(name + " must be an integer " + min + ".." + max);
        }
        long v = ((Number) raw).longValue();
        if (v < min || v > max) {
            throw bad(name + " must be " + min + ".." + max);
        }
        return (int) v;
    }

    private static HttpException bad(String message) {
        return new HttpException(HttpStatus.BAD_REQUEST, message);
    }
}
