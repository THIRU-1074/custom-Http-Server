# ADR 0036: Typed MCP schemas, annotations, opt-in resources, and dev MCP bridge

## Status
Accepted.

## Context
Constitution rules 6, 8, and 11 require an ADR to grow the public API and call for machine-verifiable contracts with zero drift across HTTP routes, OpenAPI, `llms.txt`, and `jolt-mcp`:

1. `jolt-mcp` previously emitted generic `{"type":"object"}` schemas for `body`, omitted `outputSchema` and `structuredContent`, omitted MCP tool `annotations`, and omitted route `feature` and `capability` hints from tool descriptions.
2. Coding agents connected over MCP had no way to read `llms.txt`, `openapi.json`, or route specs directly as MCP resources without hardcoding HTTP introspection paths.
3. During live incremental edits under `HotSwapServer`, agents also benefit from a loopback-only dev MCP endpoint (`/_jolt/dev/mcp`) that exposes the latest active app and dev control-plane tools without reconnecting on every reload.

## Decision
1. **Typed tool schemas and `structuredContent` in `jolt-mcp`**:
   - For `POST`, `PUT`, and `PATCH` routes with a concrete `RouteSpec.inputType()`, `tools/list` populates `inputSchema.properties.body` from `Schemas.jsonSchema(r.inputType())` (preserving `"description": "JSON request body"` when absent) and adds `"body"` to `inputSchema.required`. Routes without an `inputType()` retain `{"type":"object","description":"JSON request body"}`.
   - When a route defines `RouteSpec.outcomes()` (choosing non-204 `2xx` outcome types, or falling back to all non-204 outcomes if none are `2xx`, and emitting the schema when exactly one concrete type resolves) or `RouteSpec.outputType()`, `tools/list` attaches `outputSchema` whenever `Schemas.jsonSchema(...)` produces a top-level `"type": "object"` schema per MCP `2025-06-18`.
   - When `tools/call` succeeds (`!isError`) and the response carries an `application/json` content type or a JSON object payload (`{...}`), `Mcp` parses the body as a `Map` and attaches `"structuredContent"` alongside `"content"` and `"isError": false`. Non-object JSON payloads (such as arrays or primitives) and error responses omit `"structuredContent"`.
2. **Tool annotations and metadata**:
   - Every tool in `tools/list` includes MCP `annotations`: `readOnlyHint` (`GET` or `HEAD`), `destructiveHint` (`DELETE`), `idempotentHint` (`GET`, `HEAD`, `PUT`, or `DELETE`), and `openWorldHint: false`.
   - Tool descriptions append `[feature:<name>]` and `[auth:<capability>]` when present on `RouteSpec` and not already included in `r.tool()`.
3. **Opt-in MCP resources (`McpOptions.exposeResources`)**:
   - Extend `McpOptions` with `boolean resourcesExposed` (default `false` in `McpOptions.defaults()` and the backwards-compatible 3-arg constructor `McpOptions(allowedOrigins, auth, name)`), plus `.exposeResources()` and `.exposeResources(boolean)`.
   - When `exposeResources` is `true`, `initialize` advertises `capabilities.resources`, `resources/list` returns `jolt://llms.txt` (`text/markdown`), `jolt://openapi.json` (`application/json`), and `jolt://routes` (`application/json`), and `resources/read` serves each URI (returning JSON-RPC `-32602` for unknown URIs). When `false`, `resources/list` and `resources/read` return `-32601` (`Method not found`).
4. **Loopback-only `HotSwapServer` Dev MCP bridge (`/_jolt/dev/mcp`)**:
   - `HotSwapServer` (`jolt-dev`) provides a loopback-only (`127.0.0.1`) MCP bridge at `/_jolt/dev/mcp` over the persistent dev proxy so agents can inspect dev status, trigger reloads, and invoke hot-swapped tools across generations on a single port.

## Consequences
- `McpOptions` grows by `exposeResources()` and `exposeResources(boolean)` with full backwards compatibility for the 3-arg constructor and opt-in-only defaults.
- `jolt-mcp` remains zero-dependency beyond `jolt-core`, reusing `Schemas.jsonSchema(...)`, `Contracts.llmsTxt(...)`, and `App.openApi()`.
- Existing apps that do not call `.exposeResources()` do not expose `llms.txt`, `openapi.json`, or route tables over MCP.
