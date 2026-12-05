# MCP tools

The `jolt-mcp` module exposes selected routes to AI agents as [Model Context Protocol](https://modelcontextprotocol.io) tools. You tag a route with `.tool("description")`, call `Mcp.expose(...)` once, and any MCP client can list those routes as tools and call them. Tool calls run through your app's normal routing, middleware, validation and error mapping, so the agent gets the same behaviour and the same guards as an HTTP client.

Nothing is exposed until you call `Mcp.expose`, and only routes you tagged become tools.

## Install

=== "Maven"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-mcp</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

=== "Gradle"

    ```kotlin
    implementation("io.github.thiru-1074:jolt-mcp:0.6.0")
    ```

## A minimal example

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.mcp.Mcp;
import in.jolt.mcp.McpOptions;
import java.util.List;

public class Main {
    record NewNote(String text) {}

    record Note(int id, String text) {}

    record NoteList(List<Note> items) {}

    public static void main(String[] args) {
        App app = Jolt.create();

        app.get("/notes", p -> new NoteList(List.of(new Note(1, "hello"))))
                .returns(NoteList.class)
                .tool("List all notes");

        app.post("/notes", NewNote.class, (p, body) -> new Note(2, body.text()))
                .returns(Note.class)
                .tool("Create a note");

        Mcp.expose(app, "/mcp", McpOptions.defaults().name("notes"));

        app.listen(8080).closeOnShutdown();
    }
}
```

The endpoint is `POST /mcp`, speaking JSON-RPC 2.0 over Streamable HTTP. A `GET` to it answers `405`. Notifications (messages without an `id`) are acknowledged with `202`.

## Tagging routes

`.tool("description")` follows a route registration on `Router`, `App`, or `ScopedRouter`. It throws `IllegalStateException` if no route was registered just before it. The description is what the agent reads to decide whether to call the tool, so write it for that reader.

Routes registered by `app.action(...)` can be tagged too; the `POST` route is the tool. See [Async actions](async-actions.md).

For tools that come from a [Feature](features.md) or a capability scope, Jolt appends `[feature:<name>]` and `[auth:<capability>]` to the description so agents can tell where a tool lives and what it requires.

### Tool names

Names are derived from the method and path: lowercase method, then each path segment with non-alphanumerics removed, joined by `_`. A duplicate gets a numeric suffix.

| Route | Tool name |
|-------|-----------|
| `GET /notes` | `get_notes` |
| `POST /notes` | `post_notes` |
| `DELETE /notes/:id` | `delete_notes_id` |

## tools/list

`tools/list` returns one entry per tagged route, with:

- `name` and `description`.
- `inputSchema`: a JSON Schema object with
    - one required string property per path parameter (`id` for `/notes/:id`),
    - `query`: an object for query parameters,
    - `body` for `POST`, `PUT` and `PATCH`: the JSON Schema of the route's typed input when you declared one (and `body` is then required), otherwise a plain object,
    - `dryRun` and `confirmToken` for [previewable](plan-apply.md) routes.
- `outputSchema`, when the route's response is a single JSON object type: from `.returns(Type.class)`, or from the success type of an `OutcomeMap` when it has exactly one 2xx body type. It is omitted for arrays, several success types, and untyped routes.
- `annotations`, derived from the HTTP method:

| Method | `readOnlyHint` | `destructiveHint` | `idempotentHint` | `openWorldHint` |
|--------|----------------|-------------------|------------------|-----------------|
| `GET`, `HEAD` | true | false | true | false |
| `PUT` | false | false | true | false |
| `DELETE` | false | true | true | false |
| `POST`, `PATCH` | false | false | false | false |

An abbreviated `tools/list` result for `POST /notes`:

```json
{
  "name": "post_notes",
  "description": "Create a note",
  "inputSchema": {
    "type": "object",
    "properties": {
      "query": {"type": "object", "description": "Query parameters"},
      "body": {"type": "object", "properties": {"text": {"type": "string"}}, "description": "JSON request body"}
    },
    "required": ["body"]
  },
  "outputSchema": {"type": "object", "properties": {"id": {"type": "integer"}, "text": {"type": "string"}}},
  "annotations": {"readOnlyHint": false, "destructiveHint": false, "idempotentHint": false, "openWorldHint": false}
}
```

The schema details shown here are illustrative; the exact JSON Schema comes from your record types.

## tools/call

```bash
curl -s localhost:8080/mcp -H 'Content-Type: application/json' -d '{
  "jsonrpc": "2.0", "id": 1, "method": "tools/call",
  "params": {"name": "post_notes", "arguments": {"body": {"text": "buy milk"}}}
}'
```

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "content": [{"type": "text", "text": "{\"id\":2,\"text\":\"buy milk\"}"}],
    "isError": false,
    "structuredContent": {"id": 2, "text": "buy milk"}
  }
}
```

Jolt builds an internal request from `name` and `arguments` and runs it through the app's dispatcher:

- Path parameters come from arguments of the same name. A missing parameter, one containing `/`, or one with control characters is an invalid-params error (`-32602`).
- `query` becomes the URL-encoded query string.
- `body` is sent as JSON.
- Only the `Authorization` and `Cookie` headers of the MCP request are forwarded to the internal call.
- `content[0].text` is the response body. `structuredContent` is added when a successful response body is a JSON object. Arrays and plain text appear only in `content`.

An unknown tool name is `-32602` (`Unknown tool`). An unknown JSON-RPC method is `-32601`. Unparseable JSON is `-32700`.

### Errors

HTTP errors are returned as a tool result with `isError: true`, and the text is `HTTP <status>: <body>`. The body is exactly what an HTTP client would get, after your `onError` mappers and `problemJson` setting.

```json
{
  "result": {
    "content": [{"type": "text", "text": "HTTP 422: {\"errors\":{\"text\":\"must not be blank\"}}"}],
    "isError": true
  }
}
```

The agent sees per-field validation errors and can fix its next call. Unmapped exceptions give a generic 500 with no internal details, as over HTTP.

## Origins and authentication

Two settings protect the endpoint:

```java
import in.jolt.auth.JwtAuth;   // from the jolt-auth module

JwtAuth jwt = JwtAuth.hs256(System.getenv("JWT_SECRET"));

Mcp.expose(app, "/mcp", McpOptions.defaults()
        .name("notes")
        .allowOrigins("https://app.example.com")
        .auth(jwt.middleware()));
```

| Option | Default | Behaviour |
|--------|---------|-----------|
| `allowOrigins(String...)` | none | A request with an `Origin` header that is not in the list is rejected with `403`. Requests without an `Origin` header always pass, which is how non-browser clients such as Claude Code connect. |
| `auth(Middleware)` | none | Runs before the MCP handler. Throw `HttpException(401, ...)` or respond to refuse the request. |
| `name(String)` | `jolt` | The server name reported in `initialize`. |
| `exposeResources()` | off | Enables resources, below. |

The origin check exists to stop a web page in a user's browser from driving your tools (DNS rebinding and cross-site calls). Keep the list as short as possible.

!!! warning
    `auth(...)` protects reaching `/mcp`. It does not replace authorization on the tools themselves. Each tool call re-enters the app, so route-level middleware and `Capability` guards run on the target route using the forwarded `Authorization` and `Cookie`. Put your real auth on the routes, and use `auth(...)` as an extra gate in front of the endpoint.

## Resources

`McpOptions.exposeResources()` adds the `resources` capability to `initialize` and enables `resources/list` and `resources/read` for three read-only documents:

| URI | MIME type | Content |
|-----|-----------|---------|
| `jolt://llms.txt` | `text/markdown` | The agent route map (the same content as `/.well-known/llms.txt`, titled with the server `name`). |
| `jolt://openapi.json` | `application/json` | The OpenAPI document. |
| `jolt://routes` | `application/json` | Route summaries: method, path, tool, feature, capability, previewable. |

Without `exposeResources()`, those methods answer `-32601`. The documents describe your whole route table, not only tools, so enable them only where that is acceptable. See [Contracts](contracts.md).

## Connecting a client

Jolt serves the Streamable HTTP transport: one `POST` endpoint, JSON responses (no server-initiated stream).

### Claude Code

```bash
claude mcp add --transport http notes http://127.0.0.1:8080/mcp
```

Or commit a project-scoped `.mcp.json`:

```json
{
  "mcpServers": {
    "notes": {
      "type": "http",
      "url": "http://127.0.0.1:8080/mcp",
      "headers": { "Authorization": "Bearer ${NOTES_TOKEN}" }
    }
  }
}
```

Drop the `headers` block if your endpoint needs no token.

### MCP Inspector

```bash
npx @modelcontextprotocol/inspector
```

Choose the Streamable HTTP transport, enter `http://127.0.0.1:8080/mcp`, connect, then open the Tools tab.

!!! note
    During development, `jolt-dev` can serve a separate loopback-only MCP endpoint with debugging tools. See [Hot swap and the dev plane](dev-plane.md).

## Security notes

- Expose only what an agent should be able to do. An untagged route cannot be called through MCP, even if it exists over HTTP.
- Treat agents as untrusted callers. Use capabilities for authorization, validate input (the `inputSchema` is advice, not enforcement), and prefer `OutcomeMap` for domain errors.
- For destructive tools, mark routes `.previewable()` and set `requireConfirmation()` so the agent must preview first. See [Plan and apply](plan-apply.md).
- Bind to loopback or put the endpoint behind TLS and real authentication. Anyone who can reach `/mcp` and pass `auth(...)` can call every tagged tool.
- Tool errors come back as text the model reads. Do not put secrets in error messages.

## Testing it

You can test MCP calls over a real listener, because the endpoint is an ordinary `POST` route. Calling the routes directly with `JoltTest` is usually enough, and `RouteAudit` can check that every mutating route has a capability:

```java
import in.jolt.test.JoltTest;
import org.junit.jupiter.api.Test;

class McpEndpointTest {
    @Test
    void listsTools() {
        var app = Main.create();   // your factory, with Mcp.expose already applied
        JoltTest.of(app)
                .post("/mcp")
                .json(java.util.Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list"))
                .expect(200)
                .bodyContains("post_notes");
    }
}
```

## See also

- [Features and capabilities](features.md): `[feature:...]` and `[auth:...]` tags come from here.
- [Plan and apply](plan-apply.md): `dryRun` and `confirmToken`.
- [Async actions](async-actions.md): long-running tools.
- [Contracts and OpenAPI](contracts.md)
