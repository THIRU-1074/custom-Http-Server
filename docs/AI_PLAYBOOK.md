# Jolt AI Playbook

Operational guide for coding agents building or maintaining a Jolt server.

## 1. Progressive Reading Order
1. Read `llms.txt` first (<= 8,000 chars) for core `App`, `Request`, `Response`, middleware, JSON, `JoltTest`, and `JoltConfig`.
2. Read `llms-agent.txt` (<= 8,000 chars) when wiring vertical `Feature` slices, `Capability` scopes, `OutcomeMap`, `Contracts`, `AsyncAction`, `PlanApply`, `Dev.hotSwap`, `JwtAuth` capabilities, or `jolt-mcp`.
3. Read `llms-extras.txt` (<= 12,000 chars) when adding protocol extras (SSE/WS/Hub/multipart/TLS), views/codecs/cache, lifecycle hooks, sessions/CSRF/idempotency/webhooks, metrics, or `jolt-db`.

## 2. Canonical Vertical Slice Pattern
Isolate each domain slice behind `Feature`, `Capability`, `OutcomeMap`, `.returns(...)`, and namespaced migrations:

```java
public final class TodosFeature implements Feature {
    public String name() { return "todos"; }
    public String basePath() { return "/todos"; }
    public String migrationsPath() { return "db/todos"; }

    public void register(FeatureContext ctx) {
        OutcomeMap<TodoOutcome> outcomes = OutcomeMap.of(TodoOutcome.class)
            .on(TodoOutcome.Found.class, 200)
            .on(TodoOutcome.Missing.class, 404)
            .build();
        ctx.routes().scoped(userCap, r -> {
            r.get("/:id", (user, p) -> service.get(user.subject(), p.param("id", Long.class)), outcomes)
             .returns(Todo.class)
             .tool("Fetch a todo by id");
        });
        ctx.health("ready", db::ping);
    }
}
```

- Mount slices with `app.feature(new TodosFeature())`; Jolt namespaces health/tasks (`todos.ready`) and metrics (`todos_...`), and rejects overlapping `basePath`, route clashes, or cross-feature `onError` ownership.
- Run per-slice SQL migrations with `Migrations.runClasspathNamespace(db, "todos", "db/todos")` (tracked in `jolt_feature_schema_history`).

## 3. Fast Inner Loop (Hot-Swap & Discovery)
- Start `Dev.hotSwap(HotSwapOptions.of("app.Main", Path.of("src/main/java")).emitContracts(tsPath, llmsPath).discoveryFile(Path.of(".jolt-dev.json")))` on loopback (`127.0.0.1`).
- Edit `.java` files; `HotSwapServer` recompiles and swaps the `App` in-JVM while keeping the last-good `App` live on compile/load errors.
- Inspect `GET /_jolt/dev/status` for `HotSwapStatus` and bounded `DevDiagnostic` entries, or trigger `POST /_jolt/dev/reload`.
- Call `app.exposeAgentMap()` so agents can inspect the live route/type map at `GET /.well-known/llms.txt`.

## 4. Safe Agent Mutations & MCP
- Tag mutating routes with `.previewable()` and register `PlanApply.hmacSha256(secret)` (plus `.requireConfirmation()` if live calls must carry a token).
  - Preview with `Prefer: dry-run` -> `200 {dryRun, previewStatus, preview, effects, confirmToken, expiresAt}`.
  - Inside `jolt-db` handlers, wrap SQL previews in `db.inDryRunTransaction(tx -> ...)` so writes roll back automatically.
  - Execute the approved mutation with `X-Confirm-Token: <confirmToken>`.
- Use `app.action(path, In.class, AsyncActionOptions..., fn)` (backed by `DbActionStore.open(db)` for durability) for multi-step operations with SSE progress (`/:id/events`), cancellation (`DELETE /:id`), and `Idempotency-Key`.
- Expose `.tool("...")` routes to agents via `Mcp.expose(app, "/mcp", McpOptions.defaults().allowOrigins(...).auth(...))`; previewable routes automatically expose `dryRun` and `confirmToken` arguments.

## 5. Verification & Self-Check Loop
1. Test routes, SSE/streams, and capabilities in-memory with `JoltTest.of(app)` (no sockets, deterministic).
2. Regenerate and check zero-drift contracts with `Contracts.write(app, tsOut, llmsOut)` (writes only on change).
3. Run `python scripts/jolt-check.py` (and `mvn -B verify` when checking Java builds; one Maven build at a time).
4. Never log secrets, JWTs, cookies, `Authorization` headers, or SQL bind parameters; close files/loaders/`Db` before temp cleanup.
