# Jolt 0.6.0 release notes

Agentic server development, debugging, maintenance and governance (roadmap #120, Waves 0 to 4; ADRs 0033 to 0044). `jolt-core` still has zero runtime dependencies, and CI now enforces that.

## Wave 0: constitution, guidelines and CI (#108, #109; ADR 0033)
- `CONSTITUTION.md` adds Rules 8 to 11: machine-verifiable contracts over prose; single-turn, bounded, secret-free diagnostics; deterministic concurrency and bounded resources; zero drift across code, `llms*.txt` copies, archetype, reference apps and CI. `AGENTS.md`, `docs/PRINCIPLES.md`, `CONTRIBUTING.md` and the PR template follow, and `docs/AI_PLAYBOOK.md` is new.
- Three agent sheets, each under a character budget enforced by tests: `llms.txt` (8,000 or fewer), `llms-extras.txt` (12,000 or fewer) and a new `llms-agent.txt` (8,000 or fewer, covering capabilities, features, contracts, actions, plan/apply, hot-swap, JWT capabilities and MCP). The root sheets must match their `META-INF` copies byte for byte.
- The boilerplate guard counts non-whitespace characters instead of tokens, so it no longer needs `tiktoken`.
- `scripts/jolt-check.py` runs lint, the token guard, the check that `jolt-core` has no runtime dependencies, `mvn verify`, a release-packaging check and an archetype smoke test. CI runs on Ubuntu and Windows.

## Wave 1: correctness and diagnostics
- #110 `AsyncAction`: a run is removed from the active set before its future completes, which fixes a race at the terminal state. A deterministic test pins the ordering. Two related windows are also fixed: `resume()` right after a failure waits for the finishing run instead of returning false, and a `DELETE` that races a finishing run no longer releases waiters before the terminal event is published.
- #111 `jolt-mcp`: tool exceptions go through `app.mapError()` and `problemJson`, so they return the mapped status, keep per-field validation errors, and return a generic 500 without internal details.
- #81 Mapped 4xx domain exceptions are no longer logged at `WARNING` with stack traces. Mapped statuses of 500 and above are logged at `WARNING` with the stack trace; mapped 4xx are logged at `DEBUG` with the exception class, status and route, but no trace or message.
- #85 `Idempotency` refusals respect `problemJson` and `onError`, and a replayed response no longer carries a stale `X-Request-Id`.
- #112 `JoltTest` (ADR 0034): `.bearer()`, `.idempotencyKey()`, `.dryRun()`, `.confirmToken()`, `problemError(field[, fragment])`. Status and `jsonEquals` failures now include `requestId` and a bounded body excerpt; binary bodies are shown as `<binary N bytes>`.

## Wave 2: maintenance, observability and contract safety
- #113 `FlightRecorder` and `RequestTrace` (ADR 0035): a bounded in-memory ring buffer of request traces with route, feature and capability attribution. It never captures headers, cookies, query strings or bodies. `App.startLifecycle()` runs lifecycle hooks without binding a socket.
- #114 `jolt-mcp` (ADR 0036): typed `body` input schemas, `outputSchema` and `structuredContent`; tool annotations (`readOnlyHint`, `destructiveHint`, `idempotentHint`); opt-in resources (`McpOptions.exposeResources()`) for `jolt://llms.txt`, `jolt://openapi.json` and `jolt://routes`; and a loopback-only dev MCP bridge at `/_jolt/dev/mcp`.
- #115 `HotSwapServer` v2 (ADR 0037): app lifecycle and generation-owned `AutoCloseable` resources (`HotSwapTarget`) carry across swaps; `resourceDir` changes are watched; `.java` sources compile incrementally, falling back to a clean full compile. The incremental set includes every source that refers to a changed type, directly or through other sources, so a signature change shows up as a `COMPILE_ERROR` at the caller's file and line instead of a `LinkageError` or a reported `OK` followed by 500s.
- #116 Contract drift and route audit (ADR 0038): `Contracts.verify(...)` and `verifyOpenApi(...)` fail with a line-numbered diff; OpenAPI gains `x-jolt-feature` and `x-jolt-previewable`. `RouteAudit.of(app)` checks that mutating routes have a capability and that routes have typed contracts, feature ownership and `problemJson`.

## Wave 3: production operations and scaffolding
- #117 `Logger.json()` (ADR 0039): one NDJSON line per request (`ts`, `method`, `path`, `route`, `feature`, `status`, `durationMs`, `requestId`, `errorType`). Status matches what the client received. Control characters are sanitized, and query strings, headers, cookies and bodies are never logged.
- #118, #86 `jolt-db` (ADR 0040): `Migrations.baseline*` adopts an existing schema; `Migrations.status*` and `validate*` are read-only; `Db.onQuery(QueryListener)` reports `QueryEvent` timing without bind values. With no listener registered, queries take a fast path with no timing calls or allocations.
- #82, #83, #84, #87 core ergonomics (ADR 0044): `App.onDraining` and `FeatureContext.onDraining` hooks; `Hub` gains `close()`, `publishWithId`, replay TTL and initial or named SSE events; `App.healthReport()` returns a `HealthReport`; `Request.rawQuery()` is now public.
- #119 `jolt-archetype` and `jolt-starter` now generate an agent-ready v0.6 app: a `Feature`, `Capability` and `OutcomeMap` app with `DevMain`, a `RouteAudit` and `Contracts.verify` test, all three `llms*.txt` sheets and `AGENTS.md`. `DevMain` writes `.jolt-dev.json` for tool discovery. CI and `jolt-check.py --full` now also build the starter against the reactor's modules.

## Wave 4: inner loop and debugging
- #121 Dev state snapshots (ADR 0041): `DbSnapshots.open(sqliteUrl, dir)` in `jolt-db` provides `snapshot(name)`, `diff(since)` and `restore(name)`. Snapshots are `VACUUM INTO` copies. Diffs report added, removed and updated counts per table, keyed by primary key or `rowid`, with at most 3 bounded sample rows. Restore runs in one transaction. Migration history and `sqlite_*` tables are excluded. `HotSwapOptions.stateDatabase(url)` exposes `/_jolt/dev/state`, `/state/snapshot`, `/state/diff` and `/state/restore`. `jolt-dev` takes `jolt-db` as an optional dependency.
- #122 Clock, tasks and faults (ADR 0042): `DevClock` in `jolt-core` is a thread-safe shifted `Clock` (`advance`, `set`, `reset`). `App.taskNames()` and `App.runTask(name)` run scheduled tasks on demand under the same single-flight guard and metrics as scheduled runs. Opt-in `/_jolt/dev/clock` (on `Dev.clock()`), `/_jolt/dev/tasks[/:name/run]` and `/_jolt/dev/faults`. Faults inject latency or a status for N uses on an exact or prefix path, with at most 32 active and atomic use counting.
- #123 Trace-to-test (ADR 0043): `HotSwapOptions.capture(n)` keeps a bounded, redacted ring of dev exchanges. `GET /_jolt/dev/traces/:id/test` emits a JUnit 5 `JoltTest` method that replays the request and asserts the status and stable JSON fields. The capture never stores tokens, cookies, API keys, confirm tokens or password-like JSON values. Generated code is compiled and run in the test suite.

## Field feedback from apps built on 0.5.1
- `Logger.requests()` logs the status the client actually received for mapped domain exceptions. It used to log 500 for a mapped 4xx, unless the exception extended `HttpException`. `Logger.json()` already did this.
- `RefreshTokens` logs a one-time `WARNING` when it falls back to the default in-memory `RefreshStore`, because every restart signs all users out. Pass a durable store with `.store(...)` in production.
- Docs: `streamTimeouts(idle, Duration.ZERO)` removes only the total-age cap, and silent streams still close after `idle`. Behind a proxy, keep-alives must come more often than both idle timeouts. `Static.spaFallback` does not answer `fetch` or curl requests that send `Accept: */*`.

## Release controls
- `CONSTITUTION.md` rule 12 makes publishing gated and human-approved. `scripts/release-guard.py` runs inside `mvn -P release deploy` before any upload and refuses unless the version is a plain release that every module agrees on, `HEAD` is the annotated tag on `origin/main` with green CI, the release notes exist, and the version is not already on Central. `maven-enforcer-plugin` rejects SNAPSHOT versions, `autoPublish` stays `false`, and a release checklist issue template tracks each release.

## Upgrade notes
- `HotSwapServer` dev routes (`/_jolt/dev/*`) return 403 for a non-loopback `Origin` or `Host` header, and their errors are now `application/problem+json` instead of plain text.
- `Server.Hook` is now `record Hook(start, draining, stop)`. The two-argument constructor is kept.
- `Idempotency` refusals now throw `HttpException`, so they go through `onError` and `problemJson` instead of returning plain text.

## Verification
- `python scripts/jolt-check.py --full` on Windows: lint, token guard, `jolt-core` zero runtime dependencies, `mvn verify`, release-packaging check and archetype smoke test all PASS.
- Tests: 1,076 in core, 53 in auth, 19 in mcp, 96 in db, 51 in dev and 25 in archetype, with 0 failures and 0 skipped.
- Sheets: `llms.txt` 7,895/8,000 chars, `llms-extras.txt` 9,763/12,000, `llms-agent.txt` 7,476/8,000. The todo app's boilerplate is 2,057 non-whitespace chars, +0.0% against the baseline.
