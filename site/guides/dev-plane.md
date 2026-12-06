# Hot swap and the dev plane

`jolt-dev` runs your app inside a development server that recompiles and swaps the app in the same JVM when you save a file, keeps the last working version live when a build breaks, and exposes a small control plane under `/_jolt/dev/*`. The control plane lets a developer or a coding agent read build status, inspect request traces, turn a failing request into a regression test, snapshot the database, move the clock, run scheduled tasks and inject faults, all over loopback HTTP.

It is for development only. Keep it out of production.

## Install

=== "Maven"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-dev</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

=== "Gradle"

    ```kotlin
    implementation("io.github.thiru-1074:jolt-dev:0.6.0")
    ```

The hot-swap server compiles with the JDK's compiler, so run it on a JDK, not a JRE. Put the dependency in a dev-only profile or configuration so it stays off your production classpath (the starter project declares it as a normal dependency for convenience).

## A minimal example

The starter project already contains this. Your app exposes a factory, and a small dev entry point starts the server:

```java
package app;

import in.jolt.dev.Dev;
import in.jolt.dev.HotSwapOptions;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public class DevMain {
    public static void main(String[] args) throws InterruptedException {
        var dev = Dev.hotSwap(
                HotSwapOptions.of(Main.class.getName(), Path.of("src/main/java"))
                        .port(8080));
        System.out.println("Dev server on http://127.0.0.1:" + dev.port());
        Runtime.getRuntime().addShutdownHook(new Thread(dev::close));
        new CountDownLatch(1).await();
    }
}
```

`Main.create()` (a `public static App create()`) builds the app and does not call `listen`. Run it with Maven:

```bash
mvn -q compile exec:exec -Dexec.executable=java "-Dexec.args=-cp %classpath app.DevMain"
```

Use `exec:exec`, not `exec:java`: the hot-swap server needs the real JVM classpath, and `exec:java` has none that it can use. (If you must, set `-Djolt.dev.classpath=...` or call `.classpath(...)` on the options.)

Now your app answers on `http://127.0.0.1:8080` as usual, and edits to `src/main/java` are compiled and swapped in automatically.

## How it works

The dev server listens on loopback (`127.0.0.1`) and acts as a proxy in front of your app:

- Requests under `/_jolt/dev/` go to the control plane.
- Everything else is dispatched to the currently active app generation.
- A file watcher (debounced, 150 ms by default) recompiles when a `.java` file under the source directory, or a file under the resource directory, changes. `POST /_jolt/dev/reload` forces a rebuild.
- Compilation is incremental: Jolt recompiles the changed files plus any file that mentions a type they declare, and falls back to a full compile if the incremental one fails. `compileMode` in the status says which it used.
- If the build fails, or the new app fails to start, the previous generation keeps serving and the status reports the error.
- On a successful build, the new generation starts first (its `onStart` hooks run), the active app switches, and the old generation is retired once its in-flight requests finish (its `onStop` hooks run, then its resource is closed).

If no app has been loaded successfully yet, proxied requests get `503` with the build status as the body.

## Factory forms

`HotSwapOptions.of(factoryClass, sourceDir)` names a class. Jolt looks for, in order:

1. `public static App app()` or `public static HotSwapTarget app()`.
2. `public static App create()` or `public static HotSwapTarget create()`.
3. A public class with a no-argument constructor implementing `Supplier<App>` or `Supplier<HotSwapTarget>`. If the supplier is also `AutoCloseable`, it is closed with that generation.

Anything else fails with a message listing the accepted forms. The factory must not call `listen`; the dev server owns the socket.

Return a `HotSwapTarget` when the app owns something that must be closed when its generation is replaced, such as a database pool:

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.db.Db;
import in.jolt.dev.HotSwapTarget;

public final class Main {
    public static HotSwapTarget create() {
        Db db = Db.open("jdbc:sqlite:dev.db?busy_timeout=5000");
        App app = Jolt.create();
        // register routes that use db ...
        return HotSwapTarget.of(app, db);   // db.close() runs when this generation retires
    }
}
```

Hooks registered with `app.onStart(...)` and `app.onStop(...)` (see [Lifecycle](lifecycle.md)) run once per generation.

## Options

All `HotSwapOptions` methods return a new options object.

| Option | Default | Meaning |
|--------|---------|---------|
| `of(factoryClass, sourceDir)` | required | Factory class name and the source directory to compile and watch. |
| `port(int)` | `0` (random) | Loopback port, 0 to 65535. Read the real one from `server.port()`. |
| `resourceDir(Path)` | none | Resource directory to watch and serve from the class loader. |
| `classpath(String)` | the JVM classpath | Compiler and class-loader classpath. |
| `debounce(Duration)` | 150 ms | Wait for file events to settle before rebuilding. Must be positive. |
| `emitContracts(Path ts, Path llms)` | off | On each successful reload, write the TypeScript client and `llms.txt` if they changed. See [Contracts](contracts.md). |
| `discoveryFile(Path)` | none | JSON file with the port, pid and endpoint URLs. Updated atomically, deleted on close. |
| `enableMcp()` | off | Serve `POST /_jolt/dev/mcp`. |
| `traceCapacity(int)` | 200 | Requests kept by the flight recorder (at least 1). |
| `stateDatabase(String jdbcUrl)` | off | Enable `/_jolt/dev/state*` for a `jdbc:sqlite:` file database. Needs `jolt-db`. |
| `enableClock()` | off | Enable `/_jolt/dev/clock`. |
| `enableTasks()` | off | Enable `/_jolt/dev/tasks*`. |
| `enableFaults()` | off | Enable `/_jolt/dev/faults*`. |
| `capture(int)` | off | Keep the newest `n` (1 to 1000) redacted exchanges and enable `GET /_jolt/dev/traces/:id/test`. Proxied requests then get an `X-Request-Id`. |

A fully loaded setup:

```java
var options = HotSwapOptions.of(Main.class.getName(), Path.of("src/main/java"))
        .port(8080)
        .resourceDir(Path.of("src/main/resources"))
        .discoveryFile(Path.of(".jolt-dev.json"))
        .emitContracts(Path.of("web/api.d.ts"), Path.of("llms.txt"))
        .enableMcp()
        .traceCapacity(500)
        .stateDatabase("jdbc:sqlite:dev.db")
        .enableClock()
        .enableTasks()
        .enableFaults()
        .capture(50);
```

Endpoints for a disabled option are not registered, so they answer `404`.

### Discovery file

With `discoveryFile(Path.of(".jolt-dev.json"))` an agent can find a server that picked a random port:

```json
{
  "port": 8080,
  "pid": 41230,
  "statusUrl": "http://127.0.0.1:8080/_jolt/dev/status",
  "reloadUrl": "http://127.0.0.1:8080/_jolt/dev/reload",
  "tracesUrl": "http://127.0.0.1:8080/_jolt/dev/traces",
  "mcpUrl": "http://127.0.0.1:8080/_jolt/dev/mcp",
  "generation": 3,
  "status": "OK"
}
```

`mcpUrl` appears only when MCP is enabled. Add the file to `.gitignore`.

## Endpoint reference

Every endpoint is under `/_jolt/dev/` and loopback only (see [security](#security-loopback-only)). The examples assume port 8080.

| Method and path | Needs | Purpose |
|-----------------|-------|---------|
| `GET /status` | | Build status, diagnostics, routes, recent 5xx. |
| `POST /reload` | | Force a rebuild and swap. |
| `GET /traces` | | Recent request traces, filterable. |
| `GET /traces/:id/test` | `capture(n)` | A JUnit test method for a captured request. |
| `POST /mcp` | `enableMcp()` | MCP endpoint for dev tools. |
| `GET /state`, `POST /state/snapshot`, `GET /state/diff`, `POST /state/restore` | `stateDatabase(url)` | Database snapshots. |
| `GET /clock`, `POST /clock` | `enableClock()` | Read and shift the dev clock. |
| `GET /tasks`, `POST /tasks/:name/run` | `enableTasks()` | List and run scheduled tasks. |
| `POST /faults`, `GET /faults`, `DELETE /faults`, `DELETE /faults/:id` | `enableFaults()` | Fault injection. |

### status and reload

```bash
curl -s localhost:8080/_jolt/dev/status
```

```json
{
  "generation": 2,
  "status": "OK",
  "compileMs": 412,
  "lastError": null,
  "diagnostics": [],
  "routes": [
    {"method": "GET", "path": "/todos", "tool": "List all todos"},
    {"method": "POST", "path": "/todos", "tool": "Create a todo"}
  ],
  "appLlmsTxt": "# Jolt App\n\n## Routes\n...",
  "changedFiles": ["app/TodoFeature.java"],
  "compileMode": "INCREMENTAL",
  "contractsUpdated": false,
  "recentFailures": []
}
```

| Field | Meaning |
|-------|---------|
| `generation` | Increments on every successful swap. A failed build leaves it unchanged. |
| `status` | `OK`, `COMPILE_ERROR` or `LOAD_ERROR` (compiled, but the factory or a start hook threw). |
| `lastError` | The first error message, or `null`. |
| `diagnostics` | Compiler messages: `file`, `line`, `column`, `kind`, `message`. |
| `routes` | The active app's routes (`method`, `path`, `tool`). |
| `appLlmsTxt` | The agent route map for the active app. |
| `changedFiles` | Sources that changed in the last build. |
| `compileMode` | `INCREMENTAL` or `FULL`. |
| `contractsUpdated` | `true` if `emitContracts` rewrote a file. |
| `recentFailures` | Up to the last 5 requests that ended in a 5xx (see traces). |

`POST /_jolt/dev/reload` rebuilds even if nothing changed and returns the same document. It answers `200` even when the build fails; check `status`:

```bash
curl -s -X POST localhost:8080/_jolt/dev/reload
```

```json
{"generation": 2, "status": "COMPILE_ERROR", "lastError": "...", "diagnostics": [{"file": "app/TodoFeature.java", "line": 58, "column": 20, "kind": "ERROR", "message": "cannot find symbol"}], "...": "..."}
```

### traces

The flight recorder keeps the last `traceCapacity` requests that reached your app (not control-plane calls), newest first.

```bash
curl -s 'localhost:8080/_jolt/dev/traces?status=5xx&limit=1'
```

```json
[
  {
    "requestId": "9d5f0c1e7a2b4d38",
    "timestamp": "2026-12-05T10:15:30.120Z",
    "method": "GET",
    "path": "/todos/99",
    "matchedRoute": "/todos/:id",
    "feature": "todos",
    "capability": null,
    "status": 500,
    "durationMs": 3,
    "outcome": "server_error",
    "errorType": "NullPointerException",
    "errorMessage": "Cannot invoke \"app.TodoFeature$Todo.title()\" because ... is null"
  }
]
```

| Query parameter | Meaning |
|-----------------|---------|
| `status` | `4xx`, `5xx` or an exact code such as `404`. Anything else is `400`. |
| `feature` | Exact feature name. |
| `path` | Path prefix. |
| `requestId` | Exact request id. |
| `limit` | Maximum results. Default 50. `0` returns nothing. Negative or non-numeric is `400`. |

`outcome` is `ok`, `redirect`, `client_error`, `server_error` or `info`. In the dev server, error messages are included for 5xx traces so you can see the cause; in production recorders, they are redacted unless you opt in.

### traces/:id/test

With `capture(n)`, a captured request becomes a ready-to-paste regression test:

```bash
curl -s localhost:8080/_jolt/dev/traces/9d5f0c1e7a2b4d38/test
```

```java
@Test
void regressionGetTodos99() {
    JoltTest.of(app)
            .get("/todos/99")
            .expect(500)
            .jsonEquals("type", "about:blank")
            .jsonEquals("title", "Internal Server Error")
            .jsonEquals("status", 500)
            .jsonEquals("detail", "Internal Server Error");
}
```

The response is plain text. It records what happened, so change the expected status to what you want before you fix the bug. Replace `app` with your test's app (for example `Main.create()`).

What is captured, and what is left out:

- Request: method, path, query, `Content-Type`, `Accept`, `Prefer` and `Idempotency-Key`, and the body. `Authorization` becomes `.bearer("<token>")`; cookies and any header whose name looks sensitive are dropped.
- JSON keys containing `token`, `secret`, `key`, `auth`, `session`, `password`, `cookie`, `credential`, `signature` or `jwt` become `<redacted>`, as do sensitive query parameters.
- Bodies over 8 KiB, and streaming responses, are not captured.
- Assertions cover up to 10 top-level scalar fields of a JSON response. Volatile fields (`id`, `requestId`, `*At`, `*Time`, `timestamp`, UUIDs, instants) are skipped.

An unknown id is `404` (`No captured exchange for that request id`). The ring keeps the newest `n` exchanges.

### mcp

`enableMcp()` serves a loopback MCP endpoint at `POST /_jolt/dev/mcp` (server name `jolt-dev`) so an agent can use the dev plane as tools:

| Tool | What it does |
|------|--------------|
| `dev_status` | The status document. |
| `dev_reload` | Rebuild and swap. |
| `dev_traces` | Traces, with `status`, `feature`, `path`, `requestId`, `limit`. |
| `dev_routes` | Route summaries including input and output type names. |
| `dev_contracts` | Contracts as text; `format` is `llms` (default), `typescript` or `openapi`. |

Resources: `jolt://dev/status`, `jolt://dev/traces`, `jolt://dev/routes` and `jolt://dev/llms.txt`.

```bash
claude mcp add --transport http jolt-dev http://127.0.0.1:8080/_jolt/dev/mcp
```

This is separate from the production-style endpoint you expose with `Mcp.expose` for your own tools. See [MCP tools](mcp.md).

### Database state

`stateDatabase("jdbc:sqlite:dev.db")` (a file database; in-memory is rejected) enables snapshots of the app's SQLite file. It needs `jolt-db` on the classpath.

```bash
curl -s -X POST 'localhost:8080/_jolt/dev/state/snapshot?name=before'
```

```json
{"name": "before", "snapshots": ["before"]}
```

```bash
curl -s 'localhost:8080/_jolt/dev/state/diff?since=before'
```

```json
{
  "since": "before",
  "empty": false,
  "tables": [
    {"table": "todos", "added": 1, "removed": 0, "updated": 0, "samples": [{"id": 3, "title": "learn Jolt"}]}
  ]
}
```

```bash
curl -s -X POST 'localhost:8080/_jolt/dev/state/restore?name=before'   # {"restored":"before"}
curl -s localhost:8080/_jolt/dev/state                                  # {"snapshots":["before"]}
```

Names must match `[A-Za-z0-9_-]{1,64}` (otherwise `400`); an unknown snapshot is `404`. Samples are limited to three rows per table. See [Database](database.md#development-snapshots).

### clock

`enableClock()` lets you read and shift `Dev.clock()`, a JVM-wide `DevClock` shared across hot-swap generations. Your app must use it for the shift to matter, so wire it into time-dependent code in your dev factory:

```java
Clock clock = Dev.clock();                              // in your dev factory
app.use(PlanApply.hmacSha256(secret).clock(clock));
```

```bash
curl -s localhost:8080/_jolt/dev/clock
# {"now":"2026-12-05T10:15:30.120Z","offsetMs":0}

curl -s -X POST localhost:8080/_jolt/dev/clock -H 'Content-Type: application/json' -d '{"advance":"PT15M"}'
# {"now":"2026-12-05T10:30:30.140Z","offsetMs":900000}

curl -s -X POST localhost:8080/_jolt/dev/clock -H 'Content-Type: application/json' -d '{"set":"2027-01-01T00:00:00Z"}'
curl -s -X POST localhost:8080/_jolt/dev/clock -H 'Content-Type: application/json' -d '{"reset":true}'
```

The body must contain exactly one of `advance` (an ISO-8601 duration, may be negative), `set` (an ISO-8601 instant) or `reset` (`true`). The content type must be `application/json` (else `415`); invalid values are `400`, and the total shift is limited to 1000 years.

### tasks

`enableTasks()` lists and runs the active app's [scheduled tasks](lifecycle.md) without waiting for their schedule:

```bash
curl -s localhost:8080/_jolt/dev/tasks
# {"tasks":["todos.purge"]}

curl -s -X POST localhost:8080/_jolt/dev/tasks/todos.purge/run
# {"name":"todos.purge","ok":true,"durationMs":4}
```

An unknown task is `404`; a task already running is `409`; a task that throws gives `500` with `{"name": ..., "ok": false, "error": "<class>: <message>"}`.

### faults

`enableFaults()` injects failures or latency into requests that go to your app, to test retries and error handling. Faults never apply to `/_jolt/dev/` paths.

```bash
curl -s -X POST localhost:8080/_jolt/dev/faults -H 'Content-Type: application/json' \
  -d '{"method":"GET","path":"/todos","status":503,"count":2}'
```

```http
HTTP/1.1 201 Created

{"id":"f1","method":"GET","path":"/todos","status":503,"latencyMs":0,"count":2,"remaining":2}
```

| Field | Meaning |
|-------|---------|
| `path` | Required. An exact path, or a prefix ending in `/*` (matches the base path and everything below it). |
| `method` | Optional upper-case method. Omit to match any. |
| `status` | Optional, 400 to 599. The request is answered with this status and `{"error":"Injected fault","faultId":"f1"}` without reaching your app. |
| `latencyMs` | Optional, 0 to 30000. Delay before continuing. With no `status`, the request then proceeds normally. |
| `count` | Uses before the fault expires. Default 1, maximum 1000. |

At least one of `status` or `latencyMs` is required. Unknown fields are `400`. At most 32 faults can be active (`409`). The first matching fault is used and decrements `remaining`.

```bash
curl -s localhost:8080/_jolt/dev/faults                  # {"faults":[...]}
curl -s -X DELETE localhost:8080/_jolt/dev/faults/f1     # {"removed":"f1"}
curl -s -X DELETE localhost:8080/_jolt/dev/faults        # {"cleared":1}
```

## Security: loopback only

The dev server binds to `127.0.0.1`, and every `/_jolt/dev/*` request is additionally checked:

- A request with an `Origin` header must be `http` or `https` with host `localhost`, `127.0.0.1` or `::1`. Anything else is `403` (`Origin <value> not allowed on /_jolt/dev/`). This stops a web page you visit from calling the dev plane.
- A `Host` header must name `127.0.0.1`, `localhost` or `[::1]` (the port is ignored). Anything else is `403`, which blocks DNS-rebinding attacks.
- The state, clock, tasks, faults, capture and MCP endpoints are off unless you enable them.

!!! warning
    The dev plane can change data, move time and make your app fail. Never expose it through a tunnel or reverse proxy, never bind it to a public address, and never ship `jolt-dev` in your production runtime.

## Walkthrough: debug a bug in one turn

A bug report says `GET /todos/99` returns a 500 instead of a 404. We reproduce it, read the trace, generate a regression test, fix the code and let hot swap pick it up.

Assume the dev server runs with `.capture(50)` and the `TodoFeature` has this route:

```java
routes.get("/:id", p -> {
    var todo = todos.get(p.param("id", int.class));
    return new Todo(todo.id(), todo.title().trim());   // NullPointerException for an unknown id
}).returns(Todo.class);
```

**1. Find the server.** Read the port from the discovery file (or use the one you configured):

```bash
cat .jolt-dev.json
```

**2. Reproduce.** Note the request id in the response:

```bash
curl -i localhost:8080/todos/99
```

```http
HTTP/1.1 500 Internal Server Error
Content-Type: application/problem+json
X-Request-Id: 9d5f0c1e7a2b4d38

{"type":"about:blank","title":"Internal Server Error","status":500,"detail":"Internal Server Error","requestId":"9d5f0c1e7a2b4d38"}
```

The client body is deliberately generic; the real cause is in the trace.

**3. Read the trace.**

```bash
curl -s 'localhost:8080/_jolt/dev/traces?requestId=9d5f0c1e7a2b4d38'
```

The trace shows `matchedRoute: "/todos/:id"`, `feature: "todos"`, `errorType: "NullPointerException"` and the message. That points at the unguarded `todos.get(...)`.

**4. Generate the regression test.**

```bash
curl -s localhost:8080/_jolt/dev/traces/9d5f0c1e7a2b4d38/test
```

Paste the method into `TodoAppTest`, set `app` to `Main.create()`, and change the expected status to the correct behaviour. Keep only the assertions you care about:

```java
@Test
void unknownTodoIsNotFound() {
    JoltTest.of(Main.create()).get("/todos/99").expect(404);
}
```

Run it; it fails with `expected status <404> but was <500>`, `requestId=...` and the body. Now you have a red test.

**5. Fix.** Edit `TodoFeature` so an unknown id is a 404:

```java
routes.get("/:id", p -> {
    int id = p.param("id", int.class);
    var todo = todos.get(id);
    if (todo == null) {
        throw new HttpException(404, "Todo " + id + " not found");
    }
    return todo;
}).returns(Todo.class);
```

(Returning a sealed outcome mapped with `OutcomeMap` is the typed alternative; see [Features](features.md).)

**6. Hot swap.** Saving the file triggers a rebuild. Confirm it:

```bash
curl -s -X POST localhost:8080/_jolt/dev/reload | head -c 200
```

Look for `"status":"OK"`, `"changedFiles":["app/TodoFeature.java"]` and `"compileMode":"INCREMENTAL"`. If it says `COMPILE_ERROR`, read `diagnostics`; the old version is still serving.

**7. Verify.**

```bash
curl -i localhost:8080/todos/99      # HTTP/1.1 404 Not Found
```

Re-run the test: it is green. The whole loop (reproduce, diagnose, test, fix, verify) needed no restart and no log digging.

## Related tools

- `Dev.run(mainClass, watchDirs...)` is the older, process-based runner: it restarts a child JVM on every change. Hot swap is faster and keeps the socket open.
- `DevErrors.page(app)` renders unmapped failures as an HTML stack-trace page when `JOLT_DEV` is set or `-Djolt.dev=true`. Install it first with `app.use(DevErrors.page(app))`.

## Testing it

The control plane is plain HTTP over a real listener, so test your own dev wiring with a normal HTTP client against `dev.port()`. For application behaviour, prefer `JoltTest` against `Main.create()`, and use the generated regression tests as a starting point. See [Testing](testing.md).

## See also

- [Testing](testing.md): `JoltTest`, `DevClock` and `runTask`.
- [Database](database.md): `DbSnapshots`.
- [Observability](observability.md): `FlightRecorder` in production.
- [MCP tools](mcp.md)
- [Contracts and OpenAPI](contracts.md)
