# ADR 0035: Request FlightRecorder, Route Metadata Propagation, and Reusable Lifecycle Hooks

## Status
Accepted.

## Context
Constitution rule 6 requires an ADR to grow the public API, rule 9 requires single-turn, bounded, secret-free diagnostics, and rule 10 requires bounded resources.

1. When a request failed in a capability guard, validator, or handler, middleware had no structured access to the matched route template (`RouteSpec`), owning `Feature` name, or required `Capability` name.
2. In-process test clients and `HotSwapServer` dev workflows need an in-memory, bounded trace buffer (`FlightRecorder`) that correlates `requestId`, `matchedRoute`, `feature`, `capability`, status, duration, and error class without recording headers, cookies, query strings, request bodies, or unredacted 5xx secrets.
3. `HotSwapServer` v2 dispatches requests directly through `App.dispatch(Request, Response)` without calling `App.listen(int)`, so `App` needs a reusable lifecycle hook runner to start and stop `onStart`, `onStop`, `lifecycle`, and scheduled task hooks cleanly without binding a socket.

## Decision
1. **Route metadata propagation (`Request`, `Router`, `App`)**:
   - Store `Bound(Handler, int specIndex)` entries in `Router`'s `RouteTrie` so matched routes resolve back to their `RouteSpec`.
   - Extend `Router.Mount` with an optional `feature` name (`Router.useFeature(prefix, router, feature)` used by `App.feature(...)`) and propagate the accumulated mount prefix and feature name down through `run`, `step`, `mount`, and `invoke`.
   - Record the resolved `RouteSpec` (with full mounted path and feature) on `Request` via package-private `matchedRoute(RouteSpec)` before invoking the bound handler so capability guards, validation errors, and error mappers retain route/feature/capability attribution.
2. **Request trace types (`RequestTrace`, `FlightRecorder`)**:
   - Add `public record RequestTrace(String requestId, Instant timestamp, String method, String path, String matchedRoute, String feature, String capability, int status, long durationMs, String outcome, String errorType, String errorMessage)`.
   - Add `public final class FlightRecorder` with `create()` (default capacity 200), `bounded(int capacity)`, `includeErrorMessages(boolean)`, `middleware()`, `record(RequestTrace)`, `recent(int)`, `failures()`, `serverErrors(int)`, `byRequestId(String)`, `filter(Predicate<RequestTrace>, int)`, `clear()`, `size()`, and `capacity()`.
   - Keep storage in a synchronized bounded ring buffer returning newest-first immutable snapshots, sanitizing control characters in `method`/`path`/`errorMessage` and capping text fields at 200 characters. Omit 5xx `Throwable` messages unless `includeErrorMessages(true)` is enabled, and never capture headers, cookies, query strings, or bodies.
3. **Reusable lifecycle runner (`Server`, `App`)**:
   - Extract package-private `Server.startHooks(List<Hook>)` and `Server.stopHooks(List<Hook>)` from `Server.start` / `Server.close` with identical rollback and reverse-order teardown semantics.
   - Add `public synchronized AutoCloseable App.startLifecycle()` so callers such as `HotSwapServer` v2 can start and tear down app lifecycle hooks without binding a server socket while preventing concurrent `listen()` calls until closed.

## Consequences
- `jolt-core` remains zero-dependency and `ApiSurfaceTest` invariants hold (no `ConnectionHandler` exposure on public types).
- Single-turn diagnostics and future dev-trace endpoints can inspect recent failures, 5xx errors, and per-request traces with bounded memory and no secret leakage.
- `App.startLifecycle()` enables deterministic resource startup and cleanup for embedded and hot-swapped `App` instances.
