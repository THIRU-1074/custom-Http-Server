# ADR 0044: Core Lifecycle Draining, Hub Ergonomics, Health Snapshots, and Raw Query Access

## Status
Accepted.

## Context
Constitution rule 6 requires an ADR to grow the public API. Four core ergonomics gaps emerged in real applications and SSE/WebSocket deployments:

1. **Pre-drain shutdown hooks (#82)**: `App.onStop` runs only after `executor.awaitTermination(5s)`. Long-lived SSE streams or `Hub` connections kept handler threads open until the 5-second grace period expired and `executor.shutdownNow()` interrupted them, delaying clean restarts.
2. **Pub/sub `Hub` lifecycle and SSE ergonomics (#83)**: `Hub` could not end a topic's streams, did not return the id it assigned to a published event, bounded replay retention by age (replay TTL), and SSE initial-event / named-event delivery options.
3. **Programmatic health snapshots (#84)**: `App.health(...)` checks could only be evaluated over HTTP at `/_jolt/health` when `exposeMetrics()` was enabled, leaving internal monitors, startup probes, and custom endpoints without an in-process health report API.
4. **Public raw query string access (#87)**: `Request.rawQuery()` was package-private, forcing handlers and middleware needing the exact unparsed query string (preserving percent-encoding, `+`, ordering, and duplicate keys, e.g. for HMAC verification or proxying) to reconstruct it lossily from `query()`.

## Decision
1. **Draining lifecycle hooks (#82)**:
   - Extend `Server.Hook` to `record Hook(Runnable start, Runnable draining, Runnable stop)` with a two-argument convenience constructor `Hook(Runnable start, Runnable stop)`.
   - Add `public App onDraining(Runnable hook)` on `App` and `public FeatureContext onDraining(Runnable hook)` on `FeatureContext`. Registration requires a non-null hook before `listen()` (else `IllegalStateException`).
   - In `Server.shutdown()`, run all non-null `onDraining` hooks in reverse registration order after closing the server socket, joining the acceptor, closing the keep-alive poller, and closing idle connections, and before `executor.shutdown()` / `awaitTermination`. Any `Throwable` from `onDraining` is caught and logged at `WARNING` without blocking executor shutdown or `onStop` hooks; the first `Error` from `onDraining` (else from `onStop`) is rethrown by `Server.close()`.
   - In `Server.stopHooks(List<Hook>)` (used by `App.startLifecycle()`), run `onDraining` hooks before `onStop` hooks; failed `onStart` rollback runs `onStop` hooks only.
2. **`Hub` lifecycle, custom IDs, replay TTL, and SSE events (#83)**:
   - `close(topic)` and `closeAll()` end every subscription on a topic (or on all topics) and return how many were closed.
   - `publishWithId(topic, message)` returns `Published(id, delivered)` with the event id it assigned.
   - Idle replay topics expire after a replay TTL (`DEFAULT_REPLAY_TTL`, 5 minutes, configurable on `Hub.create`).
   - `sse(topic, req, res, ...)` can send an initial event and named events through `SseEvent(name, data)`.
3. **Programmatic health snapshots (#84)**:
   - Add `public record HealthReport(boolean up, Map<String, Boolean> checks)` in `in.jolt` with an unmodifiable defensive copy of `checks`, `status()` (`"UP"` or `"DOWN"`), and `toMap()` returning `{"status":"UP"}` when empty or `{"status":..., "checks":{...}}` matching `/_jolt/health`.
   - Extend `in.jolt.internal.http.Health.Report` to include `Map<String, Boolean> checks` alongside `up` and `body`, sharing one execution path between `/_jolt/health` and `public HealthReport App.healthReport()`.
   - `App.healthReport()` works whether or not `exposeMetrics()` has been called.
4. **Raw query access (#87)**:
   - Change `Request.rawQuery()` from package-private to `public String rawQuery()`, returning the raw query string without the leading `?`, or `""` when absent.

## Consequences
- `jolt-core` remains zero-dependency (JDK 21 only).
- Applications holding open `Hub` or SSE streams can register `onDraining(...)` to close streams cleanly and allow `Server.close()` to complete immediately without waiting out the 5-second grace timeout.
- `App.healthReport()` and `Request.rawQuery()` expose existing internal capabilities with minimal surface growth and zero overhead on the hot request path.
