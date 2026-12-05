# ADR 0043: Redacted Dev Capture and Trace-to-Test Regression Generator

## Status
Accepted.

## Context
When an agent reproduces a bug over HTTP or MCP, turning the request and response into a `JoltTest` regression test costs turns and invites header and JSON typos. `FlightRecorder` traces deliberately hold no headers or bodies, so they cannot drive a generator by themselves. Constitution rule 6 requires an ADR for the new public API, and rule 9 forbids secrets in diagnostics (#123).

## Decision
1. **Opt-in capture**: `HotSwapOptions.capture(capacity)` (1 to 1,000) keeps a bounded ring of the most recent proxied exchanges on the loopback dev plane, keyed by the `requestId` that `/_jolt/dev/traces` shows. While capture is on, the proxy applies `RequestId.middleware()`, so every exchange is addressable and a valid incoming `X-Request-Id` is kept.
2. **What is stored**:
   - Method, path and query string; values of sensitive query parameters are stored as `<redacted>`.
   - An allowlist of request headers (`Content-Type`, `Accept`, `Prefer`, `Idempotency-Key`), plus whether `Authorization` carried a Bearer token, never its value.
   - JSON or text request and response bodies up to 8 KB each, with response status and content type.
   - Values of `Authorization`, `Cookie`, `Set-Cookie`, `X-Confirm-Token`, and any header whose name contains `token`, `secret`, `key`, `auth`, `session`, `password` or `cookie` are never stored. `Idempotency-Key` is the one exception.
   - JSON values under keys such as `password`, `secret`, `token`, `apiKey`, `authorization`, `access_token` and `refresh_token` become `"<redacted>"`.
   - Binary or oversized bodies are omitted, and streaming responses keep only their status.
3. **Generator**: `GET /_jolt/dev/traces/:id/test` returns, as `text/plain`, a JUnit 5 method that drives `JoltTest.of(app)` against an `App app` the test class provides. It replays the method, path, query, allowlisted headers, `.bearer("<token>")` and body, then asserts the status and up to 10 stable top-level scalar JSON fields with `jsonEquals`. Volatile keys (`id`, `requestId`, `*At`, `*Time`, `timestamp`), UUID and ISO-instant values, and redacted values are skipped.
   - The method name is a valid Java identifier of at most 60 characters.
   - String literals escape quotes, backslashes and control characters, and write non-ASCII as `\uXXXX`. Control characters never use `\u` escapes, because javac would decode those before lexing.
   - A disabled capture, or an unknown or evicted id, returns 404.
4. Capture and the generator are package-private in `jolt-dev`; the only public additions are `HotSwapOptions.capture(int)` and `captureCapacity()`.

## Consequences
- Generated tests carry placeholders rather than credentials, so they can be committed. A test that needs real auth substitutes a test token.
- Capture holds request data in memory on the dev machine only. It is off by default, bounded, loopback-only, and never available outside `HotSwapServer`.
- The test suite compiles generated code with `ToolProvider.getSystemJavaCompiler()` and runs it against the fixture app, so a drift in the `JoltTest` API breaks the build.
