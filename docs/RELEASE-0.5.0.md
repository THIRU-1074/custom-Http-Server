# Jolt 0.5.0 release notes

Six features built for agent-driven development (issues #94 through #99, ADRs 0027 through 0032), keeping `jolt-core` at zero runtime dependencies and staying within the `llms.txt` and `llms-extras.txt` token budgets.

## #94 Compile-time capability scopes and exhaustive sealed outcomes (ADR 0027)
- `Capability<C>` (`Capability.of`, `.refine`) and `Router.scoped([prefix,] capability, r -> ...)` inject typed capabilities directly into `ScopedHandler` routes so unguarded handlers fail to compile.
- `OutcomeMap.of(Sealed.class).on(...).onNoContent(...).build()` validates exhaustiveness over all concrete permitted subtypes at startup, resolves the most-specific mapped type via BFS, and formats 4xx/5xx outcomes as `application/problem+json` when `problemJson(true)` is enabled.
- `RouteSpec` and `Router.routeSpecs()` expose route metadata without breaking `Route(method, path, tool)`.
- `jolt-auth` adds immutable `Principal(subject, claims, roles)` and `JwtAuth.capability()`, `roleCapability(roles...)`, `allRolesCapability(roles...)`.

## #95 Zero-drift contract emitter (ADR 0028)
- `Contracts.typescript(app)` emits a strict, zero-dependency TypeScript `fetch` client (`api.gen.ts`) with interfaces, enums, path/query parameters, Bearer token support, and discriminated result unions for `OutcomeMap` routes.
- `Contracts.llmsTxt(app)` emits a deterministic, compact `app-llms.txt` map of the application; opt-in `app.exposeAgentMap([title,] [guard])` serves `GET /.well-known/llms.txt`.
- `Contracts.write(app, tsPath, llmsPath)` writes only when content changes (no watcher churn).
- `Router.returns(Class<?>)` and `ScopedRouter.returns(Class<?>)` annotate output types; `app.openApi()` enriches OpenAPI 3.1 with `requestBody`, per-status `responses` (with `oneOf` grouping), and `x-jolt-capability`.

## #96 Conflict-free vertical Feature slices and namespaced migrations (ADR 0029)
- `Feature`, `FeatureContext`, `FeatureInfo`, and `App.feature(Feature...)` isolate vertical slices with scoped routes, domain error mappers, namespaced health checks (`<feature>.<check>`), metrics (`<feature>_<metric>`), lifecycle hooks, and scheduled tasks.
- Boot-time validation rejects duplicate feature names, overlapping base paths, duplicate routes, and cross-feature error-mapper conflicts atomically (zero leaked registrations on failure).
- `jolt-db` adds `Migrations.runNamespace` and `Migrations.runClasspathNamespace` backed by `jolt_feature_schema_history(namespace, version, ...)`, keeping legacy `jolt_schema_history` untouched.

## #97 Sub-100ms in-JVM incremental hot-swap and dev control plane (ADR 0030)
- `Dev.hotSwap(HotSwapOptions)` in `jolt-dev` compiles `.java` sources in-process via `ToolProvider.getSystemJavaCompiler()` and swaps the active `App` in a child-first `ReloadClassLoader` behind a persistent loopback socket.
- Reference-counted `LoadedApp` drains in-flight requests cleanly before retiring old classloaders; compile/load failures keep the last-good `App` alive.
- Exposes `GET /_jolt/dev/status` and `POST /_jolt/dev/reload`, optional auto-emission via `HotSwapOptions.emitContracts(...)`, and worktree-safe `.jolt-dev.json` discovery.

## #98 Durable resumable AsyncAction endpoints (ADR 0031)
- `app.action(path, [Input.class,] [options,] handler)` registers `GET /:id/events`, `GET /:id`, `DELETE /:id`, and `POST <path>` (last, so `.tool(...)` exposes the action as an MCP tool).
- Unifies virtual threads, `Idempotency-Key`, `202 Accepted` + `?wait` long-poll, inline/resumable SSE via `Hub` (`Last-Event-ID`), cooperative cancellation, owner isolation, and `ActionContext.step(...)` checkpointing.
- `jolt-db` adds `DbActionStore.open(db)` persisting actions and step checkpoints in `jolt_actions` and `jolt_action_steps` so `resume(id)` / `resumePending()` skips completed steps after restart.

## #99 Transactional Plan & Apply (ADR 0032)
- `PlanApply.hmacSha256(secret32+)` middleware and `.previewable()` routes support `Prefer: dry-run` previews (`PlanApply.of(req)` -> `PlanContext`) returning `{dryRun, previewStatus, preview, effects, confirmToken, expiresAt}`, followed by single-use `X-Confirm-Token` execution with length-delimited HMAC-SHA256 binding and optional `.requireConfirmation()` (`428`).
- `jolt-db` adds `Db.inDryRunTransaction([TxMode,] tx)` executing SQL normally and unconditionally rolling back.
- `jolt-mcp` advertises `dryRun` and `confirmToken` on previewable tools and forwards them safely.

## Verification
- `mvn -B verify` across all 8 modules: PASS.
- `python benchmarks/guard/token-guard.py`: PASS (`llms.txt` 2092/2100, `llms-extras.txt` 3197/3200, todo app 697/+0.0%).
