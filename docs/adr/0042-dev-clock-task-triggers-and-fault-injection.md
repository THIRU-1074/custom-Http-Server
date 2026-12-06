# ADR 0042: DevClock, On-Demand Task Triggers, and Dev Fault Injection

## Status
Accepted.

## Context
Time-dependent flows (hold expiry, JWT expiry, rate-limit windows, scheduled jobs) and transient-failure handling are hard for a coding agent to exercise over HTTP in a single turn: it either waits on the wall clock or writes throwaway test harnesses. Constitution rule 6 requires an ADR for the new public API (#122).

## Decision
1. **`DevClock` in `jolt-core`** (JDK only): a thread-safe `java.time.Clock` that runs at a base clock's pace shifted by an atomic offset. `DevClock.system()` and `DevClock.of(Clock)` create one; `advance(Duration)`, `set(Instant)` and `reset()` move it; `offset()` reports the shift. `withZone` views share the offset. Passing `Clock.fixed(...)` as the base freezes time.
2. **Deterministic task triggers on `App`**: `App.taskNames()` returns the sorted names of `every`/`after` tasks, and `App.runTask(String)` runs one task body once on the calling thread, whether or not the app is listening. Unknown names throw `IllegalArgumentException`; a run already going (scheduled or manual) throws `IllegalStateException`; a task failure is counted in `jolt_task_failures_total` and rethrown. Manual runs count in `jolt_task_runs_total`.
3. **Opt-in loopback `HotSwapServer` endpoints (`jolt-dev`)**:
   - Every `/_jolt/dev/` route, including the existing status, reload, traces and MCP routes, returns 403 for a non-loopback `Origin` or `Host` header, which blocks browser cross-site requests and DNS rebinding. JSON-body POSTs require `Content-Type: application/json` (415 otherwise). Dev-plane errors are `application/problem+json`. Clock shifts beyond 1,000 years return 400.
   - `HotSwapOptions.enableClock()` exposes `GET/POST /_jolt/dev/clock` (`{"advance":"PT15M"}`, `{"set":"<instant>"}` or `{"reset":true}`) over the JVM-wide `Dev.clock()`. `in.jolt.*` classes load parent-first, so the same `DevClock` survives reloads; dev factories pass `Dev.clock()` into their wiring and production code passes `Clock.systemUTC()`.
   - `HotSwapOptions.enableTasks()` exposes `GET /_jolt/dev/tasks` and `POST /_jolt/dev/tasks/:name/run` against the active generation.
   - `HotSwapOptions.enableFaults()` exposes `POST/GET/DELETE /_jolt/dev/faults[/:id]`: one-shot or N-count (at most 1,000) latency (at most 30 s) or HTTP-status (400 to 599) injection on an exact or `/*`-prefix path and optional method. At most 32 faults are active (409 beyond that); each use is claimed atomically, and faulted requests still appear in `/_jolt/dev/traces`. Faults cannot target `/_jolt/dev/` paths, and unknown fields or malformed paths return 400.

## Consequences
- `jolt-core` stays dependency-free; `DevClock` is a normal `Clock`, so production wiring is unchanged.
- Every new dev endpoint is off by default and loopback-only, so none of them is reachable in a production deployment.
- Tasks run by hand share the scheduled run's single-flight guard, so a manual trigger cannot overlap a scheduled run.
