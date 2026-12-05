# Jolt Constitution

These principles are non-negotiable. A change that violates one is rejected, or the principle is amended first through an ADR in `docs/adr/`.

1. **Zero runtime dependencies in `jolt-core`.** Core uses the JDK only. Optional modules (`jolt-auth`, `jolt-mcp`) may depend on libraries; core never does.
2. **Secure by default.** Every limit is on out of the box. Every risky feature (CORS, route listing, MCP, static files) is opt-in.
3. **Small, Express-shaped public API.** Anything in an `internal` package is not API and may change without notice.
4. **Every behavior change ships with a test.** Bug fixes start with a failing test, committed together with the fix.
5. **No silent failure.** Every request gets a response. A handler exception becomes a 500, never a hung connection.
6. **Progressive-disclosure concise sheets and minimal boilerplate.** Public documentation stays split across concise progressive-disclosure sheets (`llms.txt`, `llms-extras.txt`, `llms-agent.txt`) with small user-facing boilerplate; growing the public API requires an ADR.
7. **Leave the workspace clean.** Every git worktree, scratch clone and background process created for a task is removed when the task ends, so worktrees never accumulate and slow the editor.
8. **Machine-verifiable contracts over prose.** Prefer compile-time and startup-checked structures (`Capability`, `OutcomeMap`, `Contracts`, `RouteAudit` / `routeSpecs`) over undocumented conventions.
9. **Single-turn, bounded, secret-free diagnostics.** Errors and diagnostics return structured, bounded details (`status`, `code`, field errors, `requestId`, bounded excerpt); never log or expose secrets, tokens, cookies, or SQL bind values.
10. **Deterministic concurrency and bounded resources.** Queues, caches, and pools are bounded; remove active state before completing futures; tests use deterministic latches and barriers instead of `Thread.sleep`.
11. **Zero drift across code, `llms*.txt` + `META-INF` copies, archetype, Reference apps, and CI.** Keep documentation sheets, bundled `META-INF` resources, archetype scaffolds, reference apps, and automated CI checks synchronized.
12. **Publishing is gated, human-approved and irreversible.** Maven Central versions can never be changed or deleted, so a publish happens only when every control holds: the version is a plain `X.Y.Z` that is not already on Central; it is published from the annotated tag `vX.Y.Z` on `main` whose commit passed every CI check; `docs/RELEASE-X.Y.Z.md` and a release checklist issue exist; and `scripts/release-guard.py` passes (Maven runs it before any upload). `autoPublish` stays `false`, so the final Publish in the Central portal is a maintainer action. CI holds no Central or GPG credentials. An AI agent may run `mvn -P release deploy` or press Publish only on the maintainer's explicit instruction for that specific version in the current session, and never edits credentials, signing keys or these controls on its own.
