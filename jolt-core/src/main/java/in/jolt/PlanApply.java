package in.jolt;

import in.jolt.internal.json.Json;
import in.jolt.internal.routing.RouteTrie;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Middleware for transactional plan &amp; apply on routes marked {@code .previewable()}: {@code
 * Prefer: dry-run} returns a JSON preview and a single-use HMAC-SHA256 {@code confirmToken}; {@code
 * X-Confirm-Token} verifies request binding, expiry, and single-use consumption before running
 * live.
 */
public final class PlanApply implements Middleware {

    private static final String ATTR_CONTEXT = "jolt.planContext";
    private static final String ALGORITHM = "HmacSHA256";
    private static final int MIN_SECRET_BYTES = 32;
    private static final int NONCE_BYTES = 16;
    private static final int MAC_BYTES = 32;
    private static final HexFormat HEX = HexFormat.of();

    private record RouteSnapshot(App app, int specCount, Map<String, RouteTrie<Boolean>> tries) {}

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Long> pendingTokens = new LinkedHashMap<>();

    private Duration ttl = Duration.ofMinutes(5);
    private int maxTokens = 10_000;
    private boolean requireConfirmation;
    private Function<Request, String> scopeFn = PlanApply::defaultScope;
    private Clock clock = Clock.systemUTC();
    private volatile RouteSnapshot snapshot;

    private PlanApply(byte[] secret) {
        this.key = new SecretKeySpec(secret, ALGORITHM);
    }

    /** Creates a {@link PlanApply} middleware signing confirmation tokens with HMAC-SHA256. */
    public static PlanApply hmacSha256(String secret) {
        if (secret == null) {
            throw new IllegalArgumentException("secret must be at least 32 UTF-8 bytes");
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException("secret must be at least 32 UTF-8 bytes");
        }
        return new PlanApply(bytes);
    }

    /** Returns the {@link PlanContext} attached to {@code req}, or a live context if absent. */
    public static PlanContext of(Request req) {
        Objects.requireNonNull(req, "req");
        Object attr = req.attr(ATTR_CONTEXT);
        return attr instanceof PlanContext ctx ? ctx : PlanContext.live();
    }

    /** Sets how long a issued confirmation token remains valid; default 5 minutes. */
    public PlanApply ttl(Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        this.ttl = ttl;
        return this;
    }

    /** Sets the maximum number of pending unconsumed tokens held in memory; default 10,000. */
    public PlanApply maxTokens(int max) {
        if (max <= 0) {
            throw new IllegalArgumentException("maxTokens must be positive");
        }
        this.maxTokens = max;
        return this;
    }

    /** Rejects direct calls to previewable routes without {@code X-Confirm-Token} (HTTP 428). */
    public PlanApply requireConfirmation() {
        this.requireConfirmation = true;
        return this;
    }

    /** Sets the caller scope function bound into every confirmation token. */
    public PlanApply scope(Function<Request, String> scopeFn) {
        this.scopeFn = Objects.requireNonNull(scopeFn, "scopeFn");
        return this;
    }

    /** Sets the clock used for token issuance and expiry checks; default UTC system clock. */
    public PlanApply clock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        return this;
    }

    @Override
    public void handle(Request req, Response res, Next next) throws Exception {
        if (!isPreviewable(req)) {
            next.run();
            return;
        }
        boolean dryRun = hasDryRunPrefer(req.header("Prefer"));
        String confirmToken = normalizeHeader(req.header("X-Confirm-Token"));
        if (dryRun && confirmToken != null) {
            throw new HttpException(
                    HttpStatus.BAD_REQUEST, "Cannot combine Prefer: dry-run with X-Confirm-Token");
        }
        if (dryRun && "HEAD".equals(req.method())) {
            throw new HttpException(
                    HttpStatus.BAD_REQUEST, "Prefer: dry-run is not supported for HEAD requests");
        }
        if (dryRun) {
            handleDryRun(req, res, next);
            return;
        }
        if (confirmToken != null) {
            handleApply(req, next, confirmToken);
            return;
        }
        if (requireConfirmation) {
            throw new HttpException(
                    HttpStatus.PRECONDITION_REQUIRED,
                    "Confirmation required; send Prefer: dry-run first");
        }
        req.attr(ATTR_CONTEXT, PlanContext.live());
        next.run();
    }

    private void handleDryRun(Request req, Response res, Next next) throws Exception {
        String scope = resolveScope(req);
        Response.HeaderSnapshot preHandler = res.snapshotHeaders();
        PlanContext ctx = PlanContext.dryRun();
        req.attr(ATTR_CONTEXT, ctx);
        next.run();
        if (res.isStreaming()) {
            return;
        }
        int previewStatus = res.statusCode();
        if (previewStatus < 200 || previewStatus >= 300) {
            return;
        }
        Object preview = extractPreview(res);

        Instant now = clock.instant();
        long nowSec = now.getEpochSecond();
        Instant expiresAt = now.plus(ttl);
        long expSec = expiresAt.getEpochSecond();
        String nonce = generateNonce();
        String sigHex = HEX.formatHex(hmacBinding(nonce, req, scope, expSec));
        String token = nonce + "." + expSec + "." + sigHex;

        synchronized (pendingTokens) {
            pruneExpiredLocked(nowSec);
            if (pendingTokens.size() >= maxTokens) {
                throw new HttpException(HttpStatus.SERVICE_UNAVAILABLE, "Too many pending plans");
            }
            pendingTokens.put(nonce, expSec);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dryRun", true);
        payload.put("previewStatus", previewStatus);
        payload.put("preview", preview);
        payload.put("effects", ctx.effects());
        payload.put("confirmToken", token);
        payload.put("expiresAt", expiresAt.toString());
        try {
            res.resetForDryRun(preHandler);
            res.status(HttpStatus.OK)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .json(payload);
        } catch (Throwable t) {
            synchronized (pendingTokens) {
                pendingTokens.remove(nonce);
            }
            throw t;
        }
    }

    private void handleApply(Request req, Next next, String confirmToken) throws Exception {
        String[] parts = confirmToken.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty()) {
            throw new HttpException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid confirm token");
        }
        String nonce = parts[0];
        long expSec;
        byte[] givenSig;
        try {
            expSec = Long.parseLong(parts[1]);
            givenSig = HEX.parseHex(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new HttpException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid confirm token");
        }
        if (givenSig.length != MAC_BYTES) {
            throw new HttpException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid confirm token");
        }

        String scope = resolveScope(req);
        byte[] expectedSig = hmacBinding(nonce, req, scope, expSec);
        if (!MessageDigest.isEqual(expectedSig, givenSig)) {
            throw new HttpException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Confirm token does not match request");
        }
        long nowSec = clock.instant().getEpochSecond();
        if (nowSec > expSec) {
            synchronized (pendingTokens) {
                pendingTokens.remove(nonce);
            }
            throw new HttpException(HttpStatus.CONFLICT, "Confirm token expired");
        }
        Long storedExp = consumeNonce(nonce);
        if (storedExp == null) {
            throw new HttpException(HttpStatus.CONFLICT, "Confirm token already used or unknown");
        }
        req.attr(ATTR_CONTEXT, PlanContext.live());
        next.run();
    }

    private Long consumeNonce(String nonce) {
        synchronized (pendingTokens) {
            return pendingTokens.remove(nonce);
        }
    }

    private void pruneExpiredLocked(long nowSec) {
        Iterator<Map.Entry<String, Long>> it = pendingTokens.entrySet().iterator();
        while (it.hasNext()) {
            if (nowSec > it.next().getValue()) {
                it.remove();
            }
        }
    }

    private boolean isPreviewable(Request req) {
        App app = req.joltApp();
        if (app == null) {
            return false;
        }
        List<RouteSpec> specs = app.routeSpecs();
        RouteSnapshot snap = this.snapshot;
        if (snap == null || snap.app() != app || snap.specCount() != specs.size()) {
            snap = buildSnapshot(app, specs);
            this.snapshot = snap;
        }
        RouteTrie<Boolean> trie = snap.tries().get(req.method());
        RouteTrie.Match<Boolean> hit = trie == null ? null : trie.find(req.path());
        if (hit == null && "HEAD".equals(req.method())) {
            RouteTrie<Boolean> getTrie = snap.tries().get("GET");
            hit = getTrie == null ? null : getTrie.find(req.path());
        }
        return hit != null && Boolean.TRUE.equals(hit.value());
    }

    private static RouteSnapshot buildSnapshot(App app, List<RouteSpec> specs) {
        Map<String, RouteTrie<Boolean>> tries = new HashMap<>();
        for (RouteSpec spec : specs) {
            tries.computeIfAbsent(spec.method(), k -> new RouteTrie<>())
                    .insert(spec.path(), spec.previewable());
        }
        return new RouteSnapshot(app, specs.size(), Map.copyOf(tries));
    }

    private String resolveScope(Request req) {
        String s = scopeFn.apply(req);
        return s == null ? "" : s;
    }

    private static String defaultScope(Request req) {
        Object user = req.attr("user");
        if (user instanceof CharSequence || user instanceof Number) {
            return "user:" + user;
        }
        String auth = normalizeHeader(req.header("Authorization"));
        if (auth != null) {
            return "auth:" + sha256Hex(auth.getBytes(StandardCharsets.UTF_8));
        }
        String addr = normalizeHeader(req.remoteAddress());
        if (addr != null) {
            return "ip:" + addr;
        }
        return "anon";
    }

    private static boolean hasDryRunPrefer(String header) {
        if (header == null || header.isBlank()) {
            return false;
        }
        for (String part : header.split(",")) {
            int semi = part.indexOf(';');
            String token = (semi < 0 ? part : part.substring(0, semi)).strip();
            if (token.equalsIgnoreCase("dry-run")) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeHeader(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static Object extractPreview(Response res) {
        byte[] body = res.body();
        if (body == null || body.length == 0) {
            return null;
        }
        String contentType = res.headerValue("Content-Type");
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json")) {
            String text = new String(body, StandardCharsets.UTF_8);
            try {
                return Json.parse(text);
            } catch (IllegalArgumentException e) {
                return text;
            }
        }
        if (isText(contentType)) {
            return new String(body, StandardCharsets.UTF_8);
        }
        return null;
    }

    private static boolean isText(String contentType) {
        if (contentType == null) {
            return true;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.startsWith("text/") || lower.contains("charset=") || lower.contains("xml");
    }

    private String generateNonce() {
        byte[] bytes = new byte[NONCE_BYTES];
        random.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    private byte[] hmacBinding(String nonce, Request req, String scope, long expSec) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            feedField(mac, nonce);
            feedField(mac, req.method());
            feedField(mac, req.path());
            feedField(mac, req.rawQuery());
            feedField(mac, sha256Hex(req.body()));
            feedField(mac, scope);
            feedField(mac, Long.toString(expSec));
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static void feedField(Mac mac, String value) {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        int len = bytes.length;
        mac.update((byte) (len >>> 24));
        mac.update((byte) (len >>> 16));
        mac.update((byte) (len >>> 8));
        mac.update((byte) len);
        mac.update(bytes);
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
