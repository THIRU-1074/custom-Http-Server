# ADR 0038: Contract Drift Verification, OpenAPI Feature Metadata, and Route Audit

## Status
Accepted.

## Context
Jolt applications already derive TypeScript clients, `llms.txt` agent maps, and OpenAPI 3.1 specifications from `App.routeSpecs()`, while vertical `Feature` slices, `Capability` scopes, `PlanApply`, `OutcomeMap`, and `problemJson` encode architectural invariants directly in Java. Without first-class test assertions for checked-in contract files and route-level hygiene, generated artifacts can drift from live routes and newly added endpoints can silently omit authentication scopes, typed response contracts, feature ownership, or RFC 9457 error formatting.

## Decision
- Enrich `OpenApi.generateSpecs(List<RouteSpec>, String)` with two vendor extensions on operations while preserving `x-jolt-capability`, `requestBody`, and `responses`:
  - `x-jolt-feature`: emitted with `spec.feature()` when `spec.feature() != null`.
  - `x-jolt-previewable`: emitted with `true` when `spec.previewable()` is `true`.
- Extend `in.jolt.Contracts` with OpenAPI generation and file verification helpers:
  - `openApi(App)` and `openApi(App, String)` (defaulting title to `"Jolt App"`).
  - `verify(App, Path tsOut, Path llmsOut)` and `verify(App, Path tsOut, Path llmsOut, String title)` for TypeScript and `llms.txt` files.
  - `verifyOpenApi(App, Path openApiOut)` and `verifyOpenApi(App, Path openApiOut, String title)` for OpenAPI JSON files.
  - Verification normalizes `\r\n` to `\n` before comparison, throws `AssertionError("Contract file missing: <path> (expected <N> lines)")` when absent, and throws `AssertionError("Contract drift detected in <path>:\n<diff>")` with a line-numbered `- ` (disk) / `+ ` (live) diff capped at 40 lines (`... (N more lines differ)` when truncated).
- Add `in.jolt.test.RouteAudit` (`RouteAudit.of(App)`) as an opt-in fluent structural auditor:
  - `requireCapabilityOnMutations(String... allowPaths)`: requires non-internal `POST`, `PUT`, `PATCH`, and `DELETE` routes to declare a `Capability` scope unless matched by `allowPaths`.
  - `requireTypedContracts(String... allowPaths)`: requires non-internal routes to declare `outputType` or `outcomes`, exempting `DELETE` routes without `inputType` and paths matched by `allowPaths`.
  - `requireFeatureOwnership(String... allowPaths)`: requires non-internal routes to have `feature() != null` unless matched by `allowPaths`.
  - `requireProblemJson()`: requires `app.config().problemJson()` to be `true`.
  - Internal paths (`/_jolt/*` and `/.well-known/*` via `Schemas.isInternalPath`) are automatically exempted from route rules; `allowPaths` supports exact matches and trailing `/*` prefix matches.
  - `violations()` returns an unmodifiable deterministic `List<String>`, and `assertClean()` aggregates all violations into a single numbered `AssertionError`.

## Consequences
- `jolt-core` remains zero-dependency (JDK 21 only).
- Test suites can fail fast on stale TypeScript, `llms.txt`, or OpenAPI artifacts and enforce architectural invariants across all registered routes in a single assertion.
