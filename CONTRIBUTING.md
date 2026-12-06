# Contributing

Thanks for helping build Jolt. Beginners and AI-assisted contributors are welcome. This page is everything you need, in the order you need it.

## 1. Pick something to work on

- Start with an issue labelled [`good first issue`](https://github.com/THIRU-1074/custom-Http-Server/labels/good%20first%20issue) or [`help wanted`](https://github.com/THIRU-1074/custom-Http-Server/labels/help%20wanted).
- Comment on the issue to claim it before you start, so two people do not do the same work.
- Have an idea that is not an issue yet? Open one first (bug report or feature request) and wait for a reply. New public API needs a design decision (an ADR) before code.
- Questions go in the issue you are working on. Security problems do not: see [SECURITY.md](SECURITY.md).

## 2. Set up

You need:

| Tool | Version | Why |
|---|---|---|
| JDK | 21 | Builds and tests |
| Maven | 3.9 or newer, on your `PATH` | Builds and tests |
| Python | 3.10 or newer, on your `PATH` | Lint and size checks, git hooks |
| Git | any recent | On Windows, use Git for Windows so the hooks can run |

```bash
git clone https://github.com/THIRU-1074/custom-Http-Server.git
cd custom-Http-Server
git config core.hooksPath .githooks   # turn on the repo hooks, once per clone
mvn -B install -DskipTests            # first build
```

The hooks check your commit message, lint and format-check staged Java files, block pushes to `main`, and run `mvn verify` before every push.

## 3. Make the change

1. Create a branch from `main`: `<type>/<short-kebab-description>`, for example `fix/put-method-map` or `docs/routing-guide`.
2. For a bug fix, write a failing test first. Every behaviour change needs a test.
3. Make the smallest change that does the job.
4. Format Java code with `mvn spotless:apply` before committing.

## 4. Check it

Run one command. It runs the same checks as CI:

```bash
python scripts/jolt-check.py          # lint, size guards, zero-dependency check, mvn -B verify
python scripts/jolt-check.py --full   # also release packaging, archetype smoke test, starter build
```

On a low-memory machine, run only one Maven build at a time.

## 5. Commit

Use [Conventional Commits](https://www.conventionalcommits.org/): `type(scope): subject`.

- Types: `feat`, `fix`, `refactor`, `test`, `docs`, `chore`, `perf`, `build`, `ci`.
- Scope is optional: `core`, `auth`, `mcp`, `db`, `dev`, `examples`, `site`.
- Subject: imperative, lower case, no trailing period, at most 72 characters, no emojis.
- One logical change per commit. A bug fix and its test go in the same commit.

Example: `fix(core): return 405 instead of 404 for a known path`

CI checks every commit message in your pull request, so the rules apply even if you skipped the hooks.

## 6. Open a pull request

1. Push your branch and open a PR against `main`. Fill in the template and link the issue (`Closes #123`).
2. CI runs on Ubuntu and Windows. It must be green.
3. A maintainer reviews it. Expect questions; push fixes as new commits on the same branch.
4. The maintainer merges it once CI passes and the review is approved.

## Using an AI coding agent

You are welcome to use Claude Code, Copilot, Cursor or any other agent.

- The agent reads [AGENTS.md](AGENTS.md) (Claude Code reads it through [CLAUDE.md](CLAUDE.md)). Point other tools at it.
- Give the agent [llms.txt](llms.txt) for the API, and [docs/AI_PLAYBOOK.md](docs/AI_PLAYBOOK.md) when building app code.
- You own the pull request. Read every line before you open it, run `python scripts/jolt-check.py`, and be ready to explain the change in review.
- Tick the AI-assisted box in the PR template. It is not held against you; it helps review.

## The rules behind review

[CONSTITUTION.md](CONSTITUTION.md) lists the non-negotiable rules and how each one is checked. [docs/PRINCIPLES.md](docs/PRINCIPLES.md) is the design contract behind them. In short:

- `jolt-core` takes no runtime dependencies.
- Every behaviour change ships with a test. Tests never use `Thread.sleep` to synchronize.
- New public API needs an ADR in `docs/adr/` (take the next free number).
- If public behaviour changes, update the matching `llms*.txt` sheet and copy it byte-for-byte to `jolt-core/src/main/resources/META-INF/`. Budgets: `llms.txt` 8,000, `llms-extras.txt` 12,000, `llms-agent.txt` 8,000 characters.
- No `System.out`, `printStackTrace`, narration comments or untracked `TODO`s in library code.
- Close files, class loaders and database handles before temp cleanup, so tests pass on Windows.

Size and speed guards are described in [benchmarks/guard/README.md](benchmarks/guard/README.md). Releases are maintainer-only; see [docs/RELEASING.md](docs/RELEASING.md).

## Conduct

Be kind and assume good intent. See [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).
