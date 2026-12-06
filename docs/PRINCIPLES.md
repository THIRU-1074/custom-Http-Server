# Design principles

How Jolt stays flexible and easy to use without growing. Read with [CONSTITUTION.md](../CONSTITUTION.md);
the constitution is the hard rules, this is the design contract behind them.

## Ease of use

1. **Sensible defaults.** `Jolt.create().listen(port)` must give a safe, working server. Limits,
   timeouts and error handling are on out of the box.
2. **Configuration is optional and in one place.** Anything tunable goes through `JoltConfig`, with a
   default. No required setup, no config files, no annotations.
3. **Small, Express-shaped API.** A newcomer should guess the method name. A new public method needs an
   ADR (constitution rules 3 and 6); prefer extending an existing one.
4. **Risky features are opt-in.** CORS, route listing, static files, dev control planes, and MCP are off until enabled.

## Flexibility

5. **SPIs only where users must swap behaviour.** Today that means `JsonMapper`, codecs, error
   mappers, and `ActionStore`. Everything else stays a concrete class. A new SPI needs a real second
   implementation in mind, not a hypothetical one.
6. **No reflection beyond record binding and contract schemas.** No classpath scanning, no proxies, no runtime bytecode.
7. **Zero runtime dependencies in `jolt-core`.** Integrations live in optional modules.

## Performance

8. **The request hot path stays lean.** No allocation or locking is added to it without a benchmark
   showing no meaningful change (`benchmarks/guard/perf-guard.py` is a smoke check, not proof).
9. **Measure before claiming.** Numbers in docs come from a recorded run with machine and JDK
   noted; see `benchmarks/RESULTS.md`.

## Token-small docs (progressive disclosure)

10. **Three progressive-disclosure sheets with objective character budgets.** Keep entries readable and concise, one line per feature, split across three sheets:
    - `llms.txt` (<= 8,000 chars, `LlmsTxtBudgetTest`): core HTTP API, routing, middleware, JSON, auth/testing essentials.
    - `llms-extras.txt` (<= 12,000 chars, `LlmsExtrasBudgetTest`): protocol extras, codecs/caching, lifecycle, security, observability, `jolt-db`.
    - `llms-agent.txt` (<= 8,000 chars, `LlmsAgentBudgetTest`): `Capability`/`OutcomeMap` scopes, `Feature` slices, `Contracts`, `AsyncAction`, `PlanApply`, `HotSwapServer`, `JwtAuth` capabilities, `jolt-mcp`.
    Root sheets and `jolt-core/src/main/resources/META-INF/llms*.txt` copies must match byte-for-byte. Raising a limit needs an ADR (see ADR 0003, ADR 0007, ADR 0033).
11. **User-facing boilerplate stays small.** The Jolt benchmark app (`benchmarks/tokens/jolt`) may not grow more than 5% in non-whitespace characters without a reviewed baseline refresh, keeping size checks tokenizer-agnostic across LLM families.

## Agentic Ergonomics & Maintenance

12. **Single-turn, bounded, secret-free diagnostics.** Compiler diagnostics (`DevDiagnostic`), validation failures, and `problem+json` errors give actionable fields (`status`, `code`, `errors`, `requestId`, bounded excerpt) in one turn while stripping secrets, tokens, cookies, and SQL bind values.
13. **Compile-time and startup guardrails.** Prefer `Capability<C>`, sealed `OutcomeMap<T>`, `Feature` slice isolation, and `Contracts` generation so missing guards, unmapped outcomes, and route/contract drift fail at compile or startup time instead of on the first live request.
14. **Deterministic tests and bounded concurrency.** Bound queues, caches, and pools; remove active state before completing futures; close files/loaders/DB handles before temp cleanup (for Windows compatibility); and synchronize concurrent tests with latches/barriers rather than `Thread.sleep`.

## Checklist for a new feature

- Does it work with no configuration?
- Is the config an optional `JoltConfig` or options field?
- Is it one readable line in the right `llms*.txt` sheet, synced to `META-INF/`?
- Does it provide compile-time or startup guardrails and single-turn, secret-free diagnostics?
- Does it touch the hot path? If so, where is the benchmark?
- Are all tests deterministic (no `Thread.sleep`), and are resources closed cleanly across OSes?
