# Async actions

An async action is a long-running job exposed over HTTP. The client starts it with one request, gets an id back immediately (`202`), then polls, waits, streams progress over SSE, or cancels it. Jolt runs the handler on a virtual thread, stores its state, and can resume it from its last checkpoint after a failure or a restart.

Use it for work that takes longer than a request should: imports, report generation, multi-step provisioning, anything an agent will start and then watch.

## A minimal action

```java
import in.jolt.App;
import in.jolt.Jolt;

public class Main {
    record ImportInput(String source) {}

    record ImportResult(int rows) {}

    public static void main(String[] args) {
        App app = Jolt.create();

        app.action(
                "/imports",
                ImportInput.class,
                (in, ctx) -> {
                    ctx.progress("downloading", 10);
                    String data = ctx.step("download", String.class, () -> "a,b\n1,2\n");
                    ctx.progress("parsing", 60);
                    int rows = data.split("\n").length - 1;
                    return new ImportResult(rows);
                })
                .tool("Start a CSV import");

        app.listen(8080).closeOnShutdown();
    }
}
```

Start it and read the result:

```bash
curl -i -X POST localhost:8080/imports -H 'Content-Type: application/json' -d '{"source":"s3://bucket/a.csv"}'
```

```http
HTTP/1.1 202 Accepted
Location: /imports/9f2c4e1a7b3d4c0e8a51d6f0b2c93e44
Content-Type: application/json

{"id":"9f2c4e1a7b3d4c0e8a51d6f0b2c93e44","status":"running","href":"/imports/9f2c4e1a7b3d4c0e8a51d6f0b2c93e44","eventsHref":"/imports/9f2c4e1a7b3d4c0e8a51d6f0b2c93e44/events"}
```

```bash
curl 'localhost:8080/imports/9f2c4e1a7b3d4c0e8a51d6f0b2c93e44?wait=5'
```

```json
{"id":"9f2c4e1a7b3d4c0e8a51d6f0b2c93e44","status":"done","percent":100,"stage":"parsing","steps":["download"],"result":{"rows":1},"error":null}
```

## Registering an action

`app.action(...)` has these forms. The handler throws checked exceptions freely.

| Overload | Handler |
|----------|---------|
| `app.action(path, In.class, (in, ctx) -> out)` | Body bound to `In`. |
| `app.action(path, In.class, options, (in, ctx) -> out)` | The same with `AsyncActionOptions`. |
| `app.action(path, ctx -> out)` | No request body. |
| `app.action(path, options, ctx -> out)` | No body, with options. |
| `app.action(AsyncAction)` | Mount one you built with `AsyncAction.create(...)`. |

`path` must start with `/`. The call returns the `App`, and `.tool("...")` right after it tags the `POST` route as an [MCP tool](mcp.md). Keep a reference to the `AsyncAction` (from `AsyncAction.create(...)`) if you need `resume` or `resumePending`.

The return value is serialised as the action's `result`. Returning `null` stores no result.

## Routes it registers

For a `path` of `/imports`:

| Route | Purpose |
|-------|---------|
| `POST /imports` | Start an action (typed body if you gave an input type). |
| `GET /imports/:id` | Current state. `?wait=N` blocks until the action finishes or `N` seconds pass. |
| `GET /imports/:id/events` | SSE progress stream. Honours `Last-Event-ID`. |
| `DELETE /imports/:id` | Cancel. |

### Starting: 202, `?wait` and SSE

| Request | Response |
|---------|----------|
| `POST /imports` | `202` with `{id, status, href, eventsHref}` and a `Location` header. |
| `POST /imports?wait=N` | Waits up to `N` seconds. If the action finished, `200` with the full state. Otherwise `202` as above. |
| `POST` with `Accept: text/event-stream` | The response is an SSE stream of that action's events, ending with a terminal event. |

`wait` must be an integer from 0 to 30; anything else is `400`. `wait=0` returns immediately with whatever state exists. The `GET /:id?wait=N` form takes the same values.

If the action is still running when a `POST ?wait` ends, the answer is `202`, not an error. `GET /:id` always answers `200` with the current state. Read `status` in the body: `running`, `done`, `failed` or `cancelled`. A failed action still answers `200`; the failure is in the body.

### The state document

```json
{"id":"...","status":"done","percent":100,"stage":"parsing","steps":["download"],"result":{"rows":1},"error":null}
```

`steps` lists the checkpoints completed so far. `error` is always the fixed text `Action failed` on failure; the real exception is logged server-side (class name only) and never sent to the client.

## Progress over SSE

```bash
curl -N localhost:8080/imports/9f2c4e1a7b3d4c0e8a51d6f0b2c93e44/events
```

```text
id: 1
event: progress
data: {"type":"progress","stage":"downloading","percent":10}

id: 2
event: step_done
data: {"type":"step_done","step":"download"}

id: 3
event: progress
data: {"type":"progress","stage":"parsing","percent":60}

id: 4
event: done
data: {"type":"done","id":"9f2c...","status":"done","percent":100,"steps":["download"],"result":{"rows":1}}
```

Event names: `progress`, `step_done`, `step_cached` (a step replayed from its checkpoint), then exactly one terminal event, `done`, `failed` or `cancelled`. The stream closes after the terminal event. While idle it sends a keep-alive comment every 15 seconds.

To resume a dropped stream, send `Last-Event-ID` with the last id you saw. Jolt replays the events you missed, then continues:

```bash
curl -N localhost:8080/imports/9f2c.../events -H 'Last-Event-ID: 2'
```

Replay keeps the most recent 64 events per action by default (`replayEvents`). If the action is already finished and the events are no longer replayable, you get a single terminal event.

## Cancellation

```bash
curl -X DELETE localhost:8080/imports/9f2c4e1a7b3d4c0e8a51d6f0b2c93e44
```

```json
{"id":"9f2c4e1a7b3d4c0e8a51d6f0b2c93e44","status":"cancelled"}
```

Cancellation is cooperative. The state turns `cancelled` immediately, and the handler thread is interrupted. Check `ctx.isCancelled()` in long loops, and let `InterruptedException` propagate from sleeps and blocking calls. `ctx.step(...)` also throws `InterruptedException` if the action was cancelled before or while the step ran. A `DELETE` on an action that already finished (`done` or `failed`) does not change it; the response reports its stored status.

## ActionContext

| Method | Description |
|--------|-------------|
| `id()` | The action id. |
| `owner()` | The resolved owner, or `null` when no owner function is configured. |
| `progress(stage, percent)` | Clamps `percent` to 0 to 100, saves it and publishes a `progress` event. Ignored once the action is cancelled or finished. |
| `step(name, Type.class, work)` | Runs `work` once and saves its JSON result under `name`. On a later run (after resume) it returns the saved value without calling `work`. `name` must not be blank. |
| `isCancelled()` | `true` after `DELETE`, or when the thread is interrupted. |

Step results are serialised as JSON, so use types the JSON mapper can read back. A step that returns `null` is also checkpointed.

```java
(in, ctx) -> {
    var order = ctx.step("reserve", Reservation.class, () -> inventory.reserve(in));
    var charge = ctx.step("charge", Receipt.class, () -> payments.charge(order));  // not repeated on resume
    ctx.progress("shipping", 80);
    return ctx.step("ship", Shipment.class, () -> shipping.book(order, charge));
}
```

!!! tip
    Make each step safe to repeat if the process dies in the middle of it. A step is only checkpointed after `work` returns, so a crash inside a step re-runs that step.

## Options

`AsyncActionOptions.defaults()` is immutable; each method returns a new copy.

| Option | Default | Meaning |
|--------|---------|---------|
| `store(ActionStore)` | in-memory | Where state and checkpoints live. |
| `maxRunning(int)` | 64 | Maximum concurrent runs. Over the limit the `POST` answers `503` with `Retry-After: 1`. |
| `maxRetained(int)` | 1000 | Finished actions kept in the store. |
| `ttl(Duration)` | 15 minutes | Finished actions older than this are pruned. |
| `owner(Function<Request, String>)` | none | Scope actions to a caller. See below. |
| `replayEvents(int)` | 64 | Events kept per action for `Last-Event-ID` replay. `0` disables replay. |
| `clock(Clock)` | system UTC | Time source for timestamps and pruning. |

Values that must be positive (`maxRunning`, `maxRetained`, `ttl`) throw `IllegalArgumentException` otherwise.

```java
var options = AsyncActionOptions.defaults()
        .maxRunning(8)
        .ttl(java.time.Duration.ofHours(1))
        .owner(req -> req.header("X-User"));
app.action("/reports", ReportInput.class, options, (in, ctx) -> build(in, ctx));
```

## Idempotency keys

Send `Idempotency-Key` (1 to 128 printable ASCII characters, else `400`) on the `POST` so a retried request does not start a second action.

```bash
curl -i -X POST localhost:8080/imports -H 'Idempotency-Key: import-2026-12-05' \
  -H 'Content-Type: application/json' -d '{"source":"s3://bucket/a.csv"}'
```

Repeating the same key returns the existing action instead of starting a new one, with `Idempotency-Replayed: true` and a `Location` header. The status is `200` with the full state if it already finished, or `202` if it is still running. Keys are scoped to the action path and the owner, and they last as long as the action is retained (see `ttl` and `maxRetained`).

!!! note
    The key identifies the action; the request body is not compared on replay. Use a new key for a different job. This is separate from the general `Idempotency` middleware described in the core guides.

## Owner isolation

With `owner(...)` set, every route calls your function to identify the caller:

- If it returns `null`, the request fails with `401`.
- An action is visible only to the owner that created it. Another owner gets `404`, the same answer as for an unknown id, so ids do not leak.
- `ctx.owner()` gives the handler the same value.

Return something stable, such as a subject from a verified token. Do not return a raw, unverified header in production; the `X-User` header above is only for illustration.

## Stores and restarts

`ActionStore.inMemory()` is the default. It is fast and lost on restart.

For durability, use `DbActionStore` from `jolt-db`. It creates the `jolt_actions` and `jolt_action_steps` tables if they are absent.

```java
import in.jolt.AsyncAction;
import in.jolt.AsyncActionOptions;
import in.jolt.db.Db;
import in.jolt.db.DbActionStore;

Db db = Db.open("jdbc:sqlite:app.db");
var options = AsyncActionOptions.defaults().store(DbActionStore.open(db));

AsyncAction<ImportInput, ImportResult> imports =
        AsyncAction.create("/imports", ImportInput.class, options, (in, ctx) -> run(in, ctx));
app.action(imports);
imports.resumePending();   // pick up work that was running when the last process stopped
```

| Method | Behaviour |
|--------|-----------|
| `resume(id)` | Restarts a stored `running` or `failed` action of this endpoint from its saved checkpoints. Returns `false` if the id is unknown, belongs to another endpoint, is already running, or is `done` or `cancelled`. |
| `resumePending()` | Calls `resume` for every stored `running` action of this endpoint that is not active in memory. Returns how many it started. |

On shutdown, running actions are interrupted but not marked `cancelled` or `failed`; they stay `running` in the store. Call `resumePending()` after startup to continue them. Because the handler runs again from the top, completed `step(...)` calls return their saved values and only the unfinished work repeats. Call `resume(id)` on a `failed` action once the cause is fixed.

## Failure semantics

- An exception from the handler marks the action `failed` with `error: "Action failed"`. The message and stack trace are not exposed.
- The action state is never half-written: terminal state is saved to the store before waiters are released.
- Cancelling wins over later completion. If the action is cancelled, a result produced afterwards is discarded.
- A store write error during the terminal save is logged; waiters are still released.

## Testing it

```java
import in.jolt.test.JoltTest;
import java.util.List;
import org.junit.jupiter.api.Test;

class ImportActionTest {
    @Test
    void runsToCompletion() {
        var app = in.jolt.Jolt.create();
        app.action("/imports", ImportInput.class, (in, ctx) -> {
            ctx.progress("parsing", 50);
            return new ImportResult(3);
        });
        var http = JoltTest.of(app);

        String id = (String) http.post("/imports").json(new ImportInput("x")).expect(202).jsonField("id");
        http.get("/imports/" + id + "?wait=5")
                .expect(200)
                .jsonEquals("status", "done")
                .jsonEquals("result.rows", 3);

        var events = http.get("/imports/" + id + "/events").expect(200).events();
        // progress, then done
    }
}
```

`?wait=5` makes the test deterministic without sleeping. See [Testing](testing.md).

## See also

- [Plan and apply](plan-apply.md): previews and confirmation for destructive operations.
- [Streaming, SSE and WebSockets](streaming.md): the `Hub` that carries the events.
- [MCP tools](mcp.md): exposing an action's `POST` route as a tool.
- [Database](database.md): `Db.open` for `DbActionStore`.
