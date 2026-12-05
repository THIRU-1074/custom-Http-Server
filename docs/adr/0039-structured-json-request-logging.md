# ADR 0039: Structured JSON Request Logging (`Logger.json()`)

## Status
Accepted.

## Context
Constitution rule 6 requires an ADR to grow the public API, rule 1 requires zero runtime dependencies in `jolt-core`, and rule 9 requires secret-free diagnostics.

`Logger.requests()` emits human-readable single-line text (`METHOD /path STATUS NNms [id=...]`), which requires custom regex parsing in log aggregators and omits matched route templates, vertical feature slice names, UTC timestamps, and 5xx error types (#117). Applications running behind structured log pipelines need opt-in NDJSON request logging built strictly on Jolt's internal JSON serializer without adding dependencies or leaking request secrets.

## Decision
- Add `public static Middleware json()` on `in.jolt.Logger`, delegating to package-private `json(System.getLogger("in.jolt.requests"))` and `json(System.Logger log, Clock clock)` (defaulting to `Clock.systemUTC()`).
- Emit one compact JSON line (NDJSON) at `System.Logger.Level.INFO` per request in `finally` using `in.jolt.internal.json.Json.write` over a deterministic `LinkedHashMap<String, Object>` with the following fields:
  - `ts`: ISO-8601 UTC timestamp captured from `clock.instant()` at request entry (`ts.toString()`).
  - `method`: control-sanitized HTTP method (`req.method()`).
  - `path`: control-sanitized request path (`req.path()`, without query string).
  - `route`: control-sanitized `req.matchedRoute().path()`, omitted when no route matched or `path()` is `null`.
  - `feature`: control-sanitized `req.matchedRoute().feature()`, omitted when not inside a `Feature` or `feature()` is `null`.
  - `status`: resolved HTTP status code (`res.statusCode()` on normal return, or mapped/exception status on throw).
  - `durationMs`: non-negative elapsed milliseconds (`Math.max(0L, (System.nanoTime() - start) / 1_000_000L)`).
  - `requestId`: control-sanitized `req.id()`, omitted when `RequestId.middleware()` is not active.
  - `errorType`: control-sanitized exception class name (`getSimpleName()`, falling back to `getName()` for anonymous classes), included when `status >= 500` on `HttpException` or when `mapped == null || status >= 500` on any other `Throwable`, and omitted otherwise.
- Resolve thrown `HttpException` and `Throwable` instances through `App.mapError(t, req)` (safely guarded so mapper errors fall back to `HttpException.status()` or `500`) so logged `status` and `errorType` match the response sent to the client, while still rethrowing the original exception.
- Security guarantees:
  - Query strings, request/response headers, cookies, and bodies are never read or logged.
  - All logged string values pass through `Logger.clean(...)`, replacing Unicode control, format, unassigned, line/paragraph separator, and surrogate code points with `?` before JSON serialization so untrusted inputs cannot forge fields or break single-line NDJSON framing.

## Consequences
- `jolt-core` stays dependency-free by reusing `in.jolt.internal.json.Json.write`.
- Applications can adopt structured JSON request logs via `app.use(Logger.json())` with zero per-request overhead when not installed.
- `Logger.requests()` remains unchanged for plain-text local development logs.
