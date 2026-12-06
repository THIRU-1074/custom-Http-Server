# Contributing

Contributions are welcome, from people and from AI coding agents. Jolt keeps a small public API and a high bar for correctness, so a few rules apply to every change. The full guide is [`CONTRIBUTING.md`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/CONTRIBUTING.md); this page summarises it.

Start with an issue labelled [`good first issue`](https://github.com/THIRU-1074/custom-Http-Server/labels/good%20first%20issue) or [`help wanted`](https://github.com/THIRU-1074/custom-Http-Server/labels/help%20wanted), and comment on it to claim it.

## The constitution

[`CONSTITUTION.md`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/CONSTITUTION.md) is the project's contract, with a table of how each rule is checked. In short:

1. `jolt-core` has zero runtime dependencies.
2. It is secure by default: every limit is on, and every risky feature is opt-in.
3. The public API stays small and Express-shaped. Anything in an `internal` package is not API.
4. Every behaviour change ships with a test, and a bug fix starts with a failing test.
5. No silent failure: every request gets a response.
6. The API sheets (`llms*.txt`) stay within their character budgets, and new public API needs an [ADR](adrs.md).
7. The workspace is left clean.
8. Machine-verifiable contracts are preferred over prose.
9. Diagnostics are bounded and contain no secrets.
10. Concurrency is deterministic and resources are bounded.
11. Code, sheets, archetype, reference apps and CI do not drift apart.
12. Publishing is gated, human-approved and irreversible (see [Releases](#releases)).

## Set up

You need JDK 21, Maven 3.9 or newer, Python 3.10 or newer, and Git (Git for Windows on Windows).

```bash
git clone https://github.com/THIRU-1074/custom-Http-Server.git
cd custom-Http-Server
git config core.hooksPath .githooks   # commit-msg, lint, spotless, pre-push verify
mvn -B install -DskipTests
python scripts/jolt-check.py          # the same checks as CI
```

Add `--full` to also run the release-packaging check, the archetype smoke test and the starter build.

## Workflow

- Branch from `main` as `<type>/<short-kebab-description>`, for example `feat/route-trie`.
- Use Conventional Commits, `type(scope): subject`, with a subject of at most 72 characters. Types are `feat`, `fix`, `refactor`, `test`, `docs`, `chore`, `perf`, `build` and `ci`.
- Make one logical change per commit. A fix and its failing test go together.
- Open a PR against `main` and link the issue (`Closes #123`). CI runs on Ubuntu and Windows, checks every commit message, and must pass before a maintainer reviews and merges.

### Pull request checklist

- [ ] `python scripts/jolt-check.py` passes locally
- [ ] Behaviour changes have tests (bug fixes: failing test and fix in one commit)
- [ ] No new runtime dependency in `jolt-core`
- [ ] Public API additions have an ADR in `docs/adr/`
- [ ] If public behaviour changed: `llms*.txt` updated, within budget, and copied to `jolt-core/src/main/resources/META-INF/`
- [ ] Resources closed before temp cleanup, `LF` line endings, no `Thread.sleep` sync in tests
- [ ] Commits follow Conventional Commits, one logical change each
- [ ] AI-assisted: I used an AI agent and reviewed every line of this change

## For AI agents

You may use any AI coding agent. It follows [`AGENTS.md`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/AGENTS.md) and the [AI agents page](../ai-agents.md); it does not commit or push unless asked, and never publishes a release on its own. You own the pull request: read every line, run the checks, and tick the AI-assisted box.

Report security problems privately (see [`SECURITY.md`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/SECURITY.md)). Everyone follows the [code of conduct](https://github.com/THIRU-1074/custom-Http-Server/blob/main/CODE_OF_CONDUCT.md).

## Releases

Maven Central versions can never be changed or deleted, so publishing has several layers of control (see [`docs/RELEASING.md`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/RELEASING.md)):

| Control | How |
|---|---|
| Release versions only | `maven-enforcer-plugin` in the `release` profile |
| Tagged, merged, green commit | `scripts/release-guard.py` checks for an annotated tag `vX.Y.Z` on `origin/main` whose CI checks all passed |
| Consistent versions and notes | The guard checks every module, the archetype default, the `llms-extras.txt` copies and `docs/RELEASE-X.Y.Z.md` |
| Never republish | The guard refuses a version that is already on Central |
| Runs before upload | Maven runs the guard in the `deploy` phase before `central-publishing-maven-plugin` |
| Human approval | `autoPublish=false`: a maintainer presses Publish in the Central portal |
| Tracked | A **Release checklist** issue per version |
