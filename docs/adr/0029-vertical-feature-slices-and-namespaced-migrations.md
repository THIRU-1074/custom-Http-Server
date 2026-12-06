# ADR 0029: Conflict-Free Vertical Feature Slices and Namespaced Migrations

## Status
Accepted.

## Context
Constitution rule 6 requires an ADR to grow the public API. As Jolt applications grow across multiple domains, registering routes, exception mappers, health checks, metrics, lifecycle hooks, scheduled tasks, and database migrations directly on `App` and a single `jolt_schema_history` table makes independent vertical slices prone to silent route overwrites, colliding error mappers, metric/check/task name clashes, and linear migration version conflicts.

## Decision
- `Feature` in `in.jolt` defines a vertical slice with `name()` (matching `[a-z][a-z0-9_-]{0,63}`), `basePath()` (starting with `/`, normalized without trailing `/` unless `"/"`), optional `migrationsPath()`, and `register(FeatureContext)`.
- `FeatureContext` exposes an isolated sub-`Router` (`routes()`), staged `onError(...)` registration that rejects duplicate ownership of the same exception type across features, and automatically namespaced `health(...)` (`<name>.<check>`), `counter(...)` / `gauge(...)` (`<name_underscored>_<metric>`), `every(...)` / `after(...)` (`<name>.<task>`), and lifecycle hooks (`onStart`, `onStop`, `lifecycle`).
- `App.feature(Feature...)` validates names and base paths, rejects duplicate feature names and overlapping `basePath` prefixes, stamps each route's `RouteSpec.feature()` (including nested sub-routers), checks `(method, path)` collisions against existing `App` routes before mounting, commits error mappers atomically, and records `FeatureInfo` snapshots returned by `App.features()`.
- `RouteSpec.feature()` exposes the owning slice name, preserved across `Router.routeSpecs()` and rendered by `AgentMapEmitter` as `[feature:<name>]` while keeping `Route` unchanged.
- `Migrations.runNamespace(...)` and `Migrations.runClasspathNamespace(...)` in `jolt-db` apply `V<n>__<name>.sql` files per validated namespace (`[a-z][a-z0-9_-]{0,63}`) in `jolt_feature_schema_history(namespace, version, ...)` with `(namespace, version)` primary key, keeping `run` and `runClasspath` on `jolt_schema_history` unchanged.

## Consequences
- `jolt-core` and `jolt-db` remain independent with zero new runtime dependencies.
- Multiple teams or AI agents can build and register vertical feature slices in parallel with startup conflict detection and independent migration histories.
- Existing `App`, `Router`, `Route`, and `Migrations.run` / `runClasspath` callers remain source- and binary-compatible.
