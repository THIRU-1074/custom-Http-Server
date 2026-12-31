# Middleware

Middleware is code that runs around your handlers: logging, authentication, rate limiting, headers. Each middleware gets the request, the response and a `next` step. It does some work, calls `next.run()` to continue the chain, and may do more work after the rest has finished.

```java
import in.jolt.App;
import in.jolt.Jolt;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create();

        app.use((req, res, next) -> {
            long start = System.nanoTime();
            try {
                next.run();
            } finally {
                long ms = (System.nanoTime() - start) / 1_000_000;
                res.header("X-Response-Time", ms + "ms");
            }
        });

        app.get("/hello", (req, res) -> res.text("hi"));
        app.listen(8080);
    }
}
```

## The signature

```java
@FunctionalInterface
public interface Middleware {
    void handle(Request req, Response res, Next next) throws Exception;

    interface Next {
        void run() throws Exception;
    }
}
```

A lambda `(req, res, next) -> { ... }` is a `Middleware`. It may throw any exception. Three things it can do:

- Call `next.run()` to pass control on. Code after the call runs once the rest of the chain, including the route handler, has finished.
- Respond without calling `next.run()`. The chain stops and later middleware and the handler never run (short-circuit).
- Throw. The exception is mapped to an error response like any other (see [Validation and errors](errors.md)).

## Registering and ordering

```java
app.use(mw);                  // every request
app.use("/api", mw);          // requests at or under /api
app.get("/x", mw, handler);   // one route (up to two middleware, then the handler)
```

Rules to remember:

- Middleware runs in registration order, outermost first. The first one you register wraps all the others.
- Middleware runs for every matching request, even for routes registered earlier in the file. Order among middleware matters; order relative to routes does not.
- Middleware also runs for unmatched paths (404) and wrong methods (405), so a logger sees them.
- A prefix matches the path itself and anything beneath it: `/api` matches `/api` and `/api/users`, but not `/apiary`.
- A router mounted with `app.use("/api", router)` has its own middleware, registered with `router.use(...)`; it runs only for that router's routes, after the app-level middleware.

Because a short-circuiting middleware skips everything registered after it, put the ones that must always run (request id, logging, security headers) first:

```java
app.use(RequestId.middleware());
app.use(Logger.json());
app.use(SecurityHeaders.defaults());
app.use("/admin", requireKey);   // may short-circuit with 401; the three above already ran
```

For route-level middleware, combine several with `then`: `auth.then(audit).then(limit)`.

## Path-scoped middleware and your own checks

A simple API key check scoped to `/admin`:

```java
Middleware requireKey = (req, res, next) -> {
    if (!"secret".equals(req.header("X-Api-Key"))) {
        res.status(401).text("API key required");
        return;                                   // short-circuit: no next.run()
    }
    req.attr("caller", "service-a");              // hand a value to handlers
    next.run();
};

app.use("/admin", requireKey);
app.get("/admin/ping", (req, res) -> res.text("pong " + req.attr("caller")));
```

!!! warning
    Compare secrets in constant time and load them from configuration, not from source code. For real authentication use [`jolt-auth`](auth.md).

You can also throw instead of writing the response yourself, so `onError` mappers and problem+json apply:

```java
if (req.header("X-Api-Key") == null) {
    throw new HttpException(401, "API key required");
}
```

## Error behaviour in middleware

- An exception thrown by a handler or by middleware travels up through the middleware that already called `next.run()`. Code after `next.run()` is skipped unless it is in a `finally` block, so use `try`/`finally` for timing and cleanup.
- At the top of the chain the exception becomes an error response: an `HttpException` keeps its status, a mapped exception gets its mapper's reply, anything else becomes a plain `500 Internal Server Error` without details.
- Headers that middleware set on the response (a request id, security headers, CORS headers, `Set-Cookie`) are kept on the error response. Only `Content-Type`, `Content-Length` and `Transfer-Encoding` are replaced.
- Middleware can inspect the outcome after `next.run()` returns normally: `res.statusCode()` is the status the handler set.

## Built-in middleware

Everything below is opt-in. Nothing runs unless you call `app.use(...)`.

| Middleware | What it does |
|---|---|
| `RequestId.middleware()` | Sets `req.id()` and echoes it as `X-Request-Id`. Keeps an incoming id matching `[A-Za-z0-9._-]{1,64}`; otherwise generates a random 16-hex id. Ids appear in problem+json bodies and logs. |
| `Logger.requests()` | One INFO line per request, `GET /path 200 3ms id=...`, to the `in.jolt.requests` logger. No query string, headers, cookies or bodies. |
| `Logger.json()` | One JSON line per request (`ts`, `method`, `path`, `route`, `feature`, `status`, `durationMs`, `requestId`, `errorType`). Same privacy rules. |
| `Cors.allow(origin)` | CORS for one exact origin (a wildcard is refused). Matching requests get `Access-Control-Allow-Origin`; preflights are answered `204`. Adds `Vary: Origin`. |
| `Csrf.protect()` | Rejects cross-site `POST`, `PUT`, `PATCH` and `DELETE` requests that carry cookies with `403`. `.token()` adds a signed double-submit token; `.strict()` also checks cookieless requests. |
| `SecurityHeaders.defaults()` | `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, `Cross-Origin-Opener-Policy` and `Cross-Origin-Resource-Policy: same-origin`. `.csp(policy)` and `.hsts(maxAge, isHttps)` add more. |
| `RateLimit.perIp(max, window)` | Fixed-window limit per client address; over the limit gives `429` with `Retry-After`. `RateLimit.perKey(max, window, req -> key)` buckets by your own key. |
| `Compress.gzip()` | Gzips bodies of at least 1024 bytes (`gzip(minBytes)` to change) for clients that accept it, static files included. Sets `Vary: Accept-Encoding`. Skips media, fonts, archives and partial responses. |
| `Idempotency.keys()` | Makes `POST`, `PUT` and `PATCH` retry-safe with an `Idempotency-Key` header: a repeated key replays the stored response. Run it after authentication. |
| `Sessions.signed(secret)` | Signed (not encrypted) cookie sessions, read with `Sessions.of(req)`. |
| `Webhooks.hmacSha256(secret, header)` | Verifies an HMAC-SHA256 signature of the raw body, else `401`. |
| `Static.serve(...)` / `Static.classpath(...)` | Serves files; see [Static files and SPAs](static-files.md). |

`jolt-auth` adds `jwt.middleware()`, `BasicAuth.require(...)` and `Auth.requireRole(...)`; see [Authentication](auth.md).

```java
app.use(RequestId.middleware());
app.use(Logger.json());
app.use(SecurityHeaders.defaults().csp("default-src 'self'"));
app.use(Cors.allow("https://app.example.com"));
app.use(RateLimit.perIp(100, Duration.ofMinutes(1)));
app.use(Compress.gzip());
```

!!! note
    `RateLimit.perIp` keys on `req.remoteAddress()`. Behind a proxy, set `JoltConfig.trustProxy(...)` first or every client shares the proxy's address, or use `perKey`. `Compress.gzip()` is subject to BREACH: do not compress pages that mix secrets (such as CSRF tokens) with attacker-controlled text.

Rejections from `RateLimit`, `Idempotency` and the `jolt-auth` middleware are thrown as `HttpException`, so [`onError` mappers and problem+json](errors.md) apply to them.

See [Security defaults](security.md) for guidance on combining these, and [Observability](observability.md) for logging.

## Testing it

`JoltTest` runs the full chain, so middleware is tested through the app:

```java
import static org.junit.jupiter.api.Assertions.assertNotNull;

import in.jolt.test.JoltTest;
import org.junit.jupiter.api.Test;

class MiddlewareTest {

    private final JoltTest http = JoltTest.of(Main.create());

    @Test
    void adminNeedsAKey() {
        http.get("/admin/ping").expect(401);
        http.get("/admin/ping").header("X-Api-Key", "secret").expect(200).body("pong service-a");
    }

    @Test
    void timingHeaderIsSetEvenOn404() {
        var result = http.get("/missing").expect(404);   // middleware runs for 404 too
        assertNotNull(result.header("X-Response-Time"));
    }
}
```

## See also

- [Routing](routing.md)
- [Validation and errors](errors.md)
- [Security defaults](security.md)
- [Authentication](auth.md)
