# Testing with JoltTest

`JoltTest` calls your `App` in-process: no socket, no port, no HTTP client. You build a request, send it through the real routing, middleware, validation and error mapping, and assert on the response. Tests are fast and deterministic.

It lives in `jolt-core`, in the package `in.jolt.test`, so there is nothing extra to add. Use JUnit 5 (or any test framework; assertion failures are plain `AssertionError`s).

## A minimal test

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.test.JoltTest;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HelloTest {
    private final App app = build();
    private final JoltTest http = JoltTest.of(app);

    private static App build() {
        App app = Jolt.create();
        app.get("/hello/:name", (req, res) -> res.json(Map.of("greeting", "Hello " + req.param("name"))));
        return app;
    }

    @Test
    void greets() {
        http.get("/hello/Ada")
                .expect(200)
                .jsonEquals("greeting", "Hello Ada");
    }
}
```

Structure your app so a factory method (`Main.create()`) builds it without listening. Production calls `create().listen(...)`; tests call `JoltTest.of(create())`.

## Building a request

`JoltTest.of(app)` returns the client. These methods start a request (`Call`):

`get`, `post`, `put`, `patch`, `delete`, `head`, `options`, or `call(method, path)`. Paths must start with `/` and may carry a query string.

| `Call` method | Effect |
|---------------|--------|
| `header(name, value)` | Sets a request header. |
| `bearer(token)` | `Authorization: Bearer <token>`. |
| `json(value)` | Body from the app's JSON mapper, with `Content-Type: application/json`. |
| `text(string)` | Text body. |
| `body(byte[])` | Raw body. Set `Content-Type` yourself with `header`. |
| `idempotencyKey(key)` | `Idempotency-Key` header. |
| `dryRun()` | `Prefer: dry-run`, to preview a [previewable](plan-apply.md) route. |
| `confirmToken(token)` | `X-Confirm-Token`, to apply a previewed plan. |
| `remoteAddress(addr)` | The peer address the handler sees (default `127.0.0.1`). Useful for rate-limit and trusted-proxy tests. |
| `maxEvents(n)` | End an SSE stream after `n` events (`n` must be positive). |
| `timeout(Duration)` | Give the handler at most this long, then cut the stream and interrupt it (must be positive). |

Send with `expect(status)` (asserts the status, returns the `Result`) or `send()` (no assertion). `expect` also accepts an `HttpStatus`.

```java
http.post("/notes")
        .bearer(token)
        .idempotencyKey("create-note-1")
        .json(Map.of("text", "buy milk"))
        .expect(201);
```

`JoltTest.session()` returns a client with its own cookie jar: cookies the app sets are sent on later calls and removed when expired (`Max-Age=0`). Use it for login flows.

## Asserting on the result

Every assertion returns the `Result`, so you can chain them.

| Method | Meaning |
|--------|---------|
| `status()` / `status(int)` | The status code, or assert it. |
| `header(name)` / `header(name, expected)` | First value of a header (case-insensitive), or assert it. |
| `text()`, `bytes()`, `json(Class)` | The body as text, bytes, or bound to a type. |
| `body(expected)` | Body text equals `expected`. |
| `bodyContains(fragment)` | Body text contains `fragment`. |
| `jsonField(path)` | The value at a dotted path such as `user.tags.0`, or `null` if absent. |
| `jsonHas(path)` | `true` if the path exists, even if its value is JSON `null`. It asserts nothing. |
| `jsonEquals(path, expected)` | Asserts the value at the path. Numbers compare by value (`1` equals `1L`). A missing path fails, even when `expected` is `null`. |
| `problemError(field)` | Asserts `errors.<field>` exists in the JSON error body as non-blank text. |
| `problemError(field, fragment)` | The same, and the message contains `fragment`. |
| `events()` | The Server-Sent Events of a streaming response. |
| `streamError()` | The exception a handler threw after streaming started, else `null`. |

```java
http.post("/notes").json(Map.of("text", " ")).expect(422).problemError("text", "blank");
http.get("/notes").expect(200).jsonHas("items.0.id");
```

### Failure messages

A failing assertion tells you what happened, including the request id and a body excerpt, so you rarely need to rerun with a debugger:

```text
java.lang.AssertionError: POST /notes: expected status <201> but was <422>, requestId=3f9a1c5e7b2d4e60, body={"errors":{"text":"must not be blank"}}
```

- `requestId=` appears when the response has an `X-Request-Id` header (add `RequestId.middleware()` to your app).
- `body=` is an excerpt of at most 512 characters with control characters collapsed. Binary bodies show as `<binary N bytes>`.
- A JSON assertion on a body that is not JSON fails with `body is not valid JSON (status ..., body=...)`.

## Server-Sent Events

`res.sse()` and `res.stream()` are captured in memory. For an endless stream, cap it:

```java
var result = http.get("/ticks").maxEvents(3).expect(200);
List<JoltTest.Event> events = result.events();   // Event(name, data, id)
assertEquals("tick", events.get(0).name());
```

`maxEvents(n)` makes the write after the `n`th event throw `IOException`, as it would for a client that left. If a handler blocks between events, use `timeout(Duration)`. To test resume, send `Last-Event-ID`:

```java
http.get("/jobs/" + id + "/events").header("Last-Event-ID", firstEventId).expect(200).events();
```

WebSocket routes are not exercised by `JoltTest`; they answer `501` here. Test them against a real listener.

## Testing features and capabilities

Register a [Feature](features.md) and test it through HTTP, including its guards:

```java
class TodoFeatureTest {
    private final JoltTest http = JoltTest.of(Main.create());

    @Test
    void writesNeedTheCapability() {
        // the starter's capability defaults the actor; a stricter one would answer 401
        http.post("/todos").json(Map.of("title", "x")).expect(201);
        http.delete("/todos/1").expect(204);
        http.delete("/todos/1").expect(404);
    }

    @Test
    void sealedOutcomesMapToStatuses() {
        http.delete("/todos/abc").expect(400);   // bad path parameter
    }
}
```

For a capability with a real guard, assert both outcomes: no credentials gives the guard's status (`401` or `403`), and valid ones reach the handler.

```java
http.post("/orders").json(order).expect(401);
http.post("/orders").bearer(validToken).json(order).expect(201);
```

Registration rules (duplicate feature names, overlapping paths, unmapped sealed types) are plain exceptions; assert them without a server:

```java
assertThrows(IllegalStateException.class, () -> Jolt.create().feature(new TodoFeature(), new TodoFeature()));
```

## RouteAudit and contract drift in tests

Two checks belong in every project's test suite. They cost one test each.

```java
import in.jolt.Contracts;
import in.jolt.test.RouteAudit;
import java.nio.file.Path;

@Test
void routesFollowTheRules() {
    RouteAudit.of(Main.create())
            .requireCapabilityOnMutations()
            .requireTypedContracts()
            .requireFeatureOwnership()
            .requireProblemJson()
            .assertClean();
}

@Test
void contractsAreUpToDate() {
    Contracts.verify(Main.create(), Path.of("web/api.d.ts"), Path.of("llms.txt"));
}
```

See [Contracts and OpenAPI](contracts.md) for the rules and the drift messages.

## Time and scheduled jobs

Avoid `Thread.sleep` and the wall clock. Pass a controllable clock to the code under test.

`DevClock` is a `java.time.Clock` you can move. `DevClock.of(Clock.fixed(...))` freezes time at a known instant; `advance(Duration)`, `set(Instant)` and `reset()` shift it. Many components take a `Clock`: `PlanApply.clock(...)`, `AsyncActionOptions.clock(...)`, `Webhooks.clock(...)` and `TtlCache.create(max, ttl, clock)`.

```java
import in.jolt.DevClock;
import in.jolt.PlanApply;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

@Test
void confirmTokenExpires() {
    DevClock clock = DevClock.of(Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    App app = Jolt.create();
    app.use(PlanApply.hmacSha256("0123456789abcdef0123456789abcdef").ttl(Duration.ofSeconds(30)).clock(clock));
    app.post("/op", (req, res) -> res.text("done")).previewable();

    var http = JoltTest.of(app);
    String token = (String) http.post("/op").dryRun().expect(200).jsonField("confirmToken");

    clock.advance(Duration.ofSeconds(31));
    http.post("/op").confirmToken(token).expect(409);
}
```

Scheduled tasks registered with `app.every(...)` and `app.after(...)` (or a feature's `ctx.every(...)`) normally run only after `listen`. In a test, run one directly:

```java
App app = Jolt.create();
AtomicInteger runs = new AtomicInteger();
app.every("cleanup", Duration.ofMinutes(10), runs::incrementAndGet);

app.runTask("cleanup");           // runs once, now, on the calling thread
assertEquals(1, runs.get());
assertEquals(List.of("cleanup"), app.taskNames());
```

`runTask` works whether or not the app is listening. An unknown name throws `IllegalArgumentException`, a task that is already running throws `IllegalStateException`, and an exception thrown by the task is rethrown to your test.

## Deterministic concurrency tips

Flaky tests usually come from sleeping and hoping. Instead:

- Use latches and barriers (`CountDownLatch`, `CyclicBarrier`) to line threads up at a known point, and `await` them with a timeout so a bug fails the test instead of hanging it.
- Prefer waits the framework gives you: `GET /actions/:id?wait=5` blocks until an [async action](async-actions.md) finishes, and returns as soon as it does.
- Cap streams with `maxEvents` or `timeout` so a test cannot hang on an endless handler.
- Drive time with `DevClock`, not `sleep`.
- To test a race, start both calls from a barrier, then assert on the end state (only one winner, a `409` for the loser), not on timing.
- When a test needs a background thread to reach a state, wait on a latch the code counts down, not on a delay.

```java
@Test
void onlyOneConfirmWins() throws Exception {
    // ... obtain `token` from a dry run, then:
    CyclicBarrier barrier = new CyclicBarrier(2);
    try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
        var a = pool.submit(() -> { barrier.await(); return http.post("/once").confirmToken(token).send().status(); });
        var b = pool.submit(() -> { barrier.await(); return http.post("/once").confirmToken(token).send().status(); });
        var statuses = java.util.List.of(a.get(5, java.util.concurrent.TimeUnit.SECONDS),
                                         b.get(5, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(statuses.contains(200) && statuses.contains(409));
    }
}
```

## See also

- [Contracts and OpenAPI](contracts.md): `Contracts.verify` and `RouteAudit`.
- [Plan and apply](plan-apply.md): `dryRun()` and `confirmToken()`.
- [Async actions](async-actions.md): `?wait` and SSE progress.
- [Hot swap and the dev plane](dev-plane.md): generating a `JoltTest` method from a captured request.
