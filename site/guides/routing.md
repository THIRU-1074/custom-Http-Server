# Routing

A route is an HTTP method, a path pattern and a handler. You register routes on an `App` (or on a `Router` you mount into it) before calling `listen`.

```java
import in.jolt.App;
import in.jolt.Jolt;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create();
        app.get("/hello", (req, res) -> res.text("hi"));
        app.get("/todos/:id", (req, res) -> res.text("todo " + req.param("id")));
        app.listen(8080);
    }
}
```

Register every route before `listen`. Registration methods return the router, so calls chain.

## Methods

`get`, `post`, `put`, `patch`, `delete`, `head` and `options` each take a path and a handler:

```java
app.get("/items", (req, res) -> res.json(items));
app.post("/items", (req, res) -> res.status(201).json(req.body(Item.class)));
app.put("/items/:id", (req, res) -> res.text("replaced " + req.param("id")));
app.patch("/items/:id", (req, res) -> res.text("patched " + req.param("id")));
app.delete("/items/:id", (req, res) -> res.status(204));
```

A plain handler is `(Request req, Response res)` and may throw any exception. Nothing is sent until the handler returns; if it sets nothing, the response is `200` with an empty body.

## Path patterns

| Pattern | Matches | Value |
|---|---|---|
| `/users` | exactly `/users` | none |
| `/users/:id` | `/users/42`, `/users/ada` | `req.param("id")` |
| `/users/:id(\d+)` | digits only (regex, whole segment; write it as `"\\d+"` in a Java string) | `req.param("id")` |
| `/files/:name?` | `/files` and `/files/a.txt` | `req.param("name")`, `null` when absent |
| `/static/*` | any path under `/static/` | `req.param("*")` is the rest of the path |

Rules:

- Precedence is static segment, then constrained parameter (in registration order), then plain parameter, then wildcard. `/users/me` wins over `/users/:id`.
- A constraint is a regular expression and must match the whole segment. A miss falls through to the next candidate, then to `404`.
- The `*` wildcard must be the last segment.
- A bad regex, duplicate parameter names, or `/files/:name?` registered next to `/files` throws `IllegalArgumentException` at registration.

```java
app.get("/users/me", (req, res) -> res.text("me"));
app.get("/users/:id(\\d+)", (req, res) -> res.text("user #" + req.param("id")));
app.get("/users/:name", (req, res) -> res.text("name " + req.param("name")));
app.get("/files/*", (req, res) -> res.text("file " + req.param("*")));
```

## Path and query parameters

`req.param(name)` and `req.query(name)` return a `String`, or `null` when absent. Typed overloads convert the value for you:

```java
long id = req.param("id", Long.class);
int page = req.query("page", int.class, 1);   // 1 when ?page is absent
boolean all = req.query("all", Boolean.class, false);
```

Supported types are `String`, the primitives and their wrappers, `UUID`, `Instant`, `LocalDate` and enums (matched by name, ignoring case). A malformed value is a `400` that names the parameter (`Invalid path parameter 'id': expected Long`). A missing value for a primitive with no fallback is a `400` too (`Missing parameter id`). An unsupported type throws `IllegalArgumentException`.

Repeated query parameters:

```java
List<String> genres = req.queryAll("genre");          // all values in order, empty if absent
List<Long> ids = req.queryAll("id", Long.class);      // 400 if any value is malformed
Map<String, String> first = req.query();              // first value of each parameter
```

!!! note
    These same methods exist on `Params`, the object that typed handlers receive.

## Typed handlers

A typed handler skips `Request` and `Response`. It takes `Params`, plus the parsed body for writes, and returns the result:

```java
record NewTodo(String title) {}
record Todo(int id, String title) {}

app.get("/todos/:id", p -> service.get(p.param("id", int.class)));

app.post("/todos", NewTodo.class, (p, in) -> Reply.created(service.add(in.title())));

app.put("/todos/:id", Todo.class, (p, in) -> service.replace(p.param("id", int.class), in));

app.post("/todos/:id/archive", p -> service.archive(p.param("id", int.class)));

app.delete("/todos/:id", p -> service.remove(p.param("id", int.class)));
```

What the result means:

| Returned value | Response |
|---|---|
| any object, record, `Map`, `List` | `200` with the value as JSON |
| `null` | `204`, no body |
| `Reply.created(obj)` | `201` with JSON |
| `Reply.status(code, obj)` | that status with JSON (`1xx`, `204` and `304` cannot have a body) |

`delete` with a typed handler is `Typed.Run`: it returns nothing and always answers `204`. A body that is missing or not valid for the input class is a `400`. Handlers may throw; see [Validation and errors](errors.md).

Handlers can also return a sealed outcome mapped by an `OutcomeMap`, or run behind a `Capability`; both are covered in [Features and capabilities](features.md).

## Route-level middleware

Pass one or two middleware before the handler. They run in order and stop the chain by not calling `next.run()`:

```java
app.get("/admin/stats", auth, (req, res) -> res.json(stats()));
app.post("/orders", auth, audit, (req, res) -> res.status(201).json(order(req)));
app.post("/orders", auth, NewOrder.class, (p, in) -> Reply.created(place(in)));
```

Combine more than two with `Middleware.then`: `auth.then(audit).then(limit)`. See [Middleware](middleware.md).

## Routers and mounting

A `Router` is a bag of routes you build elsewhere and mount under a prefix. This is how you group routes.

```java
Router api = new Router();
api.get("/users", (req, res) -> res.json(users));
api.get("/users/:id", p -> users.get(p.param("id", int.class)));

app.use("/api", api);   // GET /api/users and GET /api/users/42
```

- The longest matching prefix wins when several routers are mounted.
- Middleware registered on the router runs only for its routes; middleware registered with `app.use(prefix, mw)` runs for everything under the prefix.
- A router can mount other routers, so groups nest.

### Route modules

A `RouteModule` packages a group of routes so that your services stay free of HTTP types:

```java
public final class TodoModule implements RouteModule {
    private final TodoService service;

    public TodoModule(TodoService service) {
        this.service = service;
    }

    @Override
    public void register(Router r) {
        r.get("/", p -> service.list());
        r.get("/:id", p -> service.get(p.param("id", int.class)));
        r.post("/", NewTodo.class, (p, in) -> Reply.created(service.add(in.title())));
    }
}

app.module("/todos", new TodoModule(service));
```

`module(prefix, module)` registers the module on a new router mounted at `prefix`. `module(module)` registers it directly.

For larger apps, prefer a [`Feature`](features.md): it adds a name, ownership checks and per-feature health, metrics and migrations on top of a router.

## 404, 405, HEAD and OPTIONS

| Request | Result |
|---|---|
| Path matches no route | `404`, body `No route GET /usrs, did you mean GET /users?` (the hint appears when a close route exists) |
| Path matches, method does not | `405` with an `Allow` header listing the methods that exist, empty body |
| `HEAD` and a `GET` route exists | the `GET` handler runs; the body is not sent |
| `HEAD` with its own route | that route runs |
| `OPTIONS` on a known path with no `OPTIONS` route | `204` with `Allow` |

Register an explicit `options` route to answer `OPTIONS` yourself, or use [`Cors`](middleware.md#built-in-middleware) for preflight requests. Error bodies follow your [error format](errors.md) (plain text by default, problem+json when enabled).

## Describing your routes

Tag a route so tools can describe it:

```java
app.get("/todos/:id", p -> service.get(p.param("id", int.class)))
        .returns(Todo.class)                     // response type for contracts and OpenAPI
        .tool("Fetch a todo by id");             // exposes the route as an MCP tool
```

- `.returns(Class)` records the response body type. It applies to the most recently registered route and throws `IllegalStateException` if there is none.
- `.tool(description)` marks the most recent route as an MCP tool when you use `jolt-mcp` (see [MCP tools](mcp.md)). Only tagged routes are exposed.
- `.previewable()` marks a route for [plan and apply](plan-apply.md).

### Listing routes

```java
List<Route> routes = app.routes();   // Route(method, path, tool)
app.exposeRoutes();                  // opt-in
```

`exposeRoutes()` adds two endpoints:

```bash
curl http://127.0.0.1:8080/_jolt/routes
```

```json
[{"method":"GET","path":"/notes","tool":"List all notes"},{"method":"POST","path":"/notes","tool":"Create a note"}]
```

`GET /_jolt/openapi.json` returns an OpenAPI 3.1 document for the same routes (`app.openApi()` gives you the string). These endpoints are not authenticated. See [Contracts and OpenAPI](contracts.md).

## Testing it

```java
import in.jolt.test.JoltTest;
import org.junit.jupiter.api.Test;

class RoutingTest {

    private final JoltTest http = JoltTest.of(Main.create());

    @Test
    void routesAndErrors() {
        http.get("/hello").expect(200).body("hi");
        http.delete("/hello").expect(405).header("Allow", "GET");
        http.options("/hello").expect(204);
        http.get("/nope").expect(404);
    }
}
```

## See also

- [Requests and responses](requests-responses.md)
- [Middleware](middleware.md)
- [Validation and errors](errors.md)
- [Features and capabilities](features.md)
