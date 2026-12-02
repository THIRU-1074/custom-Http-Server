# ADR 0032: Transactional Plan & Apply (Dry-Run Preview + Signed ConfirmToken)

## Status
Accepted.

## Context
Mutating HTTP endpoints and MCP tools exposed to AI agents or automated clients benefit from a two-phase plan-and-apply workflow: previewing computed state changes and recorded side effects without committing, then executing the exact approved request with a tamper-proof, single-use confirmation token. `jolt-core` must support this using only JDK 21 primitives.

## Decision
- Add `RouteSpec.previewable()`, `Router.previewable()`, and `ScopedRouter.previewable()` so routes opt into dry-run planning, and emit `[previewable]` in `AgentMapEmitter` (`/.well-known/llms.txt`).
- Add `PlanContext` (`Effect(kind, detail)`, `isDryRun()`, `effect(kind, detail)`, `effects()`) attached to `Request` and retrieved via `PlanApply.of(req)`.
- Add `PlanApply implements Middleware` via `PlanApply.hmacSha256(secret32+)`:
  - `Prefer: dry-run` runs the handler with a dry-run `PlanContext`, captures non-streaming `2xx` previews, and returns `200` with `{dryRun, previewStatus, preview, effects, confirmToken, expiresAt}`.
  - Tokens are HMAC-SHA256 signed over `(nonce, method, path, rawQuery, sha256(body), scope, expSec)` and tracked in a bounded, TTL-pruned in-memory nonce map for single-use enforcement.
  - `X-Confirm-Token` verifies the signature in constant time before checking expiry or consuming the nonce, rejecting mismatches (`422`), expiry/replay (`409`), and `Prefer: dry-run` combinations (`400`).
  - `.requireConfirmation()` rejects direct calls to previewable routes with `428` while leaving non-previewable routes unaffected.
- Add `Db.inDryRunTransaction([TxMode,] Tx<T>)` in `jolt-db` to run SQL inside a transaction that always rolls back while returning the computed preview.
- Update `jolt-mcp` `Mcp` to advertise `dryRun` and `confirmToken` on previewable tools and forward `Prefer: dry-run` / `X-Confirm-Token` headers.

## Consequences
- `jolt-core` stays zero-dependency on JDK 21 `Mac`, `MessageDigest`, and `SecureRandom`.
- Handlers opt into previewable dry-run behavior explicitly per route while reusing normal middleware, capability scopes, and MCP exposure.
