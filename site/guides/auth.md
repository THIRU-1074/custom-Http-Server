# Authentication

The `jolt-auth` module adds HS256 JWT bearer tokens, HTTP Basic auth, role checks, password hashing and rotating refresh tokens. Core Jolt has no dependencies; `jolt-auth` depends on `jolt-core` and the `java-jwt` library.

=== "Maven"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-auth</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

=== "Gradle"

    ```kotlin
    implementation("io.github.thiru-1074:jolt-auth:0.6.0")
    ```

## Minimal example

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.auth.JwtAuth;
import java.time.Duration;
import java.util.Map;

public class Main {
    public static void main(String[] args) {
        JwtAuth jwt = JwtAuth.hs256(System.getenv("JWT_SECRET"));   // 32+ bytes, no default

        App app = Jolt.create();
        app.post("/token", (req, res) ->
                res.json(Map.of("token", jwt.sign("alice", Map.of("role", "admin"), Duration.ofHours(1)))));

        app.use("/api", jwt.middleware());
        app.get("/api/me", (req, res) -> res.json(Map.of("user", req.attr("user"))));

        app.listen(8080).closeOnShutdown();
    }
}
```

```bash
TOKEN=$(curl -s -X POST http://127.0.0.1:8080/token | sed 's/.*"token":"\([^"]*\)".*/\1/')
curl -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8080/api/me
curl -i http://127.0.0.1:8080/api/me      # 401, WWW-Authenticate: Bearer
```

The `/token` route above signs a token for anyone. That is only for the demo; a real login checks a password first (see below).

## JWT (HS256)

`JwtAuth.hs256(secret)` needs a secret of at least 32 bytes and throws `IllegalArgumentException` otherwise. There is no default secret and a null secret throws `NullPointerException`, so a missing environment variable fails at startup instead of running with a weak key. Only HS256 tokens that carry an `exp` claim are accepted.

`jwt.sign(subject, claims, ttl)` returns a token that expires after `ttl`. Claim values may be `String`, `Boolean`, `Integer`, `Long`, `Double`, `Instant`, `Date` or a `Collection` of those. Null or any other type throws `IllegalArgumentException`.

`jwt.middleware()` requires `Authorization: Bearer <token>`. On success it sets two request attributes:

| Attribute | Value |
| --- | --- |
| `user` | the token subject (`String`) |
| `claims` | the claims as a `Map<String, Object>` (strings, numbers, booleans, lists) |

Otherwise it sets `WWW-Authenticate: Bearer` and throws an `HttpException` with status 401, so `onError` and problem+json apply. There is no separate public "verify" method: verification happens in the middleware or in a capability.

### Roles

Install role checks after the middleware. `Auth.requireRole(...)` passes when the caller has at least one role, `Auth.requireAll(...)` when the caller has every role. Roles are read from the `role` and `roles` claims, as a string (split on spaces and commas) or a list.

```java
import in.jolt.auth.Auth;

app.use("/api", jwt.middleware());
app.use("/admin", jwt.middleware());
app.use("/admin", Auth.requireRole("admin"));
```

No user (middleware missing or ordered after) gives 401; the wrong role gives 403.

## Capabilities and Principal

In a capability-based app, `jwt.capability()` is a `Capability<Principal>`: it verifies the bearer token and hands your handler an immutable `Principal(subject, claims, roles)` with `hasRole(role)`. Routes registered through `app.scoped(...)` receive it as the first handler argument.

```java
import in.jolt.auth.JwtAuth;
import java.util.Map;

app.scoped(jwt.capability(), r ->
        r.get("/me", (p, params) -> Map.of("sub", p.subject(), "admin", p.hasRole("admin"))));

app.scoped("/admin", jwt.roleCapability("admin", "root"), r ->
        r.get("/panel", (p, params) -> Map.of("hello", p.subject())));

app.scoped("/billing", jwt.allRolesCapability("editor", "billing"), r ->
        r.get("/edit", (p, params) -> Map.of("ok", true)));
```

| Method | Requires |
| --- | --- |
| `jwt.capability()` | a valid bearer token with a subject (name `jwt`) |
| `jwt.roleCapability(roles...)` | at least one of the roles (name `jwt:admin|root`) |
| `jwt.allRolesCapability(roles...)` | every one of the roles (name `jwt:editor&billing`) |

Both role methods throw `IllegalArgumentException` for no roles or a blank role. The capability name appears in the route listing and in contracts. See [Features and capabilities](features.md).

## Basic auth

```java
import in.jolt.auth.BasicAuth;
import in.jolt.auth.PasswordHasher;

app.use("/admin", BasicAuth.require((user, pass) ->
        user.equals("ops") && PasswordHasher.verify(pass, storedHash)));
```

On success `user` is set. Failure sets `WWW-Authenticate: Basic realm="jolt"` and throws 401. Plain Basic carries no roles; pass a second argument, `BasicAuth.require(verifier, user -> List.of("admin"))`, to set `claims.roles` so `Auth.requireRole` works after it. Use Basic over HTTPS only.

## Password hashing

`PasswordHasher` uses PBKDF2-HMAC-SHA256 with a random salt and 210000 iterations (`PasswordHasher.DEFAULT_ITERATIONS`). Stored values look like `pbkdf2$iterations$salt$hash`.

```java
String stored = PasswordHasher.hash("correct horse");        // store this
boolean ok = PasswordHasher.verify("correct horse", stored); // constant time

if (ok && PasswordHasher.needsRehash(stored)) {
    // iteration count is below the current default: hash again and save
}
```

`verify` returns false for a wrong password or any malformed stored value and never throws on input. `hash` and `needsRehash` also accept `char[]` and an explicit iteration count.

## A login endpoint

```java
import in.jolt.App;
import in.jolt.HttpException;
import in.jolt.Jolt;
import in.jolt.RateLimit;
import in.jolt.auth.JwtAuth;
import in.jolt.auth.PasswordHasher;
import java.time.Duration;
import java.util.Map;

public class Main {
    record Login(String username, String password) {}

    public static void main(String[] args) {
        JwtAuth jwt = JwtAuth.hs256(System.getenv("JWT_SECRET"));
        Map<String, String> users = Map.of("alice", PasswordHasher.hash("correct horse"));
        String dummy = PasswordHasher.hash("not a real password");

        App app = Jolt.create();
        app.use("/login", RateLimit.perIp(5, Duration.ofMinutes(1)));
        app.post("/login", (req, res) -> {
            Login in = req.body(Login.class);
            String hash = users.get(in.username());
            boolean ok = PasswordHasher.verify(in.password(), hash != null ? hash : dummy);
            if (hash == null || !ok) {
                throw new HttpException(401, "Invalid credentials");
            }
            res.json(Map.of("token", jwt.sign(in.username(), Map.of("role", "user"), Duration.ofMinutes(15))));
        });
        app.listen(8080).closeOnShutdown();
    }
}
```

Hashing a dummy value for unknown users keeps the response time the same, so the endpoint does not reveal which usernames exist. Rate-limit the login route.

## Refresh tokens

Short-lived access tokens are safer, but users should not log in every 15 minutes. `RefreshTokens` pairs a JWT access token with an opaque, single-use refresh token.

```java
import in.jolt.auth.RefreshTokens;
import java.time.Duration;
import java.util.List;
import java.util.Map;

RefreshTokens refresh = RefreshTokens.of(jwt)
        .accessTtl(Duration.ofMinutes(15))                       // default 15 minutes
        .refreshTtl(Duration.ofDays(30))                         // default 30 days
        .claims(sub -> Map.of("roles", List.of("user")))         // read again on every refresh
        .onRevoke((sub, family) -> System.out.println("revoked " + sub));
```

| Method | Behaviour |
| --- | --- |
| `issue(subject)` | Starts a session and returns `RefreshTokens.Pair(accessToken, refreshToken)`. |
| `refresh(token)` | Redeems a refresh token for a new pair and invalidates the old one. |
| `revoke(token)` | Revokes that token's session (its family). Unknown tokens are ignored. |
| `revokeAll(subject)` | Revokes every session of the subject, for example on password change. |

### Rotation, families and reuse detection

Every login creates a new family. Each `refresh` consumes the presented token and returns a new one in the same family. Tokens are 256-bit random values; only their SHA-256 hash is stored.

If an already-used token is presented again, someone has a copy of an old token, so Jolt revokes the whole family: the thief and the real user are both logged out and must sign in again. A token that is unknown, expired or revoked gets `401 Invalid refresh token`. If the store is full the call fails with `503`. The new tokens are built before the old one is consumed, so a failure does not burn the user's token.

### Sending the refresh token in a cookie

Keep the refresh token out of JavaScript with an `HttpOnly` cookie, scoped to the refresh path:

```java
String cookieAttrs = "Path=/auth; HttpOnly; Secure; SameSite=Strict; Max-Age=" + Duration.ofDays(30).toSeconds();

app.post("/auth/login", (req, res) -> {
    // ... check the password as above, then:
    RefreshTokens.Pair pair = refresh.issue("alice");
    res.cookie("refresh", pair.refreshToken(), cookieAttrs);
    res.json(Map.of("accessToken", pair.accessToken()));
});

app.post("/auth/refresh", (req, res) -> {
    RefreshTokens.Pair pair = refresh.refresh(req.cookie("refresh"));   // 401 if missing or bad
    res.cookie("refresh", pair.refreshToken(), cookieAttrs);
    res.json(Map.of("accessToken", pair.accessToken()));
});

app.post("/auth/logout", (req, res) -> {
    refresh.revoke(req.cookie("refresh"));
    res.cookie("refresh", "", "Path=/auth; HttpOnly; Secure; SameSite=Strict; Max-Age=0");
    res.status(204);
});
```

Add `Csrf.protect()` as well for cookie-authenticated routes; see [Security defaults](security.md).

### The default store is in memory

!!! warning "Every restart signs everyone out"
    `RefreshTokens` keeps its records in a bounded in-memory store by default (10000 entries, at most 20 live tokens per subject). Restarting the process, or running two instances behind a load balancer, loses or splits those records: users are signed out, or get a 401 on the instance that never saw their token. For production, pass a durable store with `.store(...)`.

### A durable store with jolt-db

`RefreshStore` has five methods. `rotate` must be atomic: two concurrent refreshes with the same token must not both succeed. This sketch uses [jolt-db](database.md) on SQLite (`TxMode.IMMEDIATE` takes the write lock up front). Treat it as a starting point: add indexes, a per-subject cap if you want one, and test it against your database.

```sql
CREATE TABLE refresh_tokens (
  hash       TEXT PRIMARY KEY,
  subject    TEXT NOT NULL,
  family     TEXT NOT NULL,
  expires_at INTEGER NOT NULL,          -- epoch milliseconds
  used       INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX refresh_tokens_subject ON refresh_tokens (subject);
CREATE INDEX refresh_tokens_family ON refresh_tokens (family);

CREATE TABLE refresh_revoked (
  family   TEXT PRIMARY KEY,
  until_at INTEGER NOT NULL             -- epoch milliseconds
);
```

```java
import in.jolt.auth.RefreshStore;
import in.jolt.db.Db;
import in.jolt.db.RowMapper;
import in.jolt.db.Sql;
import in.jolt.db.TxMode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public final class DbRefreshStore implements RefreshStore {

    private static final RowMapper<Entry> ENTRY = rs -> new Entry(
            rs.getString("hash"),
            rs.getString("subject"),
            rs.getString("family"),
            Instant.ofEpochMilli(rs.getLong("expires_at")),
            rs.getInt("used") != 0);

    private final Db db;

    public DbRefreshStore(Db db) {
        this.db = db;
    }

    @Override
    public void save(Entry e) {
        db.inTransaction(TxMode.IMMEDIATE, sql -> {
            purge(sql);
            if (revoked(sql, e.family())) {
                throw new IllegalStateException("Refresh token family was revoked");
            }
            insert(sql, e);
            return null;
        });
    }

    @Override
    public Entry find(String hash) {
        return db.queryOne("SELECT * FROM refresh_tokens WHERE hash = ?", ENTRY, hash).orElse(null);
    }

    @Override
    public boolean rotate(String oldHash, Entry next) {
        return db.inTransaction(TxMode.IMMEDIATE, sql -> {
            purge(sql);
            if (revoked(sql, next.family())) {
                return false;
            }
            // Only one caller can flip used from 0 to 1.
            int flipped = sql.update(
                    "UPDATE refresh_tokens SET used = 1 WHERE hash = ? AND family = ? AND used = 0",
                    oldHash, next.family());
            if (flipped != 1) {
                return false;
            }
            insert(sql, next);
            return true;
        });
    }

    @Override
    public void revokeFamily(String family) {
        db.inTransaction(TxMode.IMMEDIATE, sql -> {
            long until = sql.queryOne(
                    "SELECT MAX(expires_at) FROM refresh_tokens WHERE family = ?",
                    rs -> rs.getLong(1), family).orElse(0L);
            sql.update("DELETE FROM refresh_tokens WHERE family = ?", family);
            tombstone(sql, family, until);
            return null;
        });
    }

    @Override
    public Set<String> revokeSubject(String subject) {
        return db.inTransaction(TxMode.IMMEDIATE, sql -> {
            Map<String, Long> families = new LinkedHashMap<>();
            sql.query("SELECT family, MAX(expires_at) FROM refresh_tokens WHERE subject = ? GROUP BY family",
                    rs -> families.put(rs.getString(1), rs.getLong(2)), subject);
            sql.update("DELETE FROM refresh_tokens WHERE subject = ?", subject);
            families.forEach((family, until) -> tombstone(sql, family, until));
            return Set.copyOf(families.keySet());
        });
    }

    private static void insert(Sql sql, Entry e) {
        sql.update("INSERT INTO refresh_tokens (hash, subject, family, expires_at, used) VALUES (?, ?, ?, ?, 0)",
                e.hash(), e.subject(), e.family(), e.expires().toEpochMilli());
    }

    private static boolean revoked(Sql sql, String family) {
        return sql.queryOne("SELECT 1 FROM refresh_revoked WHERE family = ?", rs -> 1, family).isPresent();
    }

    private static void tombstone(Sql sql, String family, long until) {
        if (until > 0) {
            sql.update("INSERT INTO refresh_revoked (family, until_at) VALUES (?, ?) "
                    + "ON CONFLICT(family) DO UPDATE SET until_at = MAX(until_at, excluded.until_at)",
                    family, until);
        }
    }

    private static void purge(Sql sql) {
        long now = System.currentTimeMillis();
        sql.update("DELETE FROM refresh_tokens WHERE expires_at <= ?", now);
        sql.update("DELETE FROM refresh_revoked WHERE until_at <= ?", now);
    }
}
```

Wire it in:

```java
Db db = Db.open("jdbc:sqlite:auth.db");
RefreshTokens refresh = RefreshTokens.of(jwt).store(new DbRefreshStore(db));
```

Points to keep when you adapt it:

- A used token stays in the table (with `used = 1`) until it expires, so reuse can be detected.
- Revoked families are remembered until the family's last token would have expired, so a stolen token cannot rejoin.
- `save` and `rotate` may throw `IllegalStateException` when you want to refuse new tokens (for example, a quota); `RefreshTokens` turns that into `503`.
- The `ON CONFLICT ... MAX(...)` syntax is SQLite's. On PostgreSQL use `GREATEST(...)`.

## Testing it

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.auth.JwtAuth;
import in.jolt.test.JoltTest;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AuthTest {
    private static final JwtAuth JWT = JwtAuth.hs256("test-secret-test-secret-test-secret");

    @Test
    void protectsApi() {
        App app = Jolt.create();
        app.use("/api", JWT.middleware());
        app.get("/api/me", (req, res) -> res.text((String) req.attr("user")));

        JoltTest t = JoltTest.of(app);
        t.get("/api/me").expect(401).header("WWW-Authenticate", "Bearer");
        String token = JWT.sign("alice", Map.of(), Duration.ofMinutes(5));
        t.get("/api/me").header("Authorization", "Bearer " + token).expect(200).body("alice");
    }
}
```

## See also

- [Security defaults](security.md)
- [Features and capabilities](features.md)
- [Database (jolt-db)](database.md)
- [Testing with JoltTest](testing.md)
