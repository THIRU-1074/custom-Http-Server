## What and why

## Checklist

- [ ] `python scripts/jolt-check.py` and `mvn -B verify` pass locally
- [ ] Behavior changes have tests (bug fixes: failing test and fix in one commit)
- [ ] No new runtime dependency in `jolt-core`
- [ ] Public API additions have an ADR in `docs/adr/`
- [ ] `llms*.txt` sheets stay under char budgets (`8000` / `12000` / `8000`) and match `jolt-core/src/main/resources/META-INF/llms*.txt`
- [ ] Cross-OS & concurrency: resources closed before temp cleanup, `LF` line endings, no `Thread.sleep` sync in tests
- [ ] No `System.out`, `printStackTrace`, narration comments or untracked TODOs in library code
- [ ] Commits are atomic Conventional Commits
