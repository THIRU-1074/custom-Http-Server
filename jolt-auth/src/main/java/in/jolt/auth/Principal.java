package in.jolt.auth;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Authenticated caller identity extracted from verified token claims and roles. */
public record Principal(String subject, Map<String, Object> claims, Set<String> roles) {

    public Principal {
        claims = copyClaims(claims);
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    /** Returns {@code true} when {@code role} is present in {@link #roles()}. */
    public boolean hasRole(String role) {
        return role != null && roles.contains(role);
    }

    private static Map<String, Object> copyClaims(Map<String, Object> claims) {
        if (claims == null || claims.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>(claims.size());
        claims.forEach((k, v) -> copy.put(k, v instanceof List<?> list ? List.copyOf(list) : v));
        return Map.copyOf(copy);
    }
}
