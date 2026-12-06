# Project layout

This page describes the project that `mvn archetype:generate` creates (see [Installation](installation.md#generate-a-project)). It is the same shape as `jolt-starter/` in the repository, which you can also copy. The generated app is a small todos API built from the patterns Jolt recommends, so it is a good base to grow.

## The tree

With package `app`, the generated project looks like this:

```text
my-app/
  pom.xml
  README.md
  AGENTS.md
  llms.txt
  llms-extras.txt
  llms-agent.txt
  src/
    main/java/app/
      Main.java
      TodoFeature.java
      DevMain.java
    test/java/app/
      TodoAppTest.java
```

The archetype puts the Java files in the package you chose; the package name `app` is what `jolt-starter` uses. At runtime `DevMain` also creates `.jolt-dev.json` in the project root, and `target/contracts/` holds generated contract files.

## What each file is for

### `pom.xml`

Depends on `jolt-core` and `jolt-dev` (version from the `joltVersion` property, default `0.6.0`) plus JUnit 5 for tests. Java release 21. The `exec-maven-plugin` is configured with your `Main` class so `mvn -q exec:java` starts the server.

### `Main.java`

The application factory and the production entry point.

```java
public static App create() {
    var app = Jolt.create(JoltConfig.defaults().problemJson(true));
    app.use(RequestId.middleware());
    app.use(Logger.json());
    app.feature(new TodoFeature());
    app.exposeRoutes();
    app.exposeAgentMap("Todos API");
    return app;
}
```

`create()` builds the app without listening, so tests and `DevMain` can call it. `main` reads `PORT` (default 8080), calls `create().listen(port).closeOnShutdown()`, and prints the address. The server binds to `127.0.0.1` only.

`exposeAgentMap("Todos API")` serves a generated route map for agents at `GET /.well-known/llms.txt`. `exposeRoutes()` serves `GET /_jolt/routes` and `GET /_jolt/openapi.json`.

### `TodoFeature.java`

One vertical slice: everything about todos in one class. It implements `Feature` (`name()`, `basePath()`, `register(FeatureContext)`) and shows the recommended patterns:

- typed records for input and output (`NewTodo`, `Todo`, `TodoList`);
- a `Capability` guarding the write routes (the generated one accepts any caller and is meant to be replaced with `JwtAuth.capability()` or your own guard);
- `Validate.check(...)` for input rules, answered as `422` problem+json;
- a sealed `DeleteOutcome` mapped with an `OutcomeMap` (`204` or `404`);
- `.returns(...)` and `.tool(...)` on routes so contracts, OpenAPI and MCP can describe them.

Its routes are `GET /todos`, `POST /todos`, and `DELETE /todos/:id`. Read [Your first API](tutorial.md) for the same patterns built step by step.

### `DevMain.java`

The hot-swap development runner. It calls `Dev.hotSwap(...)` with your source folder, serves the app on `PORT` (default 8080), and:

- recompiles changed `.java` files and swaps the new code in, keeping the previous version live if the new code does not compile;
- writes `.jolt-dev.json` with the port, pid and dev URLs, so tools and agents can find the running server;
- regenerates `target/contracts/api.d.ts` (a TypeScript client) and `target/contracts/llms.txt`;
- serves `/_jolt/dev/status` and `/_jolt/dev/traces` on loopback.

Start it with:

```bash
mvn -q compile exec:exec -Dexec.executable=java "-Dexec.args=-cp %classpath app.DevMain"
```

Use your own package in place of `app` for an archetype-generated project. Use `exec:exec`, not `exec:java`. See [Hot swap and the dev plane](../guides/dev-plane.md).

### `TodoAppTest.java`

The tests that keep the app honest. They use `JoltTest` to call routes in memory, and two structural checks:

- `RouteAudit` fails if mutating routes lack a `Capability`, routes lack a typed contract, routes are outside any feature, or `problemJson` is off.
- `Contracts.write(...)` then `Contracts.verify(...)` fail if the generated TypeScript and `llms.txt` contracts drift from the code.

Run them with `mvn -q test` after every change.

### `llms.txt`, `llms-extras.txt`, `llms-agent.txt`

Compact API sheets for AI coding tools: core HTTP, optional features, and the agentic primitives (capabilities, slices, contracts, async actions, plan and apply, hot swap, MCP). They are plain text copies of what the framework supports in this version. Humans can skim them as a cheat sheet.

### `AGENTS.md`

Short rules for AI agents working in the project: read the three sheets first, build features as vertical slices, guard mutating routes with capabilities, map sealed outcomes, iterate with `DevMain`, and run `mvn -q test` after every change. Edit it to add your own conventions.

### `.jolt-dev.json`

Created by `DevMain` while it runs (and removed when it closes). It records the dev server's port, pid, status, reload and traces URLs, the current `generation` and `status`. Do not commit it: the starter's `.gitignore` already excludes it, along with `target/` and IDE folders. The archetype does not generate a `.gitignore`, so add one with at least those entries.

## Growing the project

Add one `Feature` per vertical slice. A slice owns its routes, its records and its rules, and nothing else reaches into it.

1. Create `OrdersFeature.java` next to `TodoFeature.java`, implementing `Feature` with a unique `name()` and a `basePath()` such as `/orders`.
2. Put its routes on `ctx.routes()`; paths are relative to `basePath()`.
3. Register it in `Main.create()`: `app.feature(new TodoFeature(), new OrdersFeature());`.
4. Add tests next to `TodoAppTest` and keep `RouteAudit` passing.

```java
public final class OrdersFeature implements Feature {

    @Override
    public String name() {
        return "orders";
    }

    @Override
    public String basePath() {
        return "/orders";
    }

    @Override
    public void register(FeatureContext ctx) {
        ctx.routes().get("/", p -> java.util.List.of()).tool("List orders");
    }
}
```

Jolt checks the slices when you register them: duplicate feature names, overlapping base paths, and route collisions are errors. A feature can also own its health checks, metrics and scheduled tasks (they are namespaced with the feature name) and its database migrations under a namespace of the same name. See [Features and capabilities](../guides/features.md).

When a feature grows past one file, split it into a package of its own (`app.orders`) with the `Feature` class as its only public entry point. Keep services free of HTTP types and wire them by hand in `Main.create()`; Jolt has no dependency injection.

## See also

- [Your first API](tutorial.md): build a feature from scratch.
- [Features and capabilities](../guides/features.md)
- [Testing with JoltTest](../guides/testing.md)
