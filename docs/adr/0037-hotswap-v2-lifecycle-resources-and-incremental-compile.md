# ADR 0037: HotSwapServer v2 Lifecycle, Resource Watching, Dev MCP, and Incremental Compilation

## Status
Accepted.

## Context
Version 1 of `HotSwapServer` recompiled all Java sources on every change, ignored non-Java resource edits, did not manage `App` lifecycle hooks or generation-owned resources across reloads, and did not expose structured request traces or a development MCP endpoint.

## Decision
- A factory may return `App` or `HotSwapTarget`, which pairs an app with a generation-owned `AutoCloseable` resource. `HotSwapServer` starts `App.startLifecycle()` before publishing a generation and drains requests before stopping its lifecycle and closing its resource.
- A `Supplier` factory that also implements `AutoCloseable` is treated as the generation's resource and closed once the generation drains, after any `HotSwapTarget` resource.
- `HotSwapOptions.resourceDir` adds watched child-first resources, covering views, properties and SQL migrations (for example `db/migration/*.sql`); an edit triggers a debounced reload. `enableMcp` opts into the loopback development MCP endpoint; `traceCapacity` bounds captured request traces.
- Incremental `.java` compilation reuses a cached output tree when tracked sources remain present. A failed incremental compile removes partial output and falls back to a clean full compile. The incremental unit set is the changed sources plus every source that transitively mentions a type they declare (a conservative name scan), so a signature change surfaces as a compile diagnostic in its callers rather than a stale-class `LinkageError` at load or request time.
- `HotSwapStatus` reports changed source paths, compile mode, contract updates, and recent server failures while retaining its seven-argument compatibility constructor.

## Consequences
The active generation remains available when a replacement fails to compile, load, or start. MCP stays disabled by default and trace storage remains bounded.
