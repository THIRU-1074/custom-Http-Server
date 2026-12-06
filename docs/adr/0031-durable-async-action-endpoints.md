# ADR 0031: Durable Resumable AsyncAction Endpoints

## Status
Accepted.

## Context
Long-running HTTP operations (report generation, multi-step imports, LLM workflows) need asynchronous execution, progress reporting over SSE, cooperative cancellation, idempotent submission, and crash/restart recovery without dragging external job queues or runtime dependencies into `jolt-core`.

## Decision
- Add `ActionStore` SPI in `jolt-core` with `StoredAction`, `StoredStep`, and an `ActionStore.inMemory()` implementation.
- Add `ActionContext` exposing `id()`, `owner()`, `isCancelled()`, `progress(stage, percent)`, and checkpointed `step(name, type, work)` that persists step outputs as JSON and replays cached results on resume without re-executing `work`.
- Add `AsyncActionOptions` for `store`, `maxRunning`, `maxRetained`, `ttl`, `owner`, `clock`, and `replayEvents`.
- Add `AsyncAction<I, O>` and `App.action(...)` overloads registering `GET <path>/:id/events`, `GET <path>/:id`, `DELETE <path>/:id`, and `POST <path>` (last so `.tool("...")` tags the action for MCP, OpenAPI, and Contracts), plus `resume(id)` and `resumePending()`.
- Add `DbActionStore` in `jolt-db` (with optional dependency on `jolt-core`) persisting actions and ordered steps via parameterized JDBC SQL.

## Consequences
- `jolt-core` remains zero-dependency on JDK 21 virtual threads and `Hub`.
- Actions can run in-memory by default or survive process restarts when backed by `DbActionStore`.
- Raw handler exceptions are logged via `System.Logger` and sanitized to `"Action failed"` in HTTP and SSE responses.
