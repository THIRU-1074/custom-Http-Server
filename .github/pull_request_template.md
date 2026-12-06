## What and why

Closes #

## Checklist

- [ ] `python scripts/jolt-check.py` passes locally
- [ ] Behaviour changes have tests (bug fixes: failing test and fix in one commit)
- [ ] No new runtime dependency in `jolt-core`
- [ ] Public API additions have an ADR in `docs/adr/`
- [ ] If public behaviour changed: `llms*.txt` updated, within budget, and copied to `jolt-core/src/main/resources/META-INF/`
- [ ] Resources closed before temp cleanup, `LF` line endings, no `Thread.sleep` sync in tests
- [ ] Commits follow Conventional Commits, one logical change each
- [ ] AI-assisted: I used an AI agent and reviewed every line of this change
