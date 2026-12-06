# Modules

Jolt 0.6.0 is published as separate artifacts under the group `io.github.thiru-1074`. All target Java 21. Only `jolt-core` is needed to build a server.

| Artifact | Packages | Runtime dependencies |
|---|---|---|
| [`jolt-core`](#jolt-core) | `in.jolt`, `in.jolt.test` | none |
| [`jolt-auth`](#jolt-auth) | `in.jolt.auth` | `jolt-core`, `com.auth0:java-jwt` 4.4.0 |
| [`jolt-db`](#jolt-db) | `in.jolt.db` | none required (`jolt-core` is optional) |
| [`jolt-mcp`](#jolt-mcp) | `in.jolt.mcp` | `jolt-core` |
| [`jolt-dev`](#jolt-dev) | `in.jolt.dev` | `jolt-core`; `jolt-db` optional |
| [`jolt-archetype`](#jolt-archetype) | none (a Maven archetype) | none |

Every artifact has the same version. Add only what you use:

=== "Maven"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-core</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

=== "Gradle"

    ```kotlin
    dependencies {
        implementation("io.github.thiru-1074:jolt-core:0.6.0")
    }
    ```

Packages named `internal` (for example `in.jolt.internal.http`) are implementation details with no compatibility promise.

## jolt-core

`io.github.thiru-1074:jolt-core:0.6.0`. The HTTP server and framework: routing, middleware, JSON, validation, static files, streaming, WebSockets, TLS, metrics and the in-memory test client. It has no runtime dependencies; the only requirement is the JDK.

| Area | Main public types |
|---|---|
| Application | `Jolt`, `App`, `Router`, `ScopedRouter`, `RouteModule`, `Server` |
| Configuration | `JoltConfig`, `Config`, `ConfigException` |
| Requests and responses | `Request`, `Response`, `Reply`, `Handler`, `Middleware`, `Part`, `Params`, `Page`, `HttpStatus`, `JsonMapper`, `BodyCodec` |
| Errors and validation | `HttpException`, `ErrorMapper`, `ValidationException`, `Validate`, `Validator`, `Rules`, `OutcomeMap` |
| Middleware | `Logger`, `RequestId`, `Cors`, `Csrf`, `Compress`, `SecurityHeaders`, `RateLimit`, `Idempotency`, `Webhooks`, `Sessions`, `Static` |
| Features | `Feature`, `FeatureContext`, `Capability`, `ScopedHandler`, `PlanApply`, `Contracts`, `RouteSpec` |
| Streaming | `Hub`, `EventStream`, `ResponseStream`, `WebSocketHandler`, `WebSocketSession` |
| Operations | `AsyncAction`, `AsyncActionOptions`, `ActionStore`, `AppMetrics`, `HealthReport`, `FlightRecorder`, `RequestTrace` |
| Testing (`in.jolt.test`) | `JoltTest`, `RouteAudit`, `StreamCapture` |

Use it for every Jolt application. See [Getting started](../getting-started/index.md) and [Configuration](configuration.md).

## jolt-auth

`io.github.thiru-1074:jolt-auth:0.6.0`. Authentication and authorization middleware.

| Type | Purpose |
|---|---|
| `JwtAuth` | Verifies bearer JWTs. The signing secret must be at least 32 bytes. |
| `BasicAuth` | HTTP Basic authentication with a credential check you supply. |
| `Auth` | Role checks (`requireRole`, `requireAll`) on the authenticated user. |
| `Principal` | Verified identity: subject, claims, roles. |
| `PasswordHasher` | PBKDF2 password hashing (default 210,000 iterations). |
| `RefreshTokens`, `RefreshStore` | Rotating refresh tokens. The default store is in memory, so a restart signs everyone out; pass a durable `RefreshStore` in production. |

Dependencies: `jolt-core` and `com.auth0:java-jwt` 4.4.0. Use it when you need JWT login, Basic auth, role checks, or refresh tokens. Capability scopes themselves (`Capability`, `ScopedHandler`) are in `jolt-core`. See [Authentication](../guides/auth.md).

## jolt-db

`io.github.thiru-1074:jolt-db:0.6.0`. A small bounded JDBC connection pool, SQL migrations, transactions with dry-run support, a durable store for async actions, and SQLite snapshots for development.

| Type | Purpose |
|---|---|
| `Db` | Pool and query API (`Db.open(jdbcUrl)`; default pool size 8, default timeout 5 seconds). Implements `Sql`. |
| `Sql`, `Tx`, `TxMode`, `RowMapper` | Query interface, transaction callback and mode, row mapping. |
| `Migrations` | Applies versioned `V<n>__<name>.sql` files, with validation and status reports. |
| `DbActionStore` | JDBC-backed `ActionStore` for `AsyncAction`. |
| `DbSnapshots` | SQLite snapshot, diff and restore (used by the dev plane). |
| `QueryListener`, `QueryEvent` | Observe executed queries (SQL and timing, never bind values). |
| `DbException`, `OptimisticLockException` | Unchecked failures. |

Dependencies: none required. `jolt-core` is declared optional, so it is not pulled in transitively. No JDBC driver is bundled: add the driver for your database yourself (for example `org.xerial:sqlite-jdbc`). Use it for any SQL persistence. See [Database](../guides/database.md) and [Migrations](../guides/migrations.md).

## jolt-mcp

`io.github.thiru-1074:jolt-mcp:0.6.0`. Exposes routes as Model Context Protocol tools over Streamable HTTP.

| Type | Purpose |
|---|---|
| `Mcp` | `Mcp.expose(app, path, options)` registers the endpoint. |
| `McpOptions` | Origin allowlist, auth middleware, server name, resources switch. |

Dependencies: `jolt-core`. Use it to let AI agents call routes you tag with `.tool("description")`. See [MCP tools](../guides/mcp.md) and [Built-in endpoints](endpoints.md#mcp-endpoint).

## jolt-dev

`io.github.thiru-1074:jolt-dev:0.6.0`. Development tooling: in-JVM hot swap, a restart runner, dev error pages and the loopback dev plane.

| Type | Purpose |
|---|---|
| `Dev` | `Dev.run(mainClass, watchDirs...)` restart runner, `Dev.hotSwap(options)`, `Dev.clock()`. |
| `HotSwapServer`, `HotSwapOptions` | Recompiles sources, swaps the live `App`, serves `/_jolt/dev/*`. |
| `HotSwapStatus`, `HotSwapTarget`, `DevDiagnostic` | Status snapshot, app plus resource owned by one generation, compiler diagnostics. |
| `DevErrors` | HTML error page for unmapped exceptions, active when `JOLT_DEV` or `-Djolt.dev=true` is set. |

Dependencies: `jolt-core`; `jolt-db` is optional and needed only for `HotSwapOptions.stateDatabase(...)`. It needs a JDK (a system Java compiler), not a JRE. Add it as a development dependency, not to production builds. See [Hot swap and the dev plane](../guides/dev-plane.md).

## jolt-archetype

`io.github.thiru-1074:jolt-archetype:0.6.0`. A Maven archetype that generates a starter project (the same shape as `jolt-starter`). It contains no library code.

```bash
mvn archetype:generate \
  -DarchetypeGroupId=io.github.thiru-1074 \
  -DarchetypeArtifactId=jolt-archetype \
  -DarchetypeVersion=0.6.0
```

Use it to start a new project from the command line.

## jolt-starter

`jolt-starter/` in the repository is a copyable project, not a published artifact. It is a vertical-slice todos API with problem JSON, capability scopes, sealed outcomes and a hot-swap runner (`DevMain`). Its dependencies are `jolt-core` and `jolt-dev` 0.6.0, plus JUnit for tests.

| Path | Contents |
|---|---|
| `src/main/java/app/Main.java` | Application factory `create()`, middleware and the production `main`. |
| `src/main/java/app/TodoFeature.java` | The todos feature: `Capability`, `OutcomeMap`, `Validate`. |
| `src/main/java/app/DevMain.java` | Hot-swap runner with contract emission. |
| `src/test/java/app/TodoAppTest.java` | `JoltTest`, `RouteAudit` and `Contracts.verify` tests. |

Copy the folder, run `mvn -q test`, then `mvn -q exec:java` (port `8080`, or set `PORT`). It also ships `llms.txt`, `llms-extras.txt`, `llms-agent.txt` and `AGENTS.md` for AI tools.

## examples/todos-solid

`examples/todos-solid/` is a reference application organised by SOLID principles, depending on `jolt-core` only. Packages under `in.jolt.examples.todos`: `domain` (the `Todo` model, `TodoService` and the `TodoRepository` interface), `adapters` (`InMemoryTodoRepository`) and `web` (`TodoModule`). Its tests include an architecture test that checks the domain code does not import Jolt, and a repository contract test. It is built by the `examples` profile, which is active by default in the repository.

```bash
mvn -pl examples/todos-solid exec:java
```

It listens on port `8080`, or set `PORT`.

## See also

- [Configuration](configuration.md)
- [Built-in endpoints](endpoints.md)
- [Getting started](../getting-started/index.md)
