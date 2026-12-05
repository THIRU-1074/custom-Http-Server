package in.jolt;

import in.jolt.internal.json.Json;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Opt-in request logging middleware. */
public final class Logger {

    private Logger() {}

    /**
     * Logs {@code METHOD /path STATUS NNms [id=...]} at INFO to the {@code in.jolt.requests}
     * System.Logger. Query strings, headers, cookies and bodies are never logged.
     */
    public static Middleware requests() {
        return requests(System.getLogger("in.jolt.requests"));
    }

    static Middleware requests(System.Logger log) {
        return (req, res, next) -> {
            long start = System.nanoTime();
            int status = 500;
            try {
                next.run();
                status = res.statusCode();
            } catch (HttpException e) {
                Reply<?> mapped = safelyMapError(req, e);
                status = mapped != null ? mapped.status() : e.status();
                throw e;
            } catch (Throwable t) {
                Reply<?> mapped = safelyMapError(req, t);
                status = mapped != null ? mapped.status() : 500;
                throw t;
            } finally {
                long ms = (System.nanoTime() - start) / 1_000_000;
                String id = req.id();
                log.log(
                        System.Logger.Level.INFO,
                        clean(req.method())
                                + " "
                                + clean(req.path())
                                + " "
                                + status
                                + " "
                                + ms
                                + "ms"
                                + (id == null ? "" : " id=" + clean(id)));
            }
        };
    }

    /**
     * Logs one JSON line per request at INFO to the {@code in.jolt.requests} System.Logger. Query
     * strings, headers, cookies and bodies are never logged.
     */
    public static Middleware json() {
        return json(System.getLogger("in.jolt.requests"));
    }

    static Middleware json(System.Logger log) {
        return json(log, Clock.systemUTC());
    }

    static Middleware json(System.Logger log, Clock clock) {
        Objects.requireNonNull(log, "log");
        Objects.requireNonNull(clock, "clock");
        return (req, res, next) -> {
            Instant ts = clock.instant();
            long start = System.nanoTime();
            int status = 500;
            String errorType = null;
            try {
                next.run();
                status = res.statusCode();
            } catch (HttpException e) {
                Reply<?> mapped = safelyMapError(req, e);
                status = mapped != null ? mapped.status() : e.status();
                if (status >= 500) {
                    errorType = simpleClassName(e);
                }
                throw e;
            } catch (Throwable t) {
                Reply<?> mapped = safelyMapError(req, t);
                status = mapped != null ? mapped.status() : 500;
                if (mapped == null || status >= 500) {
                    errorType = simpleClassName(t);
                }
                throw t;
            } finally {
                long durationMs = Math.max(0L, (System.nanoTime() - start) / 1_000_000L);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("ts", ts.toString());
                entry.put("method", clean(req.method()));
                entry.put("path", clean(req.path()));
                RouteSpec route = req.matchedRoute();
                if (route != null && route.path() != null) {
                    entry.put("route", clean(route.path()));
                }
                if (route != null && route.feature() != null) {
                    entry.put("feature", clean(route.feature()));
                }
                entry.put("status", status);
                entry.put("durationMs", durationMs);
                if (req.id() != null) {
                    entry.put("requestId", clean(req.id()));
                }
                if (errorType != null) {
                    entry.put("errorType", clean(errorType));
                }
                log.log(System.Logger.Level.INFO, Json.write(entry));
            }
        };
    }

    private static Reply<?> safelyMapError(Request req, Throwable t) {
        App app = req.joltApp();
        if (app == null) {
            return null;
        }
        try {
            return app.mapError(t, req);
        } catch (HttpException e) {
            return Reply.status(e.status(), null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String simpleClassName(Throwable t) {
        String name = t.getClass().getSimpleName();
        return name.isEmpty() ? t.getClass().getName() : name;
    }

    private static String clean(String s) {
        if (s == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> sb.appendCodePoint(printable(cp) ? cp : '?'));
        return sb.toString();
    }

    private static boolean printable(int cp) {
        return switch (Character.getType(cp)) {
            case Character.CONTROL,
                    Character.FORMAT,
                    Character.UNASSIGNED,
                    Character.LINE_SEPARATOR,
                    Character.PARAGRAPH_SEPARATOR,
                    Character.SURROGATE ->
                    false;
            default -> true;
        };
    }
}
