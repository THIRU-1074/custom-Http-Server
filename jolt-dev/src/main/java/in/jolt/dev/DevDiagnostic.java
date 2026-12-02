package in.jolt.dev;

/** Structured compiler diagnostic reported by {@link HotSwapServer}. */
public record DevDiagnostic(String file, long line, long column, String kind, String message) {}
