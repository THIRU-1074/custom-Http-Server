# AI agents

Jolt is designed so that an AI coding agent can build, test and debug a server correctly while reading as little as possible. This page explains what Jolt gives an agent and how to point one at it.

## The three API sheets

Instead of asking an agent to crawl the sources, Jolt ships three short API sheets. Each has a character budget that CI enforces, and each is bundled inside the `jolt-core` jar under `META-INF/`.

| Sheet | Budget | Read it when |
|---|---:|---|
| [`llms.txt`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/llms.txt) | 8,000 chars | Always first: `App`, routing, `Request`, `Response`, middleware, JSON, `JoltTest`, `JoltConfig` |
| [`llms-agent.txt`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/llms-agent.txt) | 8,000 chars | Wiring `Feature` slices, `Capability`, `OutcomeMap`, `Contracts`, `AsyncAction`, `PlanApply`, hot swap, MCP |
| [`llms-extras.txt`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/llms-extras.txt) | 12,000 chars | SSE, WebSockets, `Hub`, TLS, static files, sessions, CSRF, metrics, `jolt-db` |

Projects generated from the archetype or copied from `jolt-starter` include all three sheets and an `AGENTS.md`. An agent working in such a project has the whole API at hand.

!!! tip "Prompting an agent"
    Tell the agent: *"Read `llms.txt` first, then `llms-agent.txt` or `llms-extras.txt` only for the area you are working on. Open Jolt sources only to confirm an exact signature."* Teams that built apps on Jolt report that agents built most features from the sheets alone.

## Tools that close the loop

An agent works best when it can check its own work without a human. Jolt provides one tool for each step:

| Step | Tool |
|---|---|
| Test without a socket | [`JoltTest.of(app)`](guides/testing.md): in-memory requests, SSE capture, and failure messages with the request id and a body excerpt |
| Check structure | [`RouteAudit`](guides/contracts.md#routeaudit): every mutating route has a capability, every route a typed contract, `problemJson` is on |
| Prevent contract drift | [`Contracts.verify`](guides/contracts.md): the TypeScript client, `llms.txt` and OpenAPI on disk must match the live app |
| See the running app | [`/.well-known/llms.txt`](reference/endpoints.md) via `app.exposeAgentMap(...)` |
| Hot swap after an edit | [`Dev.hotSwap`](guides/dev-plane.md): recompiles in-process and keeps the last good version live on errors |
| Debug in one turn | [`/_jolt/dev/traces`](guides/dev-plane.md) shows recent requests, and `/_jolt/dev/traces/:id/test` turns one into a JUnit regression test |
| Control time and jobs | [`DevClock`, `runTask`](guides/lifecycle.md), and dev-plane clock and task endpoints |
| Fake failures | [Fault injection](guides/dev-plane.md): latency or error status on matching routes |
| Reset data | [`DbSnapshots`](guides/database.md): snapshot, row diff and restore of a SQLite dev database |
| Act as tools | [`jolt-mcp`](guides/mcp.md): routes tagged with `.tool(...)` become MCP tools |
| Change things safely | [Plan and apply](guides/plan-apply.md): `Prefer: dry-run` preview, then a signed confirm token |

## A typical agent loop

```mermaid
flowchart LR
    R[Read llms sheets] --> W[Write a failing JoltTest]
    W --> I[Implement]
    I --> H[Hot swap]
    H --> T[Run tests + RouteAudit + Contracts.verify]
    T -->|fail| D[Read /_jolt/dev/traces]
    D --> I
    T -->|pass| C[Commit]
```

## Safety rails for agents

- **The dev plane is opt-in and loopback-only.** Every `/_jolt/dev/*` endpoint must be enabled explicitly. It rejects a non-loopback `Origin` or `Host` header, so a web page open in your browser cannot drive it.
- **Captures contain no secrets.** Redacted capture never stores `Authorization`, cookies, API keys, confirm tokens or password-like JSON fields. Generated tests use placeholders such as `.bearer("<token>")`.
- **Diagnostics are bounded.** Errors carry status, field errors, a request id and a short excerpt, never stack traces or SQL bind values.
- **Releases are human-gated.** Agents never publish to Maven Central on their own ([Constitution](project/contributing.md#the-constitution) rule 12).

## Repository rules for agents

When an agent contributes to Jolt itself, it follows [`AGENTS.md`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/AGENTS.md):

- Write the failing test first, then make the minimal change.
- Add an ADR for new public API, and check the highest ADR number first.
- Keep `llms*.txt` within budget and in sync with their `META-INF` copies.
- Run `python scripts/jolt-check.py`, one Maven build at a time.
- Don't commit or push unless asked.
