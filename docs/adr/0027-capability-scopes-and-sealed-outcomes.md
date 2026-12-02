# ADR 0027: Compile-time Capability Scopes and Exhaustive Sealed Route Outcomes

## Status
Accepted.

## Context
Constitution rule 6 requires an ADR to grow the public API. Middleware-injected request attributes (`req.attr("user")`) have two recurring failure modes: a route can be registered without its guard middleware, or a handler can read the wrong attribute key or type and only fail at runtime. Separately, typed handlers returning `Reply<?>` can omit a domain failure branch without any startup check that every variant of a sealed outcome type maps to an HTTP status.

## Decision
- `Capability<C>` in `in.jolt` pairs a non-blank name, a `Middleware` guard (defaulting to a no-op), and a `Capability.Extractor<C>` that derives `C` from `Request`. `refine(subName, extraGuard)` creates a child capability named `name + ":" + subName` whose guard runs after the parent guard while keeping the same extractor.
- `ScopedHandler` defines `Read<C, O>`, `Write<C, I, O>`, `Run<C>`, and `Raw<C>`, supplying the extracted capability `C` as the first parameter so handlers never touch unguarded requests or untyped attributes.
- `Router.scoped(capability, consumer)` and `Router.scoped(prefix, capability, consumer)` expose a `ScopedRouter<C>`. Every scoped route chains enclosing guards before `capability.guard()`, extracts `C` (throwing `IllegalStateException` if `null`), and invokes the handler. Nested `ScopedRouter.scoped(inner, consumer)` chains the outer guard before the inner guard.
- `OutcomeMap<T>` maps a `sealed` Java type to HTTP status codes via `OutcomeMap.of(sealedType).on(subtype, status).onNoContent(subtype).build()`. `build()` recursively walks `getPermittedSubclasses()` and throws `IllegalStateException` if any concrete leaf subtype is unmapped or uncovered by a mapped sealed supertype. Bodyless statuses (`1xx`, `204`, `304`) are rejected by `on(...)`, with `204` mapped via `onNoContent(...)`.
- `Replies.writeOutcome(...)` serialises mapped outcomes as JSON or, when `problemJson` is enabled and `status >= 400`, as `application/problem+json`.
- `RouteSpec` and `Router.routeSpecs()` expose route metadata (`method`, `path`, `tool`, `capability`, `inputType`, `outcomes`) while leaving `Route(method, path, tool)` unchanged for backward compatibility.
- In `jolt-auth`, `Principal(subject, claims, roles)` and `JwtAuth.capability()`, `roleCapability(roles...)`, and `allRolesCapability(roles...)` expose JWT authentication and role checks as `Capability<Principal>`.

## Consequences
- `jolt-core` remains dependency-free (JDK 21 only).
- Capability presence and sealed outcome coverage are verified by the compiler and at route registration / startup time rather than on the first failing request.
- Existing `Router.routes()` and `Route` callers remain source- and binary-compatible.
