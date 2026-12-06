# Agent rules

Rules for AI coding tools working in this repo. See [CONSTITUTION.md](CONSTITUTION.md) and [CONTRIBUTING.md](CONTRIBUTING.md).

## Quick start

- Build once: `mvn -B install -DskipTests`
- Check everything before you finish: `python scripts/jolt-check.py` (lint, size guards, zero-dependency check, `mvn -B verify`). Run one Maven build at a time.
- Format Java: `mvn spotless:apply`
- API you are building against: [llms.txt](llms.txt), then [llms-extras.txt](llms-extras.txt) or [llms-agent.txt](llms-agent.txt) as needed.

## Code rules

- No comments that restate the code. No `// Step 1` narration.
- No emojis in code, docs or commits.
- Javadoc on public API only, at most 3 lines unless the behavior is subtle.
- No `System.out` or `printStackTrace` in library code; use `System.Logger`.
- No speculative abstractions. No new files or dependencies without need.
- `jolt-core` takes no runtime dependencies.
- Keep diffs minimal; touch only what the task needs.
- Every behavior change comes with a test.
- Commits follow Conventional Commits, one logical change each.
- Do not commit or push unless asked.

## Self-Sustaining Verification Loop

Follow this loop for every change:

1. Read [CONSTITUTION.md](CONSTITUTION.md) and the relevant ADR in `docs/adr/` (and `docs/AI_PLAYBOOK.md` when building or extending app code).
2. Write a failing test first.
3. Make the minimal edit that fixes or implements the behavior.
4. Run `python scripts/jolt-check.py` (and `mvn -B verify` when running Maven checks). Run only one Maven build at a time.
5. Update the matching `llms*.txt` sheet and its `jolt-core/src/main/resources/META-INF/` copy if public behavior changed.
6. Review `git diff` against the rules above before finishing.

## ADR & Progressive-Disclosure Rules

- Check the highest number in `docs/adr/` before creating a new ADR (`00XX-...`). Any new public API requires an ADR first.
- Keep docs in the 3-sheet progressive-disclosure split and stay strictly under the character limits:
  - `llms.txt`: <= 8,000 chars (core HTTP API, routing, middleware, JSON, auth/testing essentials)
  - `llms-extras.txt`: <= 12,000 chars (protocol extras, codecs/caching, lifecycle, security, observability, `jolt-db`)
  - `llms-agent.txt`: <= 8,000 chars (`Capability`/`OutcomeMap`, `Feature` slices, `Contracts`, `AsyncAction`, `PlanApply`, `HotSwapServer`, `JwtAuth` capabilities, `jolt-mcp`)
- Whenever any root `llms*.txt` file changes, copy it verbatim (byte-for-byte) to `jolt-core/src/main/resources/META-INF/`.

## Security & Redaction Checklist

- Dev and ops endpoints (`/_jolt/dev/*`, `/_jolt/routes`, `/_jolt/metrics`, `/_jolt/openapi.json`, `/.well-known/llms.txt`, `/mcp`) must be opt-in and loopback-only by default (or explicitly guarded).
- Reject CR/LF, path traversal (`..`), and header injection on redirects, headers, cookies, SSE IDs, and filenames.
- Never print, log, serialize, or trace secrets, JWTs/refresh tokens, cookies, `Authorization` headers, or SQL bind parameters.

## Release Rules

- Never run `mvn -P release deploy`, push a release tag, press Publish on Central, or touch credentials, signing keys, `autoPublish` or `scripts/release-guard.py` unless the maintainer explicitly asks for that version in the current session (CONSTITUTION.md rule 12). Follow `docs/RELEASING.md` and the release checklist issue.

## Cross-OS & Concurrency Rules

- Close all open files, streams, `URLClassLoader`s, servers, and `Db` handles before temp directory cleanup so Windows file locks never fail tests.
- Normalize line endings cleanly (`LF` per `.gitattributes`, and normalize SQL/text hashes to `LF`).
- Never use `Thread.sleep` for synchronization in tests; use `CountDownLatch`, `CyclicBarrier`, `CompletableFuture`, or explicit condition polling with bounded timeouts.
- Keep queues, caches, and pools bounded, and remove active in-flight entries before completing futures.

## Reference apps

- [`bookmyshow-jolt`](https://github.com/THIRU-1074/bookmyshow-jolt) is the dogfood app, in its own repository: every workaround for a Jolt gap there carries `TODO(jolt#N)` citing an open issue. When a release fixes the issue, upgrade the app, delete the workaround, and mark the row done in its `docs/JOLT_GAPS.md`.
- Keep `examples/todos-solid` building and free of workarounds; it runs in the default reactor.

## Worktrees and workspace hygiene

Worktrees pile up fast with parallel agents and make the editor slow (file watching, search, git status). Clean up as you go:

- Before removing a worktree, confirm its work is safe: `git status --short` is clean (ignoring `target/`) and the branch is pushed or merged, or its commits are reported to the user. Never force-remove a worktree holding unpushed, unreported commits.
- When a task or job ends, remove its worktree: `git worktree remove <path>` (add `--force` only after the check above, to drop untracked `target/` output), then `git worktree prune`.
- Delete the local branch once it is merged: `git branch -d <branch>`. Delete the remote branch only when the user asks.
- Stop servers and other background processes you started, and delete scratch clones and temp directories.
- Keep at most the worktrees for jobs that are still running. If more than 3 exist when you start, list them with `git worktree list` and tell the user which look finished.
- Create worktrees only under `.claude/worktrees/` (git-ignored). Never inside `src/`.
- Hide them from the editor: add `.claude/worktrees` to `files.watcherExclude` and `search.exclude` in `.vscode/settings.json`.
