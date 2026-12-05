# Features and capabilities

A `Feature` is a self-contained vertical slice of your app: its routes, error mappers, health checks, metrics, lifecycle hooks and scheduled tasks live in one class and mount under one base path. A `Capability` is a named guard plus extractor: routes registered through it receive the extracted value (an actor, a principal, a tenant) as a typed handler argument.

Use features to keep a growing app modular. Use capabilities and sealed outcomes when you want the compiler and the startup checks to prove that routes are guarded and that every result maps to an HTTP status.

## A minimal feature

This is the `TodoFeature` from `jolt-starter`. It is the running example for this page.

```java
package app;

import in.jolt.Capability;
import in.jolt.Feature;
import in.jolt.FeatureContext;
import in.jolt.OutcomeMap;
import in.jolt.Reply;
import in.jolt.Validate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class TodoFeature implements Feature {

    public record NewTodo(String title) {}

    public record Todo(int id, String title) {}

    public record TodoList(List<Todo> items) {}

    public sealed interface DeleteOutcome permits DeleteOutcome.Deleted, DeleteOutcome.NotFound {
        record Deleted() implements DeleteOutcome {}

        record NotFound(String error) implements DeleteOutcome {}
    }

    private final ConcurrentHashMap<Integer, Todo> todos = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger();

    @Override
    public String name() {
        return "todos";
    }

    @Override
    public String basePath() {
        return "/todos";
    }

    @Override
    public void register(FeatureContext ctx) {
        Capability<String> writeCap =
                Capability.of(
                        "todos.write",
                        req ->
                                Optional.ofNullable(req.header("X-Actor"))
                                        .filter(s -> !s.isBlank())
                                        .orElse("local"));

        OutcomeMap<DeleteOutcome> deleteOutcomes =
                OutcomeMap.of(DeleteOutcome.class)
                        .onNoContent(DeleteOutcome.Deleted.class)
                        .on(DeleteOutcome.NotFound.class, 404)
                        .build();

        var routes = ctx.routes();
        routes.get("/", p -> new TodoList(List.copyOf(todos.values())))
                .returns(TodoList.class)
                .tool("List all todos");

        routes.scoped(
                writeCap,
                sr -> {
                    sr.post(
                                    "/",
                                    NewTodo.class,
                                    (actor, p, body) -> {
                                        Validate.check(rules -> rules.notBlank("title", body == null ? null : body.title()));
                                        var todo = new Todo(ids.incrementAndGet(), body.title());
                                        todos.put(todo.id(), todo);
                                        return Reply.created(todo);
                                    })
                            .returns(Todo.class)
                            .tool("Create a todo");

                    sr.delete(
                                    "/:id",
                                    deleteOutcomes,
                                    (actor, p) -> {
                                        int id = p.param("id", int.class);
                                        if (todos.remove(id) == null) {
                                            return new DeleteOutcome.NotFound("Todo " + id + " not found");
                                        }
                                        return new DeleteOutcome.Deleted();
                                    })
                            .tool("Delete a todo by id");
                });
    }
}
```

Mount it on the app:

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.JoltConfig;

public class Main {
    public static App create() {
        var app = Jolt.create(JoltConfig.defaults().problemJson(true));
        app.feature(new TodoFeature());
        app.exposeRoutes();
        app.exposeAgentMap("Todos API");
        return app;
    }

    public static void main(String[] args) {
        create().listen(8080).closeOnShutdown();
    }
}
```

Routes registered on `ctx.routes()` are relative to `basePath()`. The list route above answers `GET /todos`, create answers `POST /todos`, and delete answers `DELETE /todos/:id`.

## The Feature interface

| Method | Meaning |
|--------|---------|
| `name()` | Unique identifier, must match `[a-z][a-z0-9_-]{0,63}`. |
| `basePath()` | Route prefix, must start with `/` and must not contain `..`. A trailing `/` is trimmed. |
| `migrationsPath()` | Optional (default `null`). A folder of this feature's SQL migrations, recorded in `FeatureInfo`. See [Migrations](migrations.md). |
| `register(FeatureContext ctx)` | Called once when you pass the feature to `app.feature(...)`. |

`app.feature(Feature...)` accepts several features at once. `app.features()` returns a `List<FeatureInfo>` (`name`, `basePath`, `migrationsPath`, `routes`) in registration order.

## FeatureContext

`FeatureContext` is the only thing a feature touches. Everything you register on it is isolated to the feature and namespaced automatically.

| Method | What it does |
|--------|--------------|
| `name()`, `basePath()` | The feature's name and normalised base path. |
| `routes()` | A dedicated `Router`. Everything on it mounts under `basePath()`. |
| `onError(Class<E>, mapper)` | Feature-owned exception mapper. Accepts `e -> Reply` or `(e, req) -> Reply`. Fails if another feature already owns the exception type. |
| `health(name, Supplier<Boolean>[, Duration])` | Health check reported as `<feature>.<name>`. Default timeout is 2 seconds. |
| `counter(name, help[, labels])` | Counter named `<feature>_<name>` (`-` in the feature name becomes `_`). Returns the counter. |
| `gauge(name, help[, labels], LongSupplier)` | Gauge named `<feature>_<name>`. |
| `onStart`, `onDraining`, `onStop`, `lifecycle(start, stop)` | Lifecycle hooks, same meaning as on `App`. |
| `every(taskName, Duration, Runnable)` | Repeating task named `<feature>.<taskName>`. |
| `after(taskName, Duration, Runnable)` | One-shot task named `<feature>.<taskName>`. |

A partial `register` body that uses most of them (`hub`, `purgeOld` and `TodoLockedException` stand for your own code):

```java
@Override
public void register(FeatureContext ctx) {
    var created = ctx.counter("created_total", "Todos created");   // metric: todos_created_total
    ctx.gauge("open", "Open todos", () -> todos.size());           // metric: todos_open
    ctx.health("store", () -> todos.size() < 10_000);             // check:  todos.store
    ctx.every("purge", java.time.Duration.ofMinutes(10), this::purgeOld); // task: todos.purge
    ctx.onDraining(() -> hub.closeAll());                          // pre-drain: close SSE streams
    ctx.onError(TodoLockedException.class, e -> Reply.status(423, e.getMessage()));

    ctx.routes().get("/", p -> new TodoList(List.copyOf(todos.values())))
            .returns(TodoList.class);
}
```

`onDraining` runs after the server stops accepting connections and before in-flight requests drain. It is the right place to close long-lived SSE streams so shutdown is not held up. See [Lifecycle](lifecycle.md) for ordering details and [Observability](observability.md) for metrics and health output.

### Registration is atomic

`FeatureContext` stages your health checks, metrics, hooks, tasks and error mappers and only applies them when `register` returns and every validation has passed. If `register` throws, or a check fails, nothing from that feature is left behind on the app, and you can fix the problem and register again.

## Boot-time validation

`app.feature(...)` validates eagerly, so mistakes surface when the app is built, not on the first request.

| Problem | Result |
|---------|--------|
| Name does not match `[a-z][a-z0-9_-]{0,63}` | `IllegalArgumentException` |
| `basePath` does not start with `/`, or contains `..` | `IllegalArgumentException` |
| Duplicate feature name | `IllegalStateException`: `Duplicate feature name: <name>` |
| `basePath` overlaps another feature | `IllegalStateException`. Equal paths, a parent and child (`/api` and `/api/billing`), and a root `/` feature all overlap. |
| A route (method plus path) collides with an existing app route or another route in the feature | `IllegalStateException`: `Route collision for GET /todos/...` |
| `onError(T)` for a type another feature owns | `IllegalStateException` |
| Duplicate health, task or metric name inside a feature, or blank names | `IllegalStateException` or `IllegalArgumentException` |

Paths that merely share a string prefix, such as `/api/billing` and `/api/billing2`, do not overlap. Only equal paths and paths nested by a `/` boundary do.

!!! warning
    The overlap check compares features only. A feature with `basePath` `/` collides with every other feature, so use it for a single-feature app.

## Capabilities

`Capability<C>` pairs a guard with an extractor:

```java
// name only: no guard, just extract a value
Capability<String> actor = Capability.of("todos.write", req -> req.header("X-Actor"));

// guard and extractor
Capability<Caller> caller = Capability.of(
        "caller",
        (req, res, next) -> {
            String id = req.header("X-Caller");
            if (id == null) {
                throw new HttpException(401, "Missing X-Caller");
            }
            req.attr("caller", new Caller(id));
            next.run();
        },
        req -> (Caller) req.attr("caller"));
```

- The guard is a normal `Middleware`. It runs before the handler and can reject the request by throwing or by responding without calling `next.run()`. When it does not call `next`, the extractor and the handler never run.
- The extractor runs after the guard passes. It may throw. If it returns `null`, the request fails with `IllegalStateException` (a 500), so return a real value.
- The name must not be blank. It shows up in `RouteSpec.capability()`, in `[auth:<name>]` tags in `llms.txt` and `x-jolt-capability` in OpenAPI.

For ready-made capabilities backed by JWTs, see [Authentication](auth.md): `JwtAuth` provides `capability()`, `roleCapability(...)` and `allRolesCapability(...)`, each a `Capability<Principal>`.

### Refining a capability

`refine(subName, extraGuard)` returns a new capability that runs this capability's guard first, then the extra guard, and keeps the same extractor. The name becomes `parent:sub`.

```java
Capability<String> admin = actor.refine("admin", (req, res, next) -> {
    if (!"admin".equals(req.header("X-Role"))) {
        throw new HttpException(403, "Admins only");
    }
    next.run();
});
// admin.name() is "todos.write:admin"
```

## Scoped routes

`router.scoped(capability, sr -> ...)` hands you a `ScopedRouter<C>`. Every route registered on it runs the capability's guard, extracts `C`, and passes it as the first handler argument. An overload takes a path prefix: `router.scoped("/admin", capability, sr -> ...)`. `App` is a `Router`, so you can call `app.scoped(...)` directly too.

```java
ctx.routes().scoped(writeCap, sr -> {
    sr.get("/mine", (actor, p) -> mineFor(actor));                         // Read: (cap, params)
    sr.post("/", NewTodo.class, (actor, p, body) -> create(actor, body));  // Write: (cap, params, body)
    sr.delete("/:id", (actor, p) -> remove(p.param("id", int.class)));     // Run: void, answers 204
    sr.get("/raw", (actor, req, res) -> res.text("hello " + actor));       // Raw: (cap, req, res)
});
```

Handler shapes live in `ScopedHandler`:

| Interface | Signature | Result |
|-----------|-----------|--------|
| `ScopedHandler.Read<C, O>` | `O apply(C cap, Params params)` | Serialised like a normal route result (value, `Reply`, or `null`). |
| `ScopedHandler.Write<C, I, O>` | `O apply(C cap, Params params, I body)` | Same, with the JSON body bound to `I`. |
| `ScopedHandler.Run<C>` | `void run(C cap, Params params)` | `DELETE` only. Answers 204. |
| `ScopedHandler.Raw<C>` | `void handle(C cap, Request req, Response res)` | You write the response. |

Because the capability value is the first parameter, a handler that needs the actor can only be written inside a scope. There is no way to call the extractor from outside it. That is the compile-time half of the guarantee. The startup half is `RouteAudit.requireCapabilityOnMutations()`, which fails the build if a `POST`, `PUT`, `PATCH` or `DELETE` route was registered outside any scope. See [Contracts](contracts.md#routeaudit).

`ScopedRouter` also has `returns(Class)`, `tool(String)` and `previewable()`. Each applies to the route registered just before it and throws `IllegalStateException` if there is none.

### Nested scopes

`sr.scoped(inner, ir -> ...)` opens a scope that runs the outer guard first, then the inner guard, and extracts the inner value.

```java
ctx.routes().scoped(actor, sr -> {
    sr.get("/mine", (who, p) -> mineFor(who));
    sr.scoped(adminCap, ar ->
            ar.delete("/:id", (adminUser, p) -> purge(p.param("id", int.class))));
});
```

The nested route records the capability name `todos.write:<inner name>`.

## Sealed outcomes

A route that can end in several ways should return a sealed type, not throw. `OutcomeMap` maps every permitted leaf subtype to an HTTP status and is checked when you call `build()`.

```java
sealed interface DeleteOutcome permits Deleted, NotFound {}
record Deleted() implements DeleteOutcome {}
record NotFound(String error) implements DeleteOutcome {}

OutcomeMap<DeleteOutcome> outcomes =
        OutcomeMap.of(DeleteOutcome.class)
                .onNoContent(Deleted.class)   // 204, no body
                .on(NotFound.class, 404)      // 404 with the record serialised as JSON
                .build();
```

| Builder method | Meaning |
|----------------|---------|
| `OutcomeMap.of(Class)` | The type must be sealed, else `IllegalArgumentException`. |
| `.on(type, status)` | Status 200-599, except 204 and 304. Statuses below 200, 204 and 304 throw `IllegalArgumentException`. |
| `.onNoContent(type)` | Maps to 204 and writes no body. |
| `.build()` | Verifies every permitted leaf subtype is mapped (directly or through a mapped supertype). Otherwise throws `IllegalStateException`: `Unmapped outcome(s) for DeleteOutcome: NotFound`. |

Mapping a type that is not a subtype of the sealed type, or mapping the same type twice, throws `IllegalArgumentException`.

Pass the map to a route that takes outcomes. Both `Router` and `ScopedRouter` accept it:

```java
sr.delete("/:id", outcomes, (actor, p) -> {
    // return any DeleteOutcome subtype
    return new Deleted();
});
```

When a handler returns `null` for an outcome route, the response is 204. Adding a new subtype to the sealed interface makes `build()` throw until you map it, which is how exhaustiveness is enforced when the app starts. The outcomes also feed [contracts](contracts.md): OpenAPI `responses`, the `[outcomes:...]` tag in `llms.txt`, and a `...Result` union type in the generated TypeScript client.

With `problemJson(true)` in the config, outcomes mapped to 4xx and 5xx statuses are formatted as RFC 9457 problem documents.

## Testing it

```java
import in.jolt.test.JoltTest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TodoFeatureTest {
    private final JoltTest http = JoltTest.of(Main.create());

    @Test
    void createsAndDeletes() {
        http.get("/todos").expect(200).jsonEquals("items", List.of());
        http.post("/todos").json(Map.of("title", "learn Jolt")).expect(201);
        http.delete("/todos/1").expect(204);
        http.delete("/todos/1").expect(404);
        http.delete("/todos/abc").expect(400);
    }

    @Test
    void rejectsBlankTitle() {
        http.post("/todos").json(Map.of("title", "  ")).expect(422).problemError("title");
    }
}
```

Registration-time rules are plain Java exceptions, so you can test them without a server:

```java
assertThrows(IllegalStateException.class,
        () -> Jolt.create().feature(new TodoFeature(), new TodoFeature()));
```

See [Testing](testing.md) for `JoltTest` and `RouteAudit`.

## See also

- [Contracts and OpenAPI](contracts.md): generated clients, `llms.txt` and drift checks that read features, capabilities and outcomes.
- [Authentication](auth.md): JWT capabilities.
- [Migrations](migrations.md): feature-owned, namespaced migrations.
- [Lifecycle and scheduled tasks](lifecycle.md)
- [MCP tools](mcp.md): `.tool(...)` on feature routes.
