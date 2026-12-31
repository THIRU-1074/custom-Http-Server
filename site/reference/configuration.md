# Configuration

Every public setting of `JoltConfig` (jolt-core), plus the option objects of `jolt-dev`, `jolt-mcp` and `AsyncAction`. Defaults and ranges come from the 0.7.0 sources.

`JoltConfig` is an immutable record. Start from `JoltConfig.defaults()` and chain the fluent methods; each returns a modified copy. Pass the result to `Jolt.create(config)`.

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import java.time.Duration;

public class Main {
    public static void main(String[] args) {
        JoltConfig config = JoltConfig.fromEnv()
                .maxBodyBytes(2 * 1024 * 1024)
                .readTimeout(Duration.ofSeconds(15))
                .problemJson(true);
        App app = Jolt.create(config);
        app.get("/ping", (req, res) -> res.text("pong"));
        app.listen(8080);
    }
}
```

!!! note
    Only the methods marked "validated" below check their argument. The other setters store what you pass, so a zero or negative value is your mistake, not an exception. Use positive values.

## Factories

| Method | Returns | Behaviour |
|---|---|---|
| `JoltConfig.defaults()` | `JoltConfig` | Every default in the tables below. |
| `JoltConfig.fromEnv()` | `JoltConfig` | `defaults()` overridden by environment variables, see [Environment variables](#environment-variables). Throws `IllegalArgumentException` naming the variable if a value is invalid. |

## Network and binding

| Method | Parameters | Default | Valid range / exceptions | What it does | Guide |
|---|---|---|---|---|---|
| `bindAddress` | `String` | `"127.0.0.1"` | Not validated. Resolved with `InetAddress.getByName` when the server starts. | Local address to bind. Loopback by default; pass `"0.0.0.0"` to accept connections from other hosts. | [Deployment](../guides/deployment.md) |
| `maxConnections` | `int` | `1000` | Not validated. | Concurrent connection limit. At the limit the longest-idle keep-alive connection is closed to admit a new one; a new connection gets `503` only when every connection has a request in flight. | [Deployment](../guides/deployment.md) |
| `maxRequestsPerConnection` | `int` | `100` | Not validated. | Requests served on one keep-alive connection before Jolt closes it. | [Deployment](../guides/deployment.md) |
| `trustProxy` | `String...` (IP addresses or CIDR blocks) | none (empty list) | Validated: `IllegalArgumentException` if an entry is not an IP literal or CIDR block. | Peers whose `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host` headers are honoured. | [TLS and proxies](../guides/tls-proxies.md) |

## Request limits

| Method | Parameters | Default | Valid range / exceptions | What it does | Guide |
|---|---|---|---|---|---|
| `maxRequestLineBytes` | `int` | `8192` (8 KB) | Not validated. | Longest request line. Over it: `414`. | [Security defaults](../guides/security.md) |
| `maxHeaderBytes` | `int` | `16384` (16 KB) | Not validated. | Largest header block. Over it: `431`. Also caps the header block of each multipart part. | [Security defaults](../guides/security.md) |
| `maxHeaderCount` | `int` | `100` | Not validated. | Most header lines per request (and most trailer lines on a chunked body). Over it: `431`. | [Security defaults](../guides/security.md) |
| `maxBodyBytes` | `int` | `1048576` (1 MB) | Not validated. | Largest request body, for `Content-Length` and chunked bodies alike. Over it: `413`. Also caps a whole multipart body. | [Requests and responses](../guides/requests-responses.md) |
| `maxPartBytes` | `int` | `1048576` (1 MB) | Validated: `IllegalArgumentException` if not positive. | Largest accepted multipart part. Larger parts get `413`. | [Requests and responses](../guides/requests-responses.md) |
| `maxParts` | `int` | `10` | Validated: `IllegalArgumentException` if not positive. | Most parts in one multipart body. More get `413`. | [Requests and responses](../guides/requests-responses.md) |
| `maxStaticFileBytes` | `long` | `10485760` (10 MB) | Not validated. | Largest file `Response.sendFile` and static serving will send. Larger files get `413`. | [Static files and SPAs](../guides/static-files.md) |

## Timeouts

| Method | Parameters | Default | Valid range / exceptions | What it does | Guide |
|---|---|---|---|---|---|
| `readTimeout` | `Duration` | 10 seconds | Not validated. Must convert to a positive whole number of milliseconds that fits in an `int`. | Socket read timeout while a request is being read, and during the TLS handshake. Expiry answers `408`. | [Security defaults](../guides/security.md) |
| `keepAliveTimeout` | `Duration` | 5 seconds | Not validated. Same conversion rule as `readTimeout`. | How long an idle keep-alive connection waits for its next request before it is closed. | [Deployment](../guides/deployment.md) |
| `streamTimeouts` | `Duration idle, Duration max` | 60 seconds, 1 hour | Validated: `NullPointerException` if either is null; `IllegalArgumentException` if `idle` is zero or negative, or `max` is negative. | A streamed response with no write for `idle` is closed. A WebSocket is pinged after `idle` without a frame and dropped after twice that. A connection older than `max` is closed; `Duration.ZERO` means no cap on total age (idle timeouts still apply). | [Streaming, SSE and WebSockets](../guides/streaming.md) |

## WebSockets

| Method | Parameters | Default | Valid range / exceptions | What it does | Guide |
|---|---|---|---|---|---|
| `wsLimits` | `int maxFrameBytes, int maxMessageBytes` | 64 KB (`65536`), 1 MB (`1048576`) | Validated: `IllegalArgumentException` if either is not positive. | Largest WebSocket frame, and largest message (fragments added up). Larger ones close the connection with code `1009`. | [Streaming, SSE and WebSockets](../guides/streaming.md) |

## TLS

| Method | Parameters | Default | Valid range / exceptions | What it does | Guide |
|---|---|---|---|---|---|
| `tls` | `SSLContext` | `null` (plain HTTP) | Not validated. | Serves HTTPS with the context: TLS 1.2 and 1.3, forward-secret AEAD cipher suites only. A reverse proxy is still the usual production route. | [TLS and proxies](../guides/tls-proxies.md) |
| `tls` | `Path keystore, char[] password` | `null` (plain HTTP) | Validated: `IllegalArgumentException` if the keystore cannot be loaded with that password. | Serves HTTPS with the key and certificate chain from a PKCS12 keystore. | [TLS and proxies](../guides/tls-proxies.md) |
| `http2` | `boolean` | `false` | Not validated. | Serves HTTP/2: ALPN `h2` with `tls`, prior-knowledge h2c on cleartext. WebSocket stays on HTTP/1.1. | [TLS and proxies](../guides/tls-proxies.md) |

When TLS is on and the connection limit is reached, an over-limit socket is closed without an HTTP answer (answering would force a handshake on the acceptor thread).

## Cookies

| Method | Parameters | Default | Valid range / exceptions | What it does | Guide |
|---|---|---|---|---|---|
| `secureCookies` | `boolean` | `false` | None. | Adds `Secure` to the cookies `Response.cookie(name, value)` sets (default attributes `Path=/; HttpOnly; SameSite=Lax`) and to session cookies. Turn it on when you serve over HTTPS. | [Security defaults](../guides/security.md) |

## JSON

| Method | Parameters | Default | Valid range / exceptions | What it does | Guide |
|---|---|---|---|---|---|
| `jsonMapper` | `JsonMapper` | The built-in mapper (no dependencies) | Not validated. | Replaces the mapper used for every JSON request body, response body, problem document and `JoltTest` call. Implement `byte[] write(Object)` and `<T> T read(byte[], Class<T>)`; `read` throws `IllegalArgumentException` for invalid input. | [Requests and responses](../guides/requests-responses.md) |

## Errors

| Method | Parameters | Default | Valid range / exceptions | What it does | Guide |
|---|---|---|---|---|---|
| `problemJson` | `boolean` | `false` | None. | Answers every error of status 400 or above as `application/problem+json` (RFC 9457) instead of plain text. See [Error format](errors.md). | [Validation and errors](../guides/errors.md) |

## Environment variables

`JoltConfig.fromEnv()` reads exactly these variables. A blank value counts as unset; values are stripped of surrounding whitespace.

| Variable | Overrides | Accepts | Notes |
|---|---|---|---|
| `JOLT_BIND_ADDRESS` | `bindAddress` | Any non-blank string | Preferred name. |
| `BIND_ADDRESS` | `bindAddress` | Any non-blank string | Deprecated. Read only when `JOLT_BIND_ADDRESS` is unset, and logs a `WARNING`: "BIND_ADDRESS is deprecated, use JOLT_BIND_ADDRESS". |
| `JOLT_MAX_BODY_BYTES` | `maxBodyBytes` | Positive integer | Anything else throws `IllegalArgumentException`: "JOLT_MAX_BODY_BYTES must be a positive integer, got: ...". |
| `JOLT_MAX_CONNECTIONS` | `maxConnections` | Positive integer | Anything else throws `IllegalArgumentException`: "JOLT_MAX_CONNECTIONS must be a positive integer, got: ...". |

Nothing else in `JoltConfig` is read from the environment. For application settings (database URL, secrets, profiles) use the separate `Config` class, which reads environment variables and `application.properties`.

## HotSwapOptions (jolt-dev)

`in.jolt.dev.HotSwapOptions` configures `HotSwapServer` and `Dev.hotSwap(options)`. Create it with `HotSwapOptions.of(factoryClass, sourceDir)`, then chain. See [Hot swap and the dev plane](../guides/dev-plane.md) and [Built-in endpoints](endpoints.md#dev-plane-endpoints).

| Method | Default | Valid range / exceptions | What it does |
|---|---|---|---|
| `of(String factoryClass, Path sourceDir)` | required | `IllegalArgumentException` if `factoryClass` is blank; `NullPointerException` if `sourceDir` is null. | Class that provides the app (a `public static App` or `HotSwapTarget` method `app()` or `create()`, or a public no-argument `Supplier` of either) and the directory compiled from. |
| `port(int)` | `0` (free port) | `IllegalArgumentException` unless 0..65535. | Loopback port of the dev server. |
| `classpath(String)` | `null` (current JVM classpath) | None. | Compiler classpath override. |
| `discoveryFile(Path)` | `null` (off) | None. | JSON file, updated atomically, with port, pid and endpoint URLs. |
| `emitContracts(Path tsClient, Path llmsTxt)` | `null`, `null` (off) | None. | Where to write the TypeScript client and `llms.txt` after each successful reload. |
| `debounce(Duration)` | 150 ms | `NullPointerException` if null; `IllegalArgumentException` if zero or negative. | File-watcher debounce window. |
| `resourceDir(Path)` | `null` | None. | Directory of resources whose changes are watched and trigger a reload (the loaded app sees them through its class loader). |
| `enableMcp()` / `enableMcp(boolean)` | `false` | None. | Enables `POST /_jolt/dev/mcp`. |
| `traceCapacity(int)` | `200` | `IllegalArgumentException` if less than 1. | Size of the trace ring buffer behind `GET /_jolt/dev/traces`. |
| `stateDatabase(String jdbcUrl)` | `null` (off) | `IllegalArgumentException` unless a `jdbc:sqlite:` URL of a file database (not `:memory:`, not `mode=memory`). Needs `jolt-db` on the classpath, else startup fails with `IllegalStateException`. | Enables `/_jolt/dev/state*`. |
| `enableClock()` | off | None. | Enables `/_jolt/dev/clock`. |
| `enableTasks()` | off | None. | Enables `/_jolt/dev/tasks*`. |
| `enableFaults()` | off | None. | Enables `/_jolt/dev/faults*`. |
| `capture(int capacity)` | `0` (off) | `IllegalArgumentException` unless 1..1000. | Keeps the newest `capacity` redacted exchanges, enables `GET /_jolt/dev/traces/:id/test`, and gives proxied requests an `X-Request-Id`. |

## McpOptions (jolt-mcp)

`in.jolt.mcp.McpOptions`, passed to `Mcp.expose(app, path, options)`. Start from `McpOptions.defaults()`. See [MCP tools](../guides/mcp.md).

| Method | Default | What it does |
|---|---|---|
| `defaults()` | no allowed origins, no auth, name `"jolt"`, resources off | Starting point. |
| `allowOrigins(String...)` | empty set | `Origin` values accepted. A request with an `Origin` header not in the set gets `403`; a request without `Origin` always passes. |
| `auth(Middleware)` | `null` | Middleware run before the endpoint. |
| `name(String)` | `"jolt"` | Server name reported in `initialize`. |
| `exposeResources()` / `exposeResources(boolean)` | `false` | Enables `resources/list` and `resources/read` for `jolt://llms.txt`, `jolt://openapi.json` and `jolt://routes`. |

## AsyncActionOptions

`in.jolt.AsyncActionOptions`, passed to `AsyncAction.create(...)`. Start from `AsyncActionOptions.defaults()`. See [Async actions](../guides/async-actions.md).

| Method | Default | Valid range / exceptions | What it does |
|---|---|---|---|
| `store(ActionStore)` | in-memory store (`ActionStore.inMemory()`) | `NullPointerException` if null. | Where actions and step checkpoints live. Use a durable store such as `DbActionStore` (jolt-db) to survive restarts. |
| `maxRunning(int)` | `64` | `IllegalArgumentException` unless positive. | Most actions running at once. Beyond it a `POST` gets `503` with `Retry-After: 1`. |
| `maxRetained(int)` | `1000` | `IllegalArgumentException` unless positive. | Most stored actions kept; older ones are pruned. |
| `ttl(Duration)` | 15 minutes | `IllegalArgumentException` if null, zero or negative. | How long a stored action is kept. |
| `owner(Function<Request, String>)` | `null` (no owner check) | None. | Derives the owner of a request. When set, a `null` owner answers `401` and an action is visible only to its owner (others get `404`). |
| `clock(Clock)` | `Clock.systemUTC()` | `NullPointerException` if null. | Clock for timestamps and pruning; replace in tests. |
| `replayEvents(int)` | `64` | `IllegalArgumentException` if negative. | Number of events kept for replay to a late or reconnecting SSE subscriber; `0` disables replay. |

## See also

- [Built-in endpoints](endpoints.md)
- [Error format](errors.md)
- [Security defaults](../guides/security.md)
- [Deployment](../guides/deployment.md)
