package in.jolt.auth;

import in.jolt.HttpException;
import in.jolt.HttpStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * JWT access tokens paired with single-use, rotating opaque refresh tokens; reusing one revokes its
 * whole family. Only a SHA-256 hash is stored.
 */
public final class RefreshTokens {

    public record Pair(String accessToken, String refreshToken) {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final JwtAuth jwt;
    private static final System.Logger LOG = System.getLogger(RefreshTokens.class.getName());
    private static final AtomicBoolean WARNED_IN_MEMORY = new AtomicBoolean();

    private RefreshStore store = RefreshStore.inMemory(10_000);
    private boolean defaultStore = true;
    private Duration accessTtl = Duration.ofMinutes(15);
    private Duration refreshTtl = Duration.ofDays(30);
    private Function<String, Map<String, ?>> claims = subject -> Map.of();
    private BiConsumer<String, String> onRevoke = (subject, family) -> {};
    private Clock clock = Clock.systemUTC();

    private RefreshTokens(JwtAuth jwt) {
        this.jwt = Objects.requireNonNull(jwt);
    }

    /**
     * Access tokens last 15 minutes, refresh tokens 30 days, kept in a 10000-entry memory store
     * that a restart empties (logged once as a warning); pass a durable {@link #store} in
     * production.
     */
    public static RefreshTokens of(JwtAuth jwt) {
        return new RefreshTokens(jwt);
    }

    public RefreshTokens accessTtl(Duration ttl) {
        this.accessTtl = positive(ttl);
        return this;
    }

    public RefreshTokens refreshTtl(Duration ttl) {
        this.refreshTtl = positive(ttl);
        return this;
    }

    public RefreshTokens store(RefreshStore store) {
        this.store = Objects.requireNonNull(store);
        this.defaultStore = false;
        return this;
    }

    /** Claims for a subject's access tokens, read again on every refresh. */
    public RefreshTokens claims(Function<String, Map<String, ?>> claims) {
        this.claims = Objects.requireNonNull(claims);
        return this;
    }

    /** Called with the subject and family id each time a family is revoked. */
    public RefreshTokens onRevoke(BiConsumer<String, String> hook) {
        this.onRevoke = Objects.requireNonNull(hook);
        return this;
    }

    RefreshTokens clock(Clock clock) {
        this.clock = clock;
        return this;
    }

    /**
     * Starts a new session for {@code subject}.
     *
     * @throws HttpException 503 if the store is full
     */
    public Pair issue(String subject) {
        String access = jwt.sign(subject, claims.apply(subject), accessTtl);
        String refresh = random(32);
        warnIfInMemoryDefault();
        try {
            store.save(entry(refresh, subject, random(16)));
        } catch (IllegalStateException e) {
            throw full(e);
        }
        return new Pair(access, refresh);
    }

    /**
     * Redeems {@code token} for a new pair and invalidates it. The new tokens are built before the
     * old one is consumed, so a failure leaves it usable.
     *
     * @throws HttpException 401 if the token is unknown, expired or revoked; a token that was
     *     already redeemed also revokes its family. 503 if the store is full.
     */
    public Pair refresh(String token) {
        RefreshStore.Entry old = token == null || token.isEmpty() ? null : store.find(hash(token));
        if (old == null || !old.expires().isAfter(clock.instant())) {
            throw invalid();
        }
        String access = jwt.sign(old.subject(), claims.apply(old.subject()), accessTtl);
        String refresh = random(32);
        boolean rotated;
        try {
            rotated =
                    !old.used()
                            && store.rotate(
                                    old.hash(), entry(refresh, old.subject(), old.family()));
        } catch (IllegalStateException e) {
            throw full(e);
        }
        if (!rotated) {
            revokeFamily(old.subject(), old.family());
            throw invalid();
        }
        return new Pair(access, refresh);
    }

    /** Revokes the session this token belongs to. Unknown tokens are ignored. */
    public void revoke(String token) {
        RefreshStore.Entry entry = token == null ? null : store.find(hash(token));
        if (entry != null) {
            revokeFamily(entry.subject(), entry.family());
        }
    }

    public void revokeAll(String subject) {
        for (String family : store.revokeSubject(subject)) {
            onRevoke.accept(subject, family);
        }
    }

    private void revokeFamily(String subject, String family) {
        store.revokeFamily(family);
        onRevoke.accept(subject, family);
    }

    private RefreshStore.Entry entry(String refresh, String subject, String family) {
        return new RefreshStore.Entry(
                hash(refresh), subject, family, clock.instant().plus(refreshTtl), false);
    }

    private static HttpException full(IllegalStateException e) {
        return new HttpException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
    }

    private static HttpException invalid() {
        return new HttpException(HttpStatus.UNAUTHORIZED, "Invalid refresh token");
    }

    private static Duration positive(Duration d) {
        if (d.isZero() || d.isNegative()) {
            throw new IllegalArgumentException("TTL must be positive");
        }
        return d;
    }

    private static String random(int bytes) {
        byte[] raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return B64.encodeToString(raw);
    }

    private static String hash(String token) {
        try {
            return B64.encodeToString(
                    MessageDigest.getInstance("SHA-256")
                            .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private void warnIfInMemoryDefault() {
        if (defaultStore && WARNED_IN_MEMORY.compareAndSet(false, true)) {
            LOG.log(
                    System.Logger.Level.WARNING,
                    "RefreshTokens is using the default in-memory RefreshStore: every restart"
                            + " signs all users out. Call store(...) with a durable RefreshStore"
                            + " in production.");
        }
    }

    static void resetInMemoryWarningForTest() {
        WARNED_IN_MEMORY.set(false);
    }
}
