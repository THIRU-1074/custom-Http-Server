package in.jolt.db;

/**
 * Immutable summary of one executed SQL statement. Bind parameter values are never included; {@code
 * errorClass} is {@code null} on success, and {@code rowsAffected} is {@code -1} on failure.
 */
public record QueryEvent(String sql, long durationMs, int rowsAffected, String errorClass) {}
