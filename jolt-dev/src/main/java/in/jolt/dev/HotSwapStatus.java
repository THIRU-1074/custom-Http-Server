package in.jolt.dev;

import in.jolt.Route;
import java.util.List;

/** Snapshot of {@link HotSwapServer} compilation, loading, and active route state. */
public record HotSwapStatus(
        int generation,
        String status,
        long compileMs,
        String lastError,
        List<DevDiagnostic> diagnostics,
        List<Route> routes,
        String appLlmsTxt) {

    public HotSwapStatus {
        diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        routes = routes == null ? List.of() : List.copyOf(routes);
    }
}
