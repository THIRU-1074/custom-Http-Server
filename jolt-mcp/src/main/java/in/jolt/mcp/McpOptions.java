package in.jolt.mcp;

import in.jolt.Middleware;
import java.util.Set;

/**
 * MCP endpoint settings.
 *
 * @param allowedOrigins {@code Origin} values accepted; requests without an Origin always pass
 * @param auth optional middleware run before the endpoint, or {@code null}
 * @param name server name reported in {@code initialize}
 * @param resourcesExposed whether {@code resources/list} and {@code resources/read} are enabled
 */
public record McpOptions(
        Set<String> allowedOrigins, Middleware auth, String name, boolean resourcesExposed) {

    public McpOptions(Set<String> allowedOrigins, Middleware auth, String name) {
        this(allowedOrigins, auth, name, false);
    }

    public static McpOptions defaults() {
        return new McpOptions(Set.of(), null, "jolt", false);
    }

    /** Browsers send Origin; anything not listed here is rejected with 403. */
    public McpOptions allowOrigins(String... origins) {
        return new McpOptions(Set.of(origins), auth, name, resourcesExposed);
    }

    public McpOptions auth(Middleware mw) {
        return new McpOptions(allowedOrigins, mw, name, resourcesExposed);
    }

    public McpOptions name(String serverName) {
        return new McpOptions(allowedOrigins, auth, serverName, resourcesExposed);
    }

    /**
     * Enables opt-in MCP resources ({@code jolt://llms.txt}, {@code jolt://openapi.json}, {@code
     * jolt://routes}).
     */
    public McpOptions exposeResources() {
        return exposeResources(true);
    }

    /** Enables or disables opt-in MCP resources. */
    public McpOptions exposeResources(boolean enabled) {
        return new McpOptions(allowedOrigins, auth, name, enabled);
    }
}
