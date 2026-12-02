# ADR 0028: Zero-Drift Contract Emitter

## Status
Accepted.

## Context
Applications using typed routes, `Capability` scopes, and `OutcomeMap` already declare their input types, authentication requirements, and exhaustive status-mapped outcome types in Java. Keeping separate TypeScript clients, OpenAPI request/response schemas, and agent route maps in sync by hand introduces contract drift.

## Decision
- `RouteSpec` gains an optional `outputType()` (`Class<?>`), populated via `Router.returns(Class<?>)` and `ScopedRouter.returns(Class<?>)` on the most recently registered route (throwing `IllegalStateException` if no route precedes it) and preserved across mounted sub-routers.
- `in.jolt.internal.contract.Schemas` converts Java `Type`s (primitives, temporal/UUID types, enums, `Optional`, `Collection`/arrays, `Map`, `record`s, and `sealed` hierarchies) into cycle-safe JSON Schema 2020-12 maps using pure JDK 21 reflection with no runtime dependencies.
- `Contracts` in `in.jolt` exposes `typescript(App)`, `llmsTxt(App)`, `llmsTxt(App, String)`, and `write(App, Path, Path)` (which creates parent directories and avoids overwriting unchanged files).
- `TypeScriptEmitter` generates a zero-dependency strict TypeScript `fetch` client (`createClient`) with named types, discriminated result unions for `OutcomeMap` routes, `encodeURIComponent` path parameter binding, and bearer token support, skipping `/_jolt/*` and `/.well-known/*` internal routes.
- `AgentMapEmitter` generates a deterministic, token-compact Markdown summary (`app-llms.txt`) of routes and referenced types, also exposed opt-in and idempotently via `App.exposeAgentMap([title])` at `GET /.well-known/llms.txt`.
- `OpenApi.generateSpecs(List<RouteSpec>, String)` enriches `App.openApi()` with `requestBody`, `responses` derived from `OutcomeMap` / `outputType`, normalized `:id(\d+)`/`:name?`/`*` path parameters, and `x-jolt-capability`, while keeping `OpenApi.generate(List<Route>, String)` backward compatible.

## Consequences
- `jolt-core` remains dependency-free (JDK 21 only).
- `Route` and existing `IntrospectionTest` expectations remain unchanged.
- Build-time `Contracts.write(...)`, runtime `/.well-known/llms.txt`, and `/_jolt/openapi.json` all derive from the same `App.routeSpecs()` source of truth.
