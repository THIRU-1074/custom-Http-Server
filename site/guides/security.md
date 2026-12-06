# Security defaults

Jolt is closed by default and opens features one at a time. This page lists what is on without you doing anything, the middleware you add for browsers and public APIs, and the features that stay off until you ask for them. For logins and tokens see [Authentication](auth.md); for HTTPS and proxies see [TLS and proxies](tls-proxies.md).

## A hardened starting point

```java
import in.jolt.App;
import in.jolt.Cors;
import in.jolt.Csrf;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.RateLimit;
import in.jolt.RequestId;
import in.jolt.SecurityHeaders;
import java.time.Duration;

public class Main {
    public static void main(String[] args) {
        JoltConfig config = JoltConfig.fromEnv()          // JOLT_BIND_ADDRESS etc.
                .secureCookies(true)                      // Secure on default cookies
                .trustProxy("10.0.0.0/8");                // only if you run behind that proxy

        App app = Jolt.create(config);
        app.use(RequestId.middleware());
        app.use(SecurityHeaders.defaults()
                .csp("default-src 'self'")
                .hsts(Duration.ofDays(365), req -> req.scheme().equals("https")));
        app.use(Cors.allow("https://app.example"));
        app.use(Csrf.protect());
        app.use(RateLimit.perIp(100, Duration.ofMinutes(1)));

        app.get("/hello", (req, res) -> res.text("hi"));
        app.listen(8080).closeOnShutdown();
    }
}
```

Each piece is explained below. None of the middleware is installed implicitly.

## What is on by default

| Setting | Default | Notes |
| --- | --- | --- |
| Bind address | `127.0.0.1` | Loopback only. Use `bindAddress("0.0.0.0")` or `JOLT_BIND_ADDRESS` to accept other hosts. |
| Connections | `maxConnections` 1000 | Over the limit, new connections get `503`. Idle keep-alive connections are reclaimed first. |
| Request line | `maxRequestLineBytes` 8 KB | Longer gets `414`. |
| Headers | `maxHeaderBytes` 16 KB, `maxHeaderCount` 100 | Over the limit gets `431`. |
| Body | `maxBodyBytes` 1 MB | Over the limit gets `413`, and the body is not read. |
| Multipart | `maxParts` 10, `maxPartBytes` 1 MB | Over the limit gets `413`. |
| Read timeout | `readTimeout` 10 s | A slow request gets `408`. |
| Keep-alive | `keepAliveTimeout` 5 s, `maxRequestsPerConnection` 100 | |
| Static files | `maxStaticFileBytes` 10 MB | Larger files get `413`. |
| Streams | `streamTimeouts` idle 60 s, max 1 h | See [Streaming](streaming.md). |
| WebSocket frames | `wsLimits` 64 KB frame, 1 MB message | Larger closes with code 1009. |
| Cookies | `Path=/; HttpOnly; SameSite=Lax` | `Secure` is added when `secureCookies(true)`. |
| Errors | 500 with no details | Stack traces and messages of unexpected exceptions are never sent. |
| Proxy headers | ignored | Only honoured from peers in `trustProxy`. |

Raise limits only where a route needs it, for example by setting `maxBodyBytes` for an upload service, and keep the rest.

!!! warning "Binding to 0.0.0.0"
    Jolt refuses to listen on all interfaces unless you say so. In a container you must set it, otherwise the port is unreachable from outside. Do it deliberately and put a proxy or firewall in front. See [Deployment](deployment.md).

## Security headers

`SecurityHeaders.defaults()` adds `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, `Cross-Origin-Opener-Policy: same-origin` and `Cross-Origin-Resource-Policy: same-origin` to every reply, including error replies. Options return a copy:

```java
app.use(SecurityHeaders.defaults()
        .csp("default-src 'self'; img-src 'self' data:")
        .hsts(Duration.ofDays(365), req -> req.scheme().equals("https")));
```

HSTS (`max-age=...; includeSubDomains`) is sent only when your predicate says the request was HTTPS, so it never goes out over plain HTTP. Behind a proxy that terminates TLS, `req.scheme()` is `https` only if the proxy is trusted (see below).

## CORS

`Cors.allow(origin)` allows exactly one origin. A wildcard (`*`) or blank value throws `IllegalArgumentException`. A matching `Origin` gets `Access-Control-Allow-Origin`; a preflight (`OPTIONS` with `Access-Control-Request-Method`) is answered `204` with the allowed methods (`GET, POST, PUT, PATCH, DELETE`), headers (`Content-Type, Authorization`) and a 600 s max age. `Vary: Origin` is always added.

```java
app.use(Cors.allow("https://app.example"));
```

CORS only controls what browsers let a page read. It is not authentication, and it does not stop requests from non-browser clients.

## CSRF

`Csrf.protect()` guards `POST`, `PUT`, `PATCH` and `DELETE` requests that carry cookies. The request must prove it came from your site, checked in this order:

1. If `Sec-Fetch-Site` is present, it must be `same-origin`, `same-site` or `none`.
2. Otherwise `Origin` (or `Referer`) must match the request `Host`.

Anything else gets `403 CSRF check failed`. Safe methods pass. Requests without cookies are skipped (API clients using bearer tokens are not CSRF targets) unless you call `.strict()`.

For stronger protection add a double-submit token:

```java
app.use(Csrf.protect().token(secretBytes32));   // at least 32 bytes
```

With a token, the `csrf` cookie must equal the `X-CSRF-Token` header (or the `_csrf` form field), and only `same-origin` and `none` Fetch Metadata pass. Use `Csrf.token(req)` to render the value into a form. `token()` without a secret is weaker, because a sibling subdomain can set the cookie; prefer the signed form.

## Rate limiting

```java
app.use(RateLimit.perIp(100, Duration.ofMinutes(1)));
app.use("/login", RateLimit.perIp(5, Duration.ofMinutes(1)));
app.use(RateLimit.perKey(1000, Duration.ofHours(1), req -> req.header("X-Api-Key")));
```

Each key gets a fixed window. Past the limit the request throws `HttpException` 429 with `Retry-After`, so `onError` and problem+json apply. IPv6 clients are keyed by their `/64` prefix. At most 10000 keys are tracked (override with `perIp(max, window, maxTrackedAddresses)`); when full, the least recently used key is evicted. Counters are per process, not shared between instances.

`perIp` uses `req.remoteAddress()`. Behind a proxy that is the proxy's address unless you configure `trustProxy`, so every client would share one bucket.

## Trusted proxies

By default the server believes only the TCP peer. `JoltConfig.trustProxy(...)` takes IP addresses or CIDR blocks:

```java
JoltConfig config = JoltConfig.defaults().trustProxy("10.0.0.0/8", "::1", "fd00::/8");
```

Only when the peer matches do `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host` change `req.remoteAddress()`, `req.scheme()` and `req.host()`. The client address is the rightmost entry that is not itself trusted. An entry that is not an IP literal makes Jolt ignore the header and keep the peer address. An invalid entry in `trustProxy` throws `IllegalArgumentException`.

!!! warning
    Trust only the proxies you run. If you trust a range that clients can reach, any client can spoof its address and slip past rate limits.

## Cookies

`res.cookie(name, value)` sets `Path=/; HttpOnly; SameSite=Lax`, plus `Secure` when `JoltConfig.secureCookies(true)`. The three-argument form `res.cookie(name, value, attributes)` accepts only `Path`, `Domain`, `Max-Age`, `Expires`, `SameSite`, `Secure` and `HttpOnly`; anything else throws `IllegalArgumentException`, as do illegal characters in the name or value. Set `secureCookies(true)` in production, and `Sessions.signed(secret)` and `Csrf` cookies follow it.

## Other opt-in protections

| Middleware | Purpose |
| --- | --- |
| `Sessions.signed(secret)` | HMAC-signed (not encrypted) session cookie; secret of 32 bytes or more. |
| `Idempotency.keys()` | Run unsafe requests once per `Idempotency-Key`. |
| `Webhooks.hmacSha256(secret, header)` | Verify signed webhook bodies in constant time. |
| `Compress.gzip()` | Avoid compressing responses that mix secrets with user input (BREACH). |
| `Validate`, `Page` | Bounded, validated input (422 on bad input; page size capped at 100). |

## What is opt-in, and why

These features reveal structure or accept new kinds of traffic, so each needs an explicit call:

| Feature | Enable with | Why it is off |
| --- | --- | --- |
| Route listing and OpenAPI | `app.exposeRoutes()` (`/_jolt/routes`, `/_jolt/openapi.json`) | Shows your API surface. |
| Health and metrics | `app.exposeMetrics()` (`/_jolt/health`, `/_jolt/metrics`) | Metrics reveal traffic shape. Pass a guard: `exposeMetrics(guard)` protects `/_jolt/metrics`. |
| Agent route map | `app.exposeAgentMap()` (`/.well-known/llms.txt`) | Same as route listing; also accepts a guard. |
| MCP tools | `Mcp.expose(app, "/mcp", McpOptions.defaults().allowOrigins(...).auth(...))` | Only routes you tag with `.tool(...)` are exposed. Browser origins not listed get `403`. |
| Static files | `Static.serve(...)` | Nothing is served from disk unless you mount it. See [Static files](static-files.md). |
| CORS, CSRF, rate limits, headers | the middleware above | No hidden behaviour. |
| TLS | `JoltConfig.tls(...)` | Plain HTTP is the default; a proxy is the usual route. |
| Dev plane | `jolt-dev` | `/_jolt/dev/*` is loopback-only, opt-in, and rejects non-loopback `Origin` or `Host`. See [Hot swap and the dev plane](dev-plane.md). |

Guard the monitoring endpoints in production. A guard is any `Middleware`:

```java
app.exposeMetrics((req, res, next) -> {
    if (!"Bearer scrape-token".equals(req.header("Authorization"))) {
        throw new in.jolt.HttpException(401, "Unauthorized");
    }
    next.run();
});
```

Note that `/_jolt/health` is not covered by the guard, and its body never carries error details. Keep it, or restrict it at your proxy.

## Testing it

```java
import in.jolt.App;
import in.jolt.Csrf;
import in.jolt.Jolt;
import in.jolt.test.JoltTest;
import org.junit.jupiter.api.Test;

class SecurityTest {
    @Test
    void rejectsCrossSitePost() {
        App app = Jolt.create();
        app.use(Csrf.protect());
        app.post("/x", (req, res) -> res.text("ok"));

        JoltTest t = JoltTest.of(app);
        t.post("/x").header("Cookie", "sid=1").header("Sec-Fetch-Site", "cross-site").expect(403);
        t.post("/x").header("Cookie", "sid=1").header("Sec-Fetch-Site", "same-origin").expect(200);
    }
}
```

## See also

- [Authentication](auth.md)
- [TLS and proxies](tls-proxies.md)
- [Middleware](middleware.md)
- [Built-in endpoints](../reference/endpoints.md)
