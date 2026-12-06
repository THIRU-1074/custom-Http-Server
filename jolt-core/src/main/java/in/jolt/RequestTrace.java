package in.jolt;

import java.time.Instant;

/**
 * Bounded, secret-free summary of a single dispatched HTTP request recorded by {@link
 * FlightRecorder}.
 */
public record RequestTrace(
        String requestId,
        Instant timestamp,
        String method,
        String path,
        String matchedRoute,
        String feature,
        String capability,
        int status,
        long durationMs,
        String outcome,
        String errorType,
        String errorMessage) {}
