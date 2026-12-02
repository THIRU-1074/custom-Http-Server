# ADR 0030: Sub-100ms In-JVM Incremental Hot-Swap and Dev Control Plane

## Status
Accepted.

## Context
Constitution rule 6 requires an ADR to grow the public API. `Dev.run` restarts a child JVM process on every change, incurring full JVM cold-start latency and tearing down listening sockets on each edit. Coding agents and developers also need machine-readable compiler diagnostics, live route/contract inspection, and explicit reload triggers over HTTP without losing the last-known-good server on broken edits.

## Decision
- Add `Dev.hotSwap(HotSwapOptions)` and `HotSwapServer` (`AutoCloseable`) in `jolt-dev`, built strictly on JDK 21 (`ToolProvider.getSystemJavaCompiler()`, `URLClassLoader`, and `WatchService`) with zero new dependencies.
- Keep a persistent loopback-only proxy `Server` (`127.0.0.1`) serving `GET /_jolt/dev/status` and `POST /_jolt/dev/reload` while delegating all other requests to an atomically swapped `App` reference (returning 503 with `HotSwapStatus` if no valid app is loaded yet).
- Compile `.java` files under `sourceDir` into fresh per-attempt temp directories with `-proc:none` and `-parameters`, capturing `DevDiagnostic` entries. Load classes via a child-first `ReloadClassLoader` (delegating `java.*`, `javax.*`, `jdk.*`, `sun.*`, `com.sun.*`, `org.w3c.*`, `org.xml.*`, and `in.jolt.*` parent-first) and instantiate the target `App` via `app()`, `create()`, or a no-arg `Supplier<App>`.
- On `COMPILE_ERROR` or `LOAD_ERROR`, keep the previous `App` live, preserve its generation and routes, record `lastError` and `diagnostics`, and close/discard the failed loader. On `"OK"`, swap `activeApp`, bump `generation`, optionally write contracts via `Contracts.write(...)`, and atomically update an optional discovery file (`.jolt-dev.json`).
- Watch `sourceDir` recursively on a daemon thread, debouncing by `HotSwapOptions.debounce()` and reloading only when `.java` files change.

## Consequences
- `jolt-dev` remains dependency-free beyond `jolt-core` and JDK 21.
- Existing `Dev.run` / `Dev.start` process-restart workflows remain unchanged.
- Agents can discover the active dev port, trigger reloads, inspect structured compiler diagnostics, and consume fresh TypeScript/`llms.txt` contracts without restarting the JVM.
