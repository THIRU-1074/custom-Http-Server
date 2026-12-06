package in.jolt.test;

import in.jolt.App;
import in.jolt.RouteSpec;
import in.jolt.internal.contract.Schemas;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Opt-in structural audit for verifying route capabilities, typed contracts, feature ownership, and
 * RFC 9457 error formatting on a Jolt {@link App}.
 *
 * <p>All audit rules are opt-in and enabled via the fluent {@code require*} methods before calling
 * {@link #violations()} or {@link #assertClean()}. Internal framework routes under {@code /_jolt/*}
 * and {@code /.well-known/*} are automatically exempted from route-level checks.
 */
public final class RouteAudit {

    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final App app;
    private boolean capabilityOnMutations;
    private final List<String> mutationAllowPaths = new ArrayList<>();
    private boolean typedContracts;
    private final List<String> typedAllowPaths = new ArrayList<>();
    private boolean featureOwnership;
    private final List<String> featureAllowPaths = new ArrayList<>();
    private boolean problemJson;

    private RouteAudit(App app) {
        this.app = app;
    }

    /** Creates an audit builder inspecting {@code app}. */
    public static RouteAudit of(App app) {
        return new RouteAudit(Objects.requireNonNull(app, "app"));
    }

    /**
     * Requires non-internal {@code POST}, {@code PUT}, {@code PATCH}, and {@code DELETE} routes to
     * carry a {@code Capability} scope unless their path matches {@code allowPaths}.
     */
    public RouteAudit requireCapabilityOnMutations(String... allowPaths) {
        addAllowPaths(mutationAllowPaths, allowPaths);
        this.capabilityOnMutations = true;
        return this;
    }

    /**
     * Requires non-internal routes to declare {@code .returns(...)} or an {@code OutcomeMap},
     * exempting {@code DELETE} routes without a typed request body and paths matching {@code
     * allowPaths}.
     */
    public RouteAudit requireTypedContracts(String... allowPaths) {
        addAllowPaths(typedAllowPaths, allowPaths);
        this.typedContracts = true;
        return this;
    }

    /**
     * Requires non-internal routes to belong to a registered {@code Feature} slice unless their
     * path matches {@code allowPaths}.
     */
    public RouteAudit requireFeatureOwnership(String... allowPaths) {
        addAllowPaths(featureAllowPaths, allowPaths);
        this.featureOwnership = true;
        return this;
    }

    /** Requires {@code JoltConfig#problemJson()} to be enabled on the application. */
    public RouteAudit requireProblemJson() {
        this.problemJson = true;
        return this;
    }

    /**
     * Evaluates all enabled rules deterministically against {@code app.routeSpecs()} and {@code
     * app.config()}, returning an unmodifiable list of violation descriptions.
     */
    public List<String> violations() {
        List<String> found = new ArrayList<>();
        if (problemJson && !app.config().problemJson()) {
            found.add("App config must enable problemJson(true) (RFC 9457)");
        }
        for (RouteSpec spec : app.routeSpecs()) {
            String path = spec.path();
            if (Schemas.isInternalPath(path)) {
                continue;
            }
            String method = spec.method().toUpperCase(Locale.ROOT);
            if (capabilityOnMutations
                    && MUTATING_METHODS.contains(method)
                    && spec.capability() == null
                    && !matchesAllowlist(path, mutationAllowPaths)) {
                found.add(method + " " + path + ": mutating route missing Capability scope");
            }
            if (typedContracts
                    && spec.outputType() == null
                    && spec.outcomes() == null
                    && !("DELETE".equals(method) && spec.inputType() == null)
                    && !matchesAllowlist(path, typedAllowPaths)) {
                found.add(
                        method
                                + " "
                                + path
                                + ": route missing typed response contract (.returns or OutcomeMap)");
            }
            if (featureOwnership
                    && spec.feature() == null
                    && !matchesAllowlist(path, featureAllowPaths)) {
                found.add(method + " " + path + ": route missing Feature ownership");
            }
        }
        return List.copyOf(found);
    }

    /** Throws {@link AssertionError} listing all violations if any enabled rule failed. */
    public void assertClean() {
        List<String> found = violations();
        if (found.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("RouteAudit failed with ").append(found.size()).append(" violation(s):\n");
        for (int i = 0; i < found.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(i + 1).append(". ").append(found.get(i));
        }
        throw new AssertionError(sb.toString());
    }

    private static void addAllowPaths(List<String> target, String... allowPaths) {
        Objects.requireNonNull(allowPaths, "allowPaths");
        for (String pattern : allowPaths) {
            Objects.requireNonNull(pattern, "allowPath");
            target.add(pattern);
        }
    }

    private static boolean matchesAllowlist(String path, List<String> allowPaths) {
        if (path == null) {
            return false;
        }
        for (String pattern : allowPaths) {
            if (path.equals(pattern)) {
                return true;
            }
            if (pattern.endsWith("/*")) {
                String prefix = pattern.substring(0, pattern.length() - 2);
                if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                    return true;
                }
            }
        }
        return false;
    }
}
