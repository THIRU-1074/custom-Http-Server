package in.jolt;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Thread-safe bounded ring buffer of {@link RequestTrace} entries for single-turn diagnostics.
 * Query strings, headers, cookies, and bodies are never recorded, and 5xx error messages are
 * redacted by default.
 */
public final class FlightRecorder {

    private static final int DEFAULT_CAPACITY = 200;
    private static final int MAX_TEXT_LENGTH = 200;

    private final int capacity;
    private final ArrayDeque<RequestTrace> traces;
    private final Object lock = new Object();
    private volatile boolean includeErrorMessages;

    private FlightRecorder(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be at least 1, got " + capacity);
        }
        this.capacity = capacity;
        this.traces = new ArrayDeque<>(capacity);
    }

    /** Creates a flight recorder with the default capacity of 200 traces. */
    public static FlightRecorder create() {
        return bounded(DEFAULT_CAPACITY);
    }

    /** Creates a flight recorder holding at most {@code capacity} newest traces. */
    public static FlightRecorder bounded(int capacity) {
        return new FlightRecorder(capacity);
    }

    /**
     * Configures whether 5xx {@code Throwable} messages are retained in {@link
     * RequestTrace#errorMessage()}. Defaults to {@code false} to avoid leaking internal secrets.
     */
    public FlightRecorder includeErrorMessages(boolean include) {
        this.includeErrorMessages = include;
        return this;
    }

    /** Returns middleware that records a {@link RequestTrace} for every dispatched request. */
    public Middleware middleware() {
        return (req, res, next) -> {
            Instant timestamp = Instant.now();
            long start = System.nanoTime();
            int status = HttpStatus.INTERNAL_SERVER_ERROR.code();
            String errorType = null;
            String errorMessage = null;
            try {
                next.run();
                status = res.statusCode();
            } catch (HttpException e) {
                Reply<?> mapped = safelyMapError(req, e);
                status = mapped != null ? mapped.status() : e.status();
                errorType = e.getClass().getSimpleName();
                errorMessage = sanitize(e.getMessage(), MAX_TEXT_LENGTH);
                throw e;
            } catch (Throwable t) {
                Reply<?> mapped = safelyMapError(req, t);
                status = mapped != null ? mapped.status() : HttpStatus.INTERNAL_SERVER_ERROR.code();
                errorType = t.getClass().getSimpleName();
                errorMessage =
                        (includeErrorMessages || status < 500)
                                ? sanitize(t.getMessage(), MAX_TEXT_LENGTH)
                                : null;
                throw t;
            } finally {
                long durationMs = Math.max(0L, (System.nanoTime() - start) / 1_000_000L);
                RouteSpec route = req.matchedRoute();
                record(
                        new RequestTrace(
                                sanitize(req.id(), MAX_TEXT_LENGTH),
                                timestamp,
                                sanitize(req.method(), MAX_TEXT_LENGTH),
                                sanitize(req.path(), MAX_TEXT_LENGTH),
                                route == null ? null : route.path(),
                                route == null ? null : route.feature(),
                                route == null ? null : route.capability(),
                                status,
                                durationMs,
                                outcomeFor(status),
                                errorType,
                                errorMessage));
            }
        };
    }

    /** Appends {@code trace}, evicting the oldest entry if the buffer is at capacity. */
    public void record(RequestTrace trace) {
        Objects.requireNonNull(trace, "trace");
        synchronized (lock) {
            if (traces.size() == capacity) {
                traces.removeLast();
            }
            traces.addFirst(trace);
        }
    }

    /** Returns up to {@code limit} most recent traces, ordered newest-first. */
    public List<RequestTrace> recent(int limit) {
        return filter(t -> true, limit);
    }

    /** Returns all buffered traces with status 400 or higher, ordered newest-first. */
    public List<RequestTrace> failures() {
        return filter(t -> t.status() >= 400, capacity);
    }

    /** Returns up to {@code limit} buffered traces with status 500 or higher, newest-first. */
    public List<RequestTrace> serverErrors(int limit) {
        return filter(t -> t.status() >= 500, limit);
    }

    /** Finds the most recent buffered trace matching {@code requestId}, if present. */
    public Optional<RequestTrace> byRequestId(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            for (RequestTrace t : traces) {
                if (requestId.equals(t.requestId())) {
                    return Optional.of(t);
                }
            }
            return Optional.empty();
        }
    }

    /** Returns up to {@code limit} buffered traces matching {@code predicate}, newest-first. */
    public List<RequestTrace> filter(Predicate<RequestTrace> predicate, int limit) {
        Objects.requireNonNull(predicate, "predicate");
        if (limit <= 0) {
            return List.of();
        }
        synchronized (lock) {
            List<RequestTrace> out = new ArrayList<>();
            for (RequestTrace t : traces) {
                if (predicate.test(t)) {
                    out.add(t);
                    if (out.size() == limit) {
                        break;
                    }
                }
            }
            return List.copyOf(out);
        }
    }

    /** Removes all buffered traces. */
    public void clear() {
        synchronized (lock) {
            traces.clear();
        }
    }

    /** Returns the number of traces currently in the buffer. */
    public int size() {
        synchronized (lock) {
            return traces.size();
        }
    }

    /** Returns the maximum number of traces this recorder retains. */
    public int capacity() {
        return capacity;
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

    private static String outcomeFor(int status) {
        if (status >= 500) {
            return "server_error";
        }
        if (status >= 400) {
            return "client_error";
        }
        if (status >= 300) {
            return "redirect";
        }
        if (status >= 200) {
            return "ok";
        }
        return "info";
    }

    private static String sanitize(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(Math.min(value.length(), maxLen));
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            int chars = Character.charCount(cp);
            if (isControl(cp)) {
                sb.append(' ');
            } else {
                sb.appendCodePoint(cp);
            }
            if (sb.length() > maxLen) {
                int end = maxLen - 3;
                while (end > 0 && Character.isLowSurrogate(sb.charAt(end))) {
                    end--;
                }
                return sb.substring(0, end) + "...";
            }
            i += chars;
        }
        return sb.toString();
    }

    private static boolean isControl(int cp) {
        return switch (Character.getType(cp)) {
            case Character.CONTROL,
                    Character.FORMAT,
                    Character.UNASSIGNED,
                    Character.LINE_SEPARATOR,
                    Character.PARAGRAPH_SEPARATOR,
                    Character.SURROGATE ->
                    true;
            default -> false;
        };
    }
}
