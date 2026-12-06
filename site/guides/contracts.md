# Contracts and OpenAPI

Jolt generates client and agent-facing contracts from the routes you actually registered: a TypeScript fetch client, an `llms.txt` route map and an OpenAPI 3.1 document. Because they are derived from the live `App`, they cannot drift from the code, and a test can fail the build when a committed copy goes stale.

## What the generators read

Contracts are built from route specs. A route contributes types only when you declare them:

- `.returns(Type.class)` after a route records the response body type.
- A typed body (`post("/", NewTodo.class, ...)`) records the input type.
- An `OutcomeMap` records one response per status.
- `.tool("...")`, a `Capability` scope, a `Feature` and `.previewable()` add the description, auth, feature and preview tags.

Routes under `/_jolt/` and `/.well-known/` are internal and are left out of the TypeScript client and `llms.txt`.

## Quick start

Generate all three from the starter app (`Main.create()` returns an `App`):

```java
import in.jolt.App;
import in.jolt.Contracts;
import java.nio.file.Files;
import java.nio.file.Path;

public class EmitContracts {
    public static void main(String[] args) throws Exception {
        App app = app.Main.create();
        Contracts.write(app, Path.of("web/src/api.d.ts"), Path.of("llms.txt"));
        Files.writeString(Path.of("openapi.json"), Contracts.openApi(app, "Todos API"));
    }
}
```

| Method | Returns |
|--------|---------|
| `Contracts.typescript(app)` | A zero-dependency, strict TypeScript client as a string. |
| `Contracts.llmsTxt(app)` / `llmsTxt(app, title)` | A compact Markdown route and type map. |
| `Contracts.openApi(app)` / `openApi(app, title)` | OpenAPI 3.1 JSON. |
| `Contracts.write(app, tsOut, llmsOut)` | Writes the TypeScript and `llms.txt` files only when their content changed. Returns `true` if either file was created or updated. A `null` path skips that file. Parent directories are created. |

`Contracts.write` does not write OpenAPI; use `Files.writeString` as above. The default title for `llmsTxt` and `openApi` is `Jolt App`.

### The TypeScript client

The generated file exports `createClient(options)` and a type for every record, enum and sealed type reachable from your routes. Method names come from the verb and path: `GET /todos` becomes `getTodos`, `DELETE /todos/:id` becomes `deleteTodosById`.

```ts
import { createClient } from "./api";

const api = createClient({ baseUrl: "http://localhost:8080", token: () => "demo" });
const list = await api.getTodos();                           // typed TodoList
const created = await api.postTodos({ title: "learn Jolt" }); // typed Todo
```

`ClientOptions` accepts `baseUrl`, a `token()` function (sent as `Authorization: Bearer ...`), extra `headers` and a custom `fetch`. Routes with an `OutcomeMap` return a union of `{ status; data }` shapes, one per mapped status, so the compiler forces you to handle each outcome. Errors that are not mapped throw `{ status, body }`.

### llms.txt

`llms.txt` is a compact map for coding agents:

```text
# Todos API

## Routes
- GET /todos [feature:todos] [out:TodoList] - List all todos
- POST /todos [feature:todos] [auth:todos.write] [in:NewTodo] [out:Todo] - Create a todo
- DELETE /todos/:id [feature:todos] [auth:todos.write] [outcomes:204:Deleted,404:NotFound] - Delete a todo by id

## Types
- ...
```

Each route line carries optional tags in this order: `[feature:<name>]`, `[auth:<capability>]`, `[in:<type>]`, `[outcomes:...]` or `[out:<type>]`, `[previewable]`, then the `.tool(...)` description.

## Serving contracts at runtime

### OpenAPI

`app.openApi()` returns the OpenAPI document as a string. `app.exposeRoutes()` is an opt-in that serves it:

| Endpoint | Content |
|----------|---------|
| `GET /_jolt/routes` | A JSON list of method, path and tool description for every route. |
| `GET /_jolt/openapi.json` | The OpenAPI 3.1 document. |

```bash
curl -s localhost:8080/_jolt/openapi.json
```

```json
{
  "openapi": "3.1.0",
  "info": { "title": "Jolt API", "version": "1.0.0" },
  "paths": {
    "/todos/{id}": {
      "delete": {
        "summary": "Delete a todo by id",
        "x-jolt-capability": "todos.write",
        "x-jolt-feature": "todos",
        "responses": { "204": { "description": "No Content" }, "404": { "description": "Not Found", "content": { "application/json": { "schema": { "...": "..." } } } } }
      }
    }
  }
}
```

The document includes `requestBody` for typed inputs, and `responses` built from the `OutcomeMap` (statuses sharing one code become a `oneOf`) or from `.returns(...)` as a single `200`. Path parameters are listed as `string`. The `.tool(...)` description becomes `summary`.

Jolt adds three extensions to each operation:

| Extension | Value |
|-----------|-------|
| `x-jolt-capability` | The capability name, for example `todos.write` or `parent:sub`. |
| `x-jolt-feature` | The owning feature name. |
| `x-jolt-previewable` | `true` for routes marked `.previewable()`. See [Plan and apply](plan-apply.md). |

!!! warning
    `app.openApi()` and `/_jolt/openapi.json` use the title `Jolt API`, while `Contracts.openApi(app)` defaults to `Jolt App`. Both are valid, but they differ in `info.title`. If you compare a served document with a file, pass the same title to `Contracts.openApi(app, title)` or `Contracts.verifyOpenApi(app, path, title)`.

### The agent map

`app.exposeAgentMap()` serves the `llms.txt` map at `GET /.well-known/llms.txt` as `text/plain`. Overloads accept a title, a `Middleware` guard, or both: `exposeAgentMap(title)`, `exposeAgentMap(guard)`, `exposeAgentMap(title, guard)`. The call is idempotent; the second call is ignored.

```java
app.exposeAgentMap("Todos API");                       // public
app.exposeAgentMap("Todos API", (req, res, next) -> {   // guarded: any Middleware works
    if (!"secret".equals(req.header("X-Docs-Key"))) {
        throw new HttpException(401, "Docs key required");
    }
    next.run();
});
```

!!! note
    The agent map and `/_jolt/openapi.json` list your routes and types. Keep them off public deployments unless you want that, or pass a guard to `exposeAgentMap`. `exposeRoutes()` takes no guard; mount it conditionally.

## Drift tests in CI

Commit the generated files, then fail the build when the live app no longer matches them.

```java
import in.jolt.Contracts;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ContractsDriftTest {
    @Test
    void contractsAreUpToDate() {
        var app = Main.create();
        Contracts.verify(app, Path.of("web/src/api.d.ts"), Path.of("llms.txt"));
        Contracts.verifyOpenApi(app, Path.of("openapi.json"), "Todos API");
    }
}
```

| Method | Behaviour |
|--------|-----------|
| `Contracts.verify(app, tsOut, llmsOut[, title])` | Compares each non-null file to the live output. |
| `Contracts.verifyOpenApi(app, path[, title])` | Compares the OpenAPI file. |

On a mismatch both throw `AssertionError`: `Contract file missing: <path>` if the file does not exist, or `Contract drift detected in <path>:` followed by a line diff (`- 12: disk line` / `+ 12: live line`). Line endings are normalised, so `\r\n` and `\n` compare equal. The diff is bounded, with a trailing `... (N more lines differ)` when it is long.

To fix drift, re-run your emit step (or `Contracts.write`) and commit the result. The `llms.txt` check uses the title you pass, and the default is `Jolt App`, so a file written with `Contracts.write` (which uses the default title) verifies with `verify(app, ts, llms)`.

During development, `jolt-dev` can regenerate the TypeScript and `llms.txt` files on every reload with `HotSwapOptions.emitContracts(ts, llms)`. See [Hot swap and the dev plane](dev-plane.md).

## RouteAudit

`RouteAudit` (package `in.jolt.test`) checks structural rules over `app.routeSpecs()`. Every rule is opt-in. Routes under `/_jolt/` and `/.well-known/` are exempt.

```java
import in.jolt.test.RouteAudit;

@Test
void routesFollowTheRules() {
    RouteAudit.of(Main.create())
            .requireCapabilityOnMutations()
            .requireTypedContracts()
            .requireFeatureOwnership()
            .requireProblemJson()
            .assertClean();
}
```

| Rule | Fails when |
|------|-----------|
| `requireCapabilityOnMutations(allow...)` | A `POST`, `PUT`, `PATCH` or `DELETE` route has no `Capability` scope. |
| `requireTypedContracts(allow...)` | A route has neither `.returns(...)` nor an `OutcomeMap`. A `DELETE` with no typed body is exempt. |
| `requireFeatureOwnership(allow...)` | A route does not belong to a registered `Feature`. |
| `requireProblemJson()` | `problemJson(true)` is not set in the config. |

The `allow` arguments are exact paths or prefixes ending in `/*` (for example `"/webhooks/*"`). `violations()` returns the list as strings, and `assertClean()` throws `AssertionError` listing them numbered:

```text
RouteAudit failed with 1 violation(s):
1. POST /legacy/reset: mutating route missing Capability scope
```

## See also

- [Features and capabilities](features.md): where capabilities, outcomes and feature tags come from.
- [MCP tools](mcp.md): the same route specs drive MCP tool schemas.
- [Testing](testing.md)
- [Plan and apply](plan-apply.md)
