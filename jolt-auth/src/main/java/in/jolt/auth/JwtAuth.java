package in.jolt.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.Claim;
import com.auth0.jwt.interfaces.DecodedJWT;
import in.jolt.Capability;
import in.jolt.HttpException;
import in.jolt.HttpStatus;
import in.jolt.Middleware;
import in.jolt.Request;
import in.jolt.Response;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * HS256 JWT signing and a bearer-token middleware. The secret has no default and must be supplied
 * by the caller, at least 32 bytes long. Other algorithms and tokens without {@code exp} are
 * rejected.
 */
public final class JwtAuth {

    private static final int MIN_SECRET_BYTES = 32;

    private final Algorithm algorithm;
    private final JWTVerifier verifier;

    private JwtAuth(String secret) {
        Objects.requireNonNull(secret, "JWT secret must be supplied");
        if (secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException(
                    "JWT secret must be at least " + MIN_SECRET_BYTES + " bytes");
        }
        this.algorithm = Algorithm.HMAC256(secret);
        this.verifier = JWT.require(algorithm).withClaimPresence("exp").build();
    }

    public static JwtAuth hs256(String secret) {
        return new JwtAuth(secret);
    }

    /**
     * Signs a token for {@code subject} that expires after {@code ttl}. Claim values may be String,
     * Boolean, Integer, Long, Double, Instant, Date or a Collection of those; null or any other
     * type throws IllegalArgumentException.
     */
    public String sign(String subject, Map<String, ?> claims, Duration ttl) {
        Instant now = Instant.now();
        var builder =
                JWT.create()
                        .withSubject(subject)
                        .withIssuedAt(Date.from(now))
                        .withExpiresAt(Date.from(now.plus(ttl)));
        claims.forEach(
                (k, v) -> {
                    switch (v) {
                        case null ->
                                throw new IllegalArgumentException("Claim '" + k + "' is null");
                        case String s -> builder.withClaim(k, s);
                        case Boolean b -> builder.withClaim(k, b);
                        case Integer i -> builder.withClaim(k, i);
                        case Long l -> builder.withClaim(k, l);
                        case Double d -> builder.withClaim(k, d);
                        case Instant t -> builder.withClaim(k, t);
                        case Date d -> builder.withClaim(k, d);
                        case Collection<?> c -> builder.withClaim(k, List.copyOf(c));
                        default ->
                                throw new IllegalArgumentException(
                                        "Claim '"
                                                + k
                                                + "' has unsupported type "
                                                + v.getClass().getName());
                    }
                });
        return builder.sign(algorithm);
    }

    /**
     * Requires {@code Authorization: Bearer <token>}. On success sets request attributes {@code
     * user} (the subject) and {@code claims} (a {@code Map<String, Object>}); otherwise sets {@code
     * WWW-Authenticate: Bearer} and throws {@link HttpException} 401.
     */
    public Middleware middleware() {
        return (req, res, next) -> {
            String header = req.header("Authorization");
            if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                throw unauthorized(res, "Missing bearer token");
            }
            DecodedJWT jwt;
            try {
                jwt = verifier.verify(header.substring(7).trim());
            } catch (JWTVerificationException e) {
                throw unauthorized(res, "Invalid or expired token");
            }
            req.attr("user", jwt.getSubject()).attr("claims", claims(jwt));
            next.run();
        };
    }

    /** Capability verifying a bearer JWT and extracting an immutable {@link Principal}. */
    public Capability<Principal> capability() {
        Middleware base = middleware();
        Middleware guard =
                (req, res, next) ->
                        base.handle(
                                req,
                                res,
                                () -> {
                                    if (req.attr("user") == null) {
                                        throw unauthorized(res, "Missing subject");
                                    }
                                    next.run();
                                });
        return Capability.of("jwt", guard, JwtAuth::extractPrincipal);
    }

    /** Refined capability requiring the caller to hold at least one of {@code roles}. */
    public Capability<Principal> roleCapability(String... roles) {
        validateRoles(roles);
        Middleware guard = Auth.requireRole(roles);
        return capability().refine(String.join("|", roles), guard);
    }

    /** Refined capability requiring the caller to hold every role in {@code roles}. */
    public Capability<Principal> allRolesCapability(String... roles) {
        validateRoles(roles);
        Middleware guard = Auth.requireAll(roles);
        return capability().refine(String.join("&", roles), guard);
    }

    private static void validateRoles(String... roles) {
        if (roles == null || roles.length == 0) {
            throw new IllegalArgumentException("At least one role is required");
        }
        for (String role : roles) {
            if (role == null || role.isBlank()) {
                throw new IllegalArgumentException("Role must not be blank");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Principal extractPrincipal(Request req) {
        String subject = (String) req.attr("user");
        if (subject == null) {
            return null;
        }
        Map<String, Object> claims = (Map<String, Object>) req.attr("claims");
        return new Principal(subject, claims, Auth.rolesOf(claims));
    }

    private static HttpException unauthorized(Response res, String message) {
        res.header("WWW-Authenticate", "Bearer");
        return new HttpException(HttpStatus.UNAUTHORIZED, message);
    }

    private static Map<String, Object> claims(DecodedJWT jwt) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Claim> e : jwt.getClaims().entrySet()) {
            Claim c = e.getValue();
            Object v = c.asString();
            if (v == null) {
                v = c.asLong();
            }
            if (v == null) {
                v = c.asBoolean();
            }
            if (v == null) {
                v = c.asList(Object.class);
            }
            if (v != null) {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }
}
