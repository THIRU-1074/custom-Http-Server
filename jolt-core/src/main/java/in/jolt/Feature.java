package in.jolt;

/**
 * Self-contained vertical feature slice mounting routes, error mappers, health checks, metrics,
 * lifecycle hooks, and scheduled tasks under a dedicated base path.
 */
public interface Feature {

    /** Unique feature identifier matching {@code [a-z][a-z0-9_-]{0,63}}. */
    String name();

    /** Route prefix for this slice; must start with {@code /}. */
    String basePath();

    /** Optional classpath or filesystem folder for feature migrations, or {@code null}. */
    default String migrationsPath() {
        return null;
    }

    /** Registers this slice's routes, mappers, checks, metrics, and tasks on {@code ctx}. */
    void register(FeatureContext ctx);
}
