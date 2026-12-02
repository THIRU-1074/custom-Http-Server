package in.jolt;

import java.util.List;
import java.util.Objects;

/** Immutable metadata snapshot for a registered {@link Feature} slice. */
public record FeatureInfo(
        String name, String basePath, String migrationsPath, List<RouteSpec> routes) {

    public FeatureInfo {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(basePath, "basePath");
        routes = List.copyOf(routes);
    }
}
