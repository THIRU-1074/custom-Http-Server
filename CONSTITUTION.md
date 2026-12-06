# Jolt Constitution

These rules are non-negotiable. A change that breaks one is rejected. To change a rule, first propose an ADR in `docs/adr/` and get it merged; then update this file in the same PR. Rule numbers are stable: other documents cite them, so new rules are added at the end.

1. **Zero runtime dependencies in `jolt-core`.** Core uses the JDK only. Optional modules (`jolt-auth`, `jolt-mcp`, `jolt-db`, `jolt-dev`) may depend on libraries; core never does.
2. **Secure by default.** Every limit is on out of the box. Every risky feature (CORS, route listing, metrics, MCP, static files, dev endpoints) is opt-in.
3. **Small, Express-shaped public API.** Anything in an `internal` package is not API and may change without notice.
4. **Every behaviour change ships with a test.** A bug fix starts with a failing test, committed together with the fix.
5. **No silent failure.** Every request gets a response. A handler exception becomes a 500, never a hung connection.
6. **Concise API sheets, small boilerplate.** The public API is documented in three sheets with fixed character budgets: `llms.txt` (8,000), `llms-extras.txt` (12,000) and `llms-agent.txt` (8,000). User-facing boilerplate stays small. Growing the public API, or raising a budget, needs an ADR.
7. **Leave the workspace clean.** Every git worktree, scratch clone and background process created for a task is removed when the task ends.
8. **Machine-verifiable contracts over prose.** Prefer structures checked at compile time or startup (`Capability`, `OutcomeMap`, `Contracts`, `RouteAudit` / `routeSpecs`) over undocumented conventions.
9. **Bounded, secret-free diagnostics.** Errors and diagnostics return structured, bounded details (`status`, `code`, field errors, `requestId`, a bounded excerpt). Never log or expose secrets, tokens, cookies or SQL bind values.
10. **Deterministic concurrency and bounded resources.** Queues, caches and pools are bounded. Remove active state before completing futures. Tests synchronize with latches and barriers, never `Thread.sleep`.
11. **Zero drift.** Code, the `llms*.txt` sheets and their `META-INF` copies, the archetype, the reference apps and CI stay in sync.
12. **Publishing is gated, human-approved and irreversible.** Maven Central versions can never be changed or deleted, so a publish happens only when every control holds:
    - the version is a plain `X.Y.Z` that is not already on Central;
    - it is built from the annotated tag `vX.Y.Z` on `main`, and that commit passed every CI check;
    - `docs/RELEASE-X.Y.Z.md` and a release checklist issue exist;
    - `scripts/release-guard.py` passes (Maven runs it before any upload);
    - `autoPublish` stays `false`, so a maintainer presses the final Publish in the Central portal.

    CI holds no Central or GPG credentials. An AI agent may run `mvn -P release deploy` or press Publish only on the maintainer's explicit instruction for that specific version in the current session, and never edits credentials, signing keys or these controls on its own.

## How each rule is checked

| Rule | Checked by |
|---|---|
| 1 | CI: `jolt-core` runtime dependency check (also in `scripts/jolt-check.py`) |
| 2, 3, 5, 8, 9 | Tests in `mvn verify`, and review |
| 4 | Review: a behaviour change without a test is not merged |
| 6 | CI: `LlmsTxtBudgetTest`, `LlmsExtrasBudgetTest`, `LlmsAgentBudgetTest`, `benchmarks/guard/token-guard.py`; review for new API without an ADR |
| 7 | Contributor and agent discipline (see [AGENTS.md](AGENTS.md)) |
| 10 | Review |
| 11 | CI: the budget tests also compare each sheet with its `META-INF` copy; archetype smoke test; starter build; `examples/todos-solid` in the default build |
| 12 | `maven-enforcer-plugin`, `scripts/release-guard.py`, the Central portal, and [docs/RELEASING.md](docs/RELEASING.md) |

Contribution workflow: [CONTRIBUTING.md](CONTRIBUTING.md). Design contract: [docs/PRINCIPLES.md](docs/PRINCIPLES.md).
