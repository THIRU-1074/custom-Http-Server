# Built-in endpoints

Every endpoint Jolt can expose by itself. All are opt-in: a fresh `App` serves none of them, and a request to one that is not enabled gets `404`.

| Endpoint | Method | Enabled by | Guard |
|---|---|---|---|
| [`/_jolt/health`](#_jolthealth) | GET | `app.exposeMetrics()` | none |
| [`/_jolt/metrics`](#_joltmetrics) | GET | `app.exposeMetrics()` | optional, `exposeMetrics(guard)` |
| [`/_jolt/routes`](#_joltroutes) | GET | `app.exposeRoutes()` | none |
| [`/_jolt/openapi.json`](#_joltopenapijson) | GET | `app.exposeRoutes()` | none |
| [`/.well-known/llms.txt`](#well-knownllmstxt) | GET | `app.exposeAgentMap(...)` | optional |
| [MCP endpoint](#mcp-endpoint) | POST, at a path you choose | `Mcp.expose(app, path, options)` (jolt-mcp) | `Origin` allowlist, optional `auth` |
| [AsyncAction routes](#asyncaction-routes) | POST, GET, DELETE, at a path you choose | `AsyncAction.mount(app)` | optional `owner` function |
| [`/_jolt/dev/*`](#dev-plane-endpoints) | various | `HotSwapServer` with `HotSwapOptions` (jolt-dev) | loopback only |

!!! warning
    Introspection endpoints reveal your routes and metrics. `exposeRoutes()` has no guard parameter and `/_jolt/health` is never guarded. Enable them deliberately, and keep them off the public internet or put path-scoped middleware (`app.use(prefix, middleware)`) in front of them.

## /_jolt/health

Enabled by `app.exposeMetrics()` or `app.exposeMetrics(guard)` (the guard applies to `/_jolt/metrics` only). A second call to `exposeMetrics` has no effect.

| Case | Status | Body |
|---|---|---|
| No health checks registered | `200` | `{"status":"UP"}` |
| Checks registered, all pass | `200` | `{"status":"UP","checks":{"db":"UP"}}` |
| Checks registered, any fails | `503` | `{"status":"DOWN","checks":{"db":"DOWN"}}` |

Register checks with `app.health(name, Supplier<Boolean>)` or `app.health(name, check, Duration timeout)` (default timeout 2 seconds). A check passes only by returning `true`; `false`, `null`, a throw or exceeding the timeout marks it `DOWN`. The response never carries error details. `app.healthReport()` returns the same snapshot in code.

## /_jolt/metrics

Enabled by `app.exposeMetrics()` or `app.exposeMetrics(guard)`. Responds `200` with `Content-Type: text/plain; version=0.0.4; charset=utf-8` (Prometheus text format).

Series, in order:

| Series | Type | Meaning |
|---|---|---|
| `jolt_http_requests_total` | counter | Requests by `method` and status class. Counts the status the client actually received, after error mappers. |
| `jolt_http_request_duration_seconds` | histogram | Request latency. Streams and WebSockets are left out. |
| `jolt_connections_total` | counter | Connections accepted. |
| `jolt_connections_active` | gauge | Connections currently open. |
| `jolt_streams_total` | counter | Streamed responses started. |
| `jolt_streams_active` | gauge | Streamed responses open. |
| `jolt_websocket_connections_total` | counter | WebSocket connections accepted. |
| `jolt_websocket_connections_active` | gauge | WebSocket connections open. |
| `jolt_http_request_body_bytes_total` | counter | Request body bytes. |
| `jolt_http_response_body_bytes_total` | counter | Response body bytes. |
| `jolt_task_runs_total`, `jolt_task_failures_total`, `jolt_task_skipped_total` | counter | Per scheduled task, label `task` (from `app.every` and `app.after`). |
| your own series | | Added with `app.metrics()` (`AppMetrics`). |

See [Observability](../guides/observability.md).

## /_jolt/routes

Enabled by `app.exposeRoutes()`. Responds `200` with a JSON array of every registered route, in registration order, mounted routers included:

```json
[{"method":"GET","path":"/users/:id","tool":null},{"method":"POST","path":"/users","tool":null}]
```

`tool` is the description given with `.tool("...")`, or `null`.

## /_jolt/openapi.json

Enabled by `app.exposeRoutes()`. Responds `200` with `Content-Type: application/json; charset=utf-8`: an OpenAPI 3.1.0 document of the registered routes and typed contracts, titled "Jolt API". `app.openApi()` returns the same string. See [Contracts and OpenAPI](../guides/contracts.md).

## /.well-known/llms.txt

Enabled by one of four overloads; all are idempotent (the first call wins) and register `GET /.well-known/llms.txt`.

| Overload | Title | Guard |
|---|---|---|
| `exposeAgentMap()` | `"Jolt App"` | none |
| `exposeAgentMap(Middleware guard)` | `"Jolt App"` | `guard` |
| `exposeAgentMap(String title)` | `title` | none |
| `exposeAgentMap(String title, Middleware guard)` | `title` | `guard` (may be null) |

Responds `200` with `Content-Type: text/plain; charset=utf-8`: a compact Markdown map of the routes and types, the same text as `Contracts.llmsTxt(app, title)`.

## MCP endpoint

Provided by `jolt-mcp`. `Mcp.expose(app, path, options)` registers `POST path` (nothing is exposed until you call it). Other methods on the path get `405`. Only routes tagged with `.tool("description")` become tools. Tool calls run through the app's normal middleware and routing. See [MCP tools](../guides/mcp.md) and [`McpOptions`](configuration.md#mcpoptions-jolt-mcp).

Request pipeline: an `Origin` check (a header not in `allowOrigins` gets `403`; no header passes), then `auth` if set, then the JSON-RPC handler.

| Case | HTTP status | Body |
|---|---|---|
| Message without an `id` (a notification) | `202` | empty |
| Unparseable JSON | `200` | JSON-RPC error `-32700` |
| `initialize` | `200` | protocol version `2025-06-18`, capabilities `tools` (plus `resources` when exposed), `serverInfo` with `name` from options |
| `ping` | `200` | empty result |
| `tools/list`, `tools/call` | `200` | tool list / call result (`isError` when the underlying route answered 400 or above) |
| `resources/list`, `resources/read` | `200` | `jolt://llms.txt`, `jolt://openapi.json`, `jolt://routes` when `exposeResources()` is on; otherwise JSON-RPC error `-32601` |
| Unknown method | `200` | JSON-RPC error `-32601` |
| Unknown tool name | `200` | JSON-RPC error `-32602` |

## AsyncAction routes

Provided by `AsyncAction.mount(app)` for an action created at `path` (shown as `{path}`). See [Async actions](../guides/async-actions.md).

| Route | Purpose | Success |
|---|---|---|
| `POST {path}` | Start an action; the body binds to the action's input type. | `202` with `Location` and `{"id","status":"running","href","eventsHref"}`; `200` with the status document if the action finished within `wait`; an SSE stream when `Accept` includes `text/event-stream` |
| `GET {path}/:id` | Status of an action. | `200` with `{"id","status","percent","stage","steps","result","error"}` |
| `GET {path}/:id/events` | Progress as server-sent events; honours `Last-Event-ID`. | `200` event stream |
| `DELETE {path}/:id` | Cancel a running action (cooperative). | `200` with `{"id","status"}` |

`status` is one of `running`, `done`, `failed`, `cancelled`.

| Input | Where | Effect |
|---|---|---|
| `wait` | query on `POST` and `GET {path}/:id` | Integer 0 to 30 seconds to wait for completion. Anything else: `400`. |
| `Idempotency-Key` | header on `POST` | 1 to 128 printable ASCII characters, else `400`. A repeat with the same key (per path and owner) is not run again: it answers `Idempotency-Replayed: true`, `Location`, and `200` (finished) or `202` (still running). |

| Status | When |
|---|---|
| `400` | `wait` out of range or not an integer; invalid `Idempotency-Key`; body invalid for the input type |
| `401` | `owner` is configured and returned `null` |
| `404` | Unknown id, id of another action, or an action owned by someone else (`Action not found`) |
| `503` | `maxRunning` actions already running: plain-text body `Too many running actions` and `Retry-After: 1`. This body is not turned into a problem document. |

## Dev plane endpoints

Provided by `HotSwapServer` in `jolt-dev`. The dev server listens on loopback (`127.0.0.1`) at the port from `HotSwapOptions.port(int)`. Every path under `/_jolt/dev/` first passes a loopback check; other paths are proxied to your app. See [Hot swap and the dev plane](../guides/dev-plane.md) and [`HotSwapOptions`](configuration.md#hotswapoptions-jolt-dev).

Rules for all dev endpoints:

- A request whose `Origin` header is not an `http` or `https` URL on `localhost`, `127.0.0.1` or `::1` gets `403`. A `Host` header whose name is not `127.0.0.1`, `localhost` or `[::1]` gets `403`.
- An endpoint that is not enabled is not registered: `404`. An unknown path under `/_jolt/dev/` is `404`.
- A wrong method on a registered path is `405`.
- Errors are `application/problem+json`; see [Error format](errors.md).
- Endpoints that read a body require `Content-Type: application/json`, else `415`; a body that is not a JSON object is `400`.
- While no application is loaded, proxied (non-dev) requests get `503` with the status document.

| Method and path | Enabled by | Success | Other statuses |
|---|---|---|---|
| `GET /_jolt/dev/status` | always | `200`, status document (below) | none |
| `POST /_jolt/dev/reload` | always | `200`, status document after recompiling and swapping | none (a failed compile is `200` with `status` `COMPILE_ERROR`) |
| `GET /_jolt/dev/traces` | always | `200`, JSON array of traces, newest first | `400` invalid `status` filter, invalid or negative `limit` |
| `GET /_jolt/dev/traces/:id/test` | `capture(n)` | `200`, `text/plain` JoltTest source for the captured exchange | `404` no captured exchange for that request id |
| `POST /_jolt/dev/mcp` | `enableMcp()` | `200` JSON-RPC; `202` for a notification | JSON-RPC errors are returned with `200` |
| `GET /_jolt/dev/state` | `stateDatabase(url)` | `200`, `{"snapshots":[...]}` | `500` operation failed, `503` dev server closing |
| `POST /_jolt/dev/state/snapshot?name=` | `stateDatabase(url)` | `200`, `{"name","snapshots"}` | `400` name not `[A-Za-z0-9_-]{1,64}`, `500`, `503` |
| `GET /_jolt/dev/state/diff?since=` | `stateDatabase(url)` | `200`, row-level diff against the named snapshot | `400` bad name, `404` unknown snapshot, `500`, `503` |
| `POST /_jolt/dev/state/restore?name=` | `stateDatabase(url)` | `200`, `{"restored":"<name>"}` | `400` bad name, `404` unknown snapshot, `500`, `503` |
| `GET /_jolt/dev/clock` | `enableClock()` | `200`, `{"now","offsetMs"}` | none |
| `POST /_jolt/dev/clock` | `enableClock()` | `200`, `{"now","offsetMs"}` | `400` body does not have exactly one valid field or value; `415` |
| `GET /_jolt/dev/tasks` | `enableTasks()` | `200`, `{"tasks":[...]}` | `503` no active application |
| `POST /_jolt/dev/tasks/:name/run` | `enableTasks()` | `200`, `{"name","ok":true,"durationMs"}` | `404` unknown task, `409` task already running, `500` the task threw (`{"name","ok":false,"error"}`), `503` no active application |
| `POST /_jolt/dev/faults` | `enableFaults()` | `201`, the fault with its `id` | `400` invalid fault, `409` 32 faults already active, `415` |
| `GET /_jolt/dev/faults` | `enableFaults()` | `200`, `{"faults":[...]}` | none |
| `DELETE /_jolt/dev/faults` | `enableFaults()` | `200`, `{"cleared":<count>}` | none |
| `DELETE /_jolt/dev/faults/:id` | `enableFaults()` | `200`, `{"removed":"<id>"}` | `404` unknown fault |

### Status document

`GET /_jolt/dev/status` and `POST /_jolt/dev/reload` return:

| Field | Meaning |
|---|---|
| `generation` | Generation number of the loaded app, advanced on each successful swap. |
| `status` | `OK`, `COMPILE_ERROR` or `LOAD_ERROR`. The last valid app stays live on an error. |
| `compileMs` | Compile time in milliseconds. |
| `lastError` | Last error message, or `null`. |
| `diagnostics` | Compiler diagnostics: `file`, `line`, `column`, `kind`, `message`. |
| `routes` | Routes of the active app. |
| `appLlmsTxt` | `llms.txt` text of the active app. |
| `changedFiles` | Files that triggered the reload. |
| `compileMode` | `FULL` or `INCREMENTAL`. |
| `contractsUpdated` | Whether contract files were rewritten. |
| `recentFailures` | Up to 5 recent traces with status 500 or higher. |

### Traces query

| Parameter | Meaning |
|---|---|
| `status` | `4xx`, `5xx` or an exact code. Anything else: `400`. |
| `feature` | Exact feature name. |
| `path` | Path prefix. |
| `requestId` | Exact request id. |
| `limit` | Default `50`; `0` returns `[]`; negative or non-integer: `400`. |

### Dev MCP tools and resources

`POST /_jolt/dev/mcp` offers the tools `dev_status`, `dev_reload`, `dev_traces`, `dev_routes` and `dev_contracts`, and the resources `jolt://dev/status`, `jolt://dev/traces`, `jolt://dev/routes` and `jolt://dev/llms.txt`.

### Clock body

Exactly one field:

| Field | Value |
|---|---|
| `advance` | ISO-8601 duration string such as `PT15M`, added to the current offset. |
| `set` | ISO-8601 instant such as `2026-01-01T00:00:00Z`. |
| `reset` | `true`. |

The resulting offset from real time must stay within 1000 years (365250 days), else `400`.

### Fault body

| Field | Required | Rule |
|---|---|---|
| `path` | yes | Starts with `/`, at most 512 characters, no control characters, not under `/_jolt/dev/`. A trailing `/*` matches the path and everything under it; no other wildcard. |
| `method` | no | Upper-case HTTP method matching `[A-Z]{1,16}`. Omitted matches any method. |
| `status` | one of `status` or `latencyMs` | Integer 400 to 599. The proxied request is answered with this status and `{"error":"Injected fault","faultId":"<id>"}`. |
| `latencyMs` | one of `status` or `latencyMs` | Integer 0 to 30000, slept before the request continues. |
| `count` | no | Integer 1 to 1000, default `1`. The fault is removed after that many matches. |

The created fault is returned as `{"id","method","path","status","latencyMs","count","remaining"}`. Unknown fields are `400`.

## See also

- [Configuration](configuration.md)
- [Error format](errors.md)
- [Observability](../guides/observability.md)
- [Hot swap and the dev plane](../guides/dev-plane.md)
