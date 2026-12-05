# Guides

Each guide covers one area of Jolt in depth, with a working example at the top and details further down. New to Jolt? Start with [Getting started](../getting-started/index.md), then read the Core HTTP guides in order.

## Core HTTP

- [Routing](routing.md): methods, path parameters, route groups and routers, typed handlers, 404 and 405 behaviour.
- [Requests and responses](requests-responses.md): the `Request` and `Response` API, JSON mapping, cookies, redirects, size limits.
- [Middleware](middleware.md): the middleware signature, ordering, short-circuiting, and the built-in middleware.
- [Validation and errors](errors.md): `HttpException`, `Validate`, problem+json, mapping domain exceptions.
- [Static files and SPAs](static-files.md): serving directories and classpath resources, ranges, caching, single-page-app fallback.
- [Streaming, SSE and WebSockets](streaming.md): chunked responses, server-sent events, `Hub`, WebSockets, stream timeouts.

## Security

- [Security defaults](security.md): what Jolt protects by default and what you must configure.
- [Authentication](auth.md): JWT, Basic auth, roles, password hashing and refresh tokens with `jolt-auth`.
- [TLS and proxies](tls-proxies.md): HTTPS, trusted proxies, and forwarded headers.

## Application structure

- [Features and capabilities](features.md): vertical slices, capability-guarded routes and sealed outcomes.
- [Contracts and OpenAPI](contracts.md): `.returns(...)`, generated TypeScript, `llms.txt`, and OpenAPI.
- [Lifecycle and scheduled tasks](lifecycle.md): start, drain and stop hooks, `every` and `after` tasks, configuration loading.

## Agentic primitives

- [Async actions](async-actions.md): long-running operations with progress, resume and cancellation.
- [Plan and apply](plan-apply.md): dry-run previews and confirm tokens for risky changes.
- [MCP tools](mcp.md): expose tagged routes to agents over the Model Context Protocol with `jolt-mcp`.

## Data

- [Database (jolt-db)](database.md): the JDBC pool, queries, transactions.
- [Migrations](migrations.md): versioned SQL migrations, including per-feature namespaces.

## Operations

- [Observability](observability.md): health, metrics, request logging and traces.
- [Deployment](deployment.md): running Jolt in production.

## Development

- [Testing with JoltTest](testing.md): in-memory requests, `RouteAudit`, and contract checks.
- [Hot swap and the dev plane](dev-plane.md): `jolt-dev` recompiles and swaps code while the app runs.

## Looking for lookup tables?

The [Reference](../reference/index.md) lists every configuration option, built-in endpoint and error shape.
