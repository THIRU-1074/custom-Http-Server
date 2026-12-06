package in.jolt.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.OutcomeMap;
import in.jolt.RouteSpec;
import in.jolt.test.JoltTest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class JwtCapabilityTest {

    private static final JwtAuth JWT = JwtAuth.hs256("test-secret-test-secret-test-secret");

    sealed interface AccountReply permits AccountOk, AccountForbidden {}

    record AccountOk(String subject, Set<String> roles) implements AccountReply {}

    record AccountForbidden(String message) implements AccountReply {}

    private static String bearer(String subject, Map<String, ?> claims) {
        return "Bearer " + JWT.sign(subject, claims, Duration.ofMinutes(5));
    }

    @Test
    void principalCopiesDefensivelyAndChecksRoles() {
        Principal empty = new Principal("alice", null, null);
        assertEquals(Map.of(), empty.claims());
        assertEquals(Set.of(), empty.roles());
        assertFalse(empty.hasRole("admin"));
        assertFalse(empty.hasRole(null));

        List<String> sourceRoles = new ArrayList<>(List.of("admin", "ops"));
        Principal full =
                new Principal("bob", Map.of("org", "acme", "roles", sourceRoles), Set.of("admin"));
        sourceRoles.add("mutated");
        assertTrue(full.hasRole("admin"));
        assertThrows(UnsupportedOperationException.class, () -> full.claims().put("x", "y"));
        assertThrows(UnsupportedOperationException.class, () -> full.roles().add("root"));
        @SuppressWarnings("unchecked")
        List<Object> claimRoles = (List<Object>) full.claims().get("roles");
        assertEquals(List.of("admin", "ops"), claimRoles);
        assertThrows(UnsupportedOperationException.class, () -> claimRoles.add("mutated"));
    }

    @Test
    void jwtCapabilitiesEnforceAuthRolesAndRecordMetadata() {
        assertThrows(IllegalArgumentException.class, JWT::roleCapability);
        assertThrows(IllegalArgumentException.class, JWT::allRolesCapability);
        assertThrows(IllegalArgumentException.class, () -> JWT.roleCapability("admin", " "));
        assertThrows(IllegalArgumentException.class, () -> JWT.roleCapability((String) null));
        assertThrows(IllegalArgumentException.class, () -> JWT.allRolesCapability("editor", ""));

        OutcomeMap<AccountReply> outcomes =
                OutcomeMap.of(AccountReply.class)
                        .on(AccountOk.class, 200)
                        .on(AccountForbidden.class, 403)
                        .build();

        App app = Jolt.create();
        app.scoped(
                JWT.capability(),
                r ->
                        r.get(
                                "/me",
                                (p, params) ->
                                        Map.of("sub", p.subject(), "admin", p.hasRole("admin"))));
        app.scoped(
                "/admin",
                JWT.roleCapability("admin", "root"),
                r ->
                        r.get(
                                "/panel",
                                outcomes,
                                (p, params) -> new AccountOk(p.subject(), p.roles())));
        app.scoped(
                "/billing",
                JWT.allRolesCapability("editor", "billing"),
                r -> r.get("/edit", (p, params) -> Map.of("ok", true)));

        JoltTest t = JoltTest.of(app);
        t.get("/me").expect(401).header("WWW-Authenticate", "Bearer");
        t.get("/me")
                .header("Authorization", bearer("alice", Map.of("role", "user")))
                .expect(200)
                .bodyContains("\"sub\":\"alice\"")
                .bodyContains("\"admin\":false");

        t.get("/admin/panel")
                .header("Authorization", bearer("alice", Map.of("roles", List.of("user"))))
                .expect(403);
        t.get("/admin/panel")
                .header("Authorization", bearer("bob", Map.of("roles", "user, admin")))
                .expect(200)
                .bodyContains("\"subject\":\"bob\"")
                .bodyContains("\"admin\"");

        t.get("/billing/edit")
                .header("Authorization", bearer("carol", Map.of("roles", List.of("editor"))))
                .expect(403);
        t.get("/billing/edit")
                .header(
                        "Authorization",
                        bearer("carol", Map.of("roles", List.of("editor", "billing"))))
                .expect(200)
                .body("{\"ok\":true}");

        List<RouteSpec> specs = app.routeSpecs();
        assertEquals("jwt", specs.get(0).capability());
        assertEquals("/admin/panel", specs.get(1).path());
        assertEquals("jwt:admin|root", specs.get(1).capability());
        assertEquals(outcomes, specs.get(1).outcomes());
        assertEquals("/billing/edit", specs.get(2).path());
        assertEquals("jwt:editor&billing", specs.get(2).capability());

        String noSubjectToken =
                com.auth0
                        .jwt
                        .JWT
                        .create()
                        .withExpiresAt(Date.from(Instant.now().plusSeconds(60)))
                        .sign(
                                com.auth0.jwt.algorithms.Algorithm.HMAC256(
                                        "test-secret-test-secret-test-secret"));
        t.get("/me")
                .header("Authorization", "Bearer " + noSubjectToken)
                .expect(401)
                .header("WWW-Authenticate", "Bearer");
    }
}
