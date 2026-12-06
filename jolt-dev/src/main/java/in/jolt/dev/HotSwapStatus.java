package in.jolt.dev;

import in.jolt.RequestTrace;
import in.jolt.Route;
import java.util.List;

/** Snapshot of hot-swap compilation, loading, and active route state. */
public record HotSwapStatus(
        int generation,
        String status,
        long compileMs,
        String lastError,
        List<DevDiagnostic> diagnostics,
        List<Route> routes,
        String appLlmsTxt,
        List<String> changedFiles,
        String compileMode,
        boolean contractsUpdated,
        List<RequestTrace> recentFailures) {

    public HotSwapStatus {
        diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        routes = routes == null ? List.of() : List.copyOf(routes);
        changedFiles = changedFiles == null ? List.of() : List.copyOf(changedFiles);
        recentFailures = recentFailures == null ? List.of() : List.copyOf(recentFailures);
    }

    public HotSwapStatus(
            int generation,
            String status,
            long compileMs,
            String lastError,
            List<DevDiagnostic> diagnostics,
            List<Route> routes,
            String appLlmsTxt) {
        this(
                generation,
                status,
                compileMs,
                lastError,
                diagnostics,
                routes,
                appLlmsTxt,
                List.of(),
                "FULL",
                false,
                List.of());
    }
}
