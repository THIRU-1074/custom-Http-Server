# ADR 0034: JoltTest failure diagnostics and fluent helpers

## Status
Accepted.

## Context
Constitution rule 6 requires an ADR to grow the public API, and rule 9 calls for single-turn, bounded, secret-free diagnostics.

1. `JoltTest.Result.status(int)` previously reported only the expected and actual HTTP status codes, omitting `X-Request-Id` and the response body excerpt, forcing extra debugging turns when assertions failed.
2. `JoltTest.Result.lookup(String)` reported only `"body is not valid JSON"` on parse failure without the HTTP status or a response excerpt.
3. Tests exercising authenticated, idempotent, plan-and-apply, and validated endpoints had to manually spell out `Authorization`, `Idempotency-Key`, `Prefer: dry-run`, `X-Confirm-Token`, and `errors.<field>` checks.

## Decision
- Add fluent request helpers on `JoltTest.Call`:
  - `bearer(String token)` sets `Authorization: Bearer <token>` (rejects `null`).
  - `idempotencyKey(String key)` sets `Idempotency-Key` (rejects `null`).
  - `dryRun()` sets `Prefer: dry-run`.
  - `confirmToken(String token)` sets `X-Confirm-Token` (rejects `null`).
- Add `problem+json` field error assertions on `JoltTest.Result`:
  - `problemError(String field)` asserts `errors.<field>` exists as non-null, non-blank text, failing with status and bounded body context when missing or invalid.
  - `problemError(String field, String expectedFragment)` additionally asserts the field message contains `expectedFragment`.
- Enhance failure diagnostics on `JoltTest.Result`:
  - `status(int expected)` keeps `<what>: expected status <expected> but was <actual>` as its prefix and appends `, requestId=<id>` when `X-Request-Id` is present and `, body=<excerpt>` when the response body is non-empty.
  - `jsonEquals(path, expected)` failures (value mismatch and missing path) append the same `, requestId=<id>` and `, body=<excerpt>` suffix.
  - `lookup(String path)` reports `(status <status>, body=<excerpt>)` when the body is not valid JSON.
  - `bodyExcerpt()` summarizes binary payloads (`image/*`, `audio/*`, `video/*`, `application/octet-stream`, `application/pdf`, or bodies containing `0x00`) as `<binary N bytes>`, collapses ASCII control characters and whitespace to single spaces, and truncates past 512 characters with `...`.

## Consequences
- Public API grows by `JoltTest.Call` (`bearer`, `idempotencyKey`, `dryRun`, `confirmToken`) and `JoltTest.Result` (`problemError(String)`, `problemError(String, String)`), documented in `llms-agent.txt`.
- `jolt-core` remains zero-dependency.
- Assertion failures stay single-turn and bounded without dumping raw binary bytes.
