# ADR 0033: AI-driven development constitution and 3-sheet progressive disclosure

## Status
Accepted.

## Context
`CONSTITUTION.md` Rule 6 ("Token-small is a feature") was originally enforced through ADR 0003 and ADR 0007 using single-tokenizer (`cl100k_base`) token caps on `llms.txt` and `llms-extras.txt`. As Jolt added agent-native capabilities (`Capability`, `OutcomeMap`, `Contracts`, `Feature`, `AsyncAction`, `PlanApply`, `Dev.hotSwap`, `JwtAuth` capabilities, and `jolt-mcp` tooling), three problems emerged:

1. **Single-tokenizer subjectivity.** Counting `cl100k_base` tokens reflects one legacy OpenAI tokenizer. Different LLM families (Claude, Gemini, Llama, newer OpenAI tokenizers) tokenize punctuation, Java signatures, and compact prose differently, making a single `cl100k_base` threshold arbitrary across models.
2. **Unreadable prose compression.** Tight token caps on a monolithic `llms-extras.txt` forced contributors to strip spaces and articles until entries became dense shorthand that degrades agent comprehension and increases misreads.
3. **Missing agent-engineering guardrails.** Jolt's AI-first workflow relies on compile-time contracts, structured bounded diagnostics, deterministic concurrency, and zero drift across documentation, bundled `META-INF` sheets, archetypes, reference apps, and CI, none of which were explicitly codified in `CONSTITUTION.md`.

## Decision
1. **Amend `CONSTITUTION.md`**:
   - Refine **Rule 6** to require progressive-disclosure concise sheets (`llms.txt`, `llms-extras.txt`, `llms-agent.txt`) and concise user-facing boilerplate, while preserving the requirement that growing the public API requires an ADR.
   - Add **Rule 8 (Machine-verifiable contracts over prose)**: prefer compile-time and startup-checked structures (`Capability`, `OutcomeMap`, `Contracts`, route specs / audits) over undocumented prose conventions.
   - Add **Rule 9 (Single-turn, bounded, secret-free diagnostics)**: return structured, bounded diagnostics (`status`, `code`, field errors, `requestId`, bounded excerpt); never log or expose secrets, tokens, cookies, or SQL bind values.
   - Add **Rule 10 (Deterministic concurrency and bounded resources)**: bound queues, caches, and pools; remove active state before completing futures; use deterministic latches/barriers instead of `Thread.sleep` synchronization in tests.
   - Add **Rule 11 (Zero drift across code, `llms*.txt` + `META-INF` copies, archetype, Reference apps, and CI)**: keep sheets, bundled `META-INF` resources, archetype, reference apps, and CI guards synchronized.
2. **Adopt the 3-sheet progressive-disclosure architecture** enforced by deterministic UTF-8 character budgets in `jolt-core` tests and `scripts/jolt-check.py`:
   - `llms.txt` (<= 8,000 chars, `LlmsTxtBudgetTest`): core HTTP API, routing, middleware, JSON, auth/testing essentials, and 1-line pointers to the companion sheets.
   - `llms-extras.txt` (<= 12,000 chars, `LlmsExtrasBudgetTest`): protocol extras, response codecs/caching, lifecycle, security, observability, and `jolt-db` core.
   - `llms-agent.txt` (<= 8,000 chars, `LlmsAgentBudgetTest`): `Capability`/`OutcomeMap` scopes, `Feature` slices & namespaced migrations, `Contracts` emitter, `AsyncAction`, `PlanApply`, `HotSwapServer` (`Dev.hotSwap`), `JwtAuth` capabilities, and `jolt-mcp`.
   - All three root sheets must match their bundled `jolt-core/src/main/resources/META-INF/llms*.txt` copies byte-for-byte.
3. **Replace single-tokenizer boilerplate guards with objective non-whitespace character checks**:
   - Measure user-facing boilerplate conciseness on `benchmarks/tokens/jolt` via non-whitespace character counts with a +5% budget over the reviewed baseline, removing any dependency on `tiktoken` or model-specific tokenizers.

## Consequences
- Agents read only the sheets needed for a task (`llms.txt` first, then `llms-extras.txt` and/or `llms-agent.txt`), keeping context lean without sacrificing readability.
- Character budgets and non-whitespace boilerplate checks are fast, offline, deterministic across OSes, and independent of external tokenizer packages.
- `CONSTITUTION.md`, `AGENTS.md`, `docs/PRINCIPLES.md`, `CONTRIBUTING.md`, `.github/pull_request_template.md`, and `docs/AI_PLAYBOOK.md` share a single coherent contract for both human contributors and AI agents.
