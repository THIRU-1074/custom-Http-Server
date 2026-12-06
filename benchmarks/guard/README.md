# Guards

Automated checks that keep Jolt's two selling points while features are added: no large
performance regression, and token-small docs and code.

| Guard | What it checks | Runs in CI |
|---|---|---|
| `LlmsTxtBudgetTest`, `LlmsExtrasBudgetTest` (jolt-core) | `llms.txt` <= 8,000 chars, `llms-extras.txt` <= 12,000 chars, and identical to `META-INF` copies | yes (`mvn verify`) |
| `token-guard.py` | Tokenizer-agnostic char caps (`llms.txt` <= 8,000, `llms-extras.txt` <= 12,000, `llms-agent.txt` <= 8,000 when present), `[WARN]` > 85%, `META-INF` parity, and `jolt_app_nonws_chars` (+5% over `token-baseline.json`) | yes (`lint-and-docs`) |
| `jolt-lint.py` | Banned APIs/comments/emojis, untracked TODOs, `META-INF` parity, and zero non-test deps in `jolt-core` | yes (`lint-and-docs`) |
| `perf-guard.py` | median req/s and latency of the todo app against `baseline.json` | **no**, local only |

## perf-guard.py

```
python benchmarks/guard/perf-guard.py --baseline benchmarks/guard/baseline.json
```

Builds jolt-core, compiles the todo app from `benchmarks/tokens/jolt` with `GuardApp.java` (picks the
port), starts it on a free loopback port, warms up for 8 s, then runs `benchmarks/load/Load.java`
(50 clients, 20 s) three times. It writes the median req/s and median mean latency to `last-run.json`
and exits 1 if req/s drops more than 15% or latency rises more than 25% against the baseline. The app
process is always stopped in a `finally` block.

This is a **smoke guard, not a benchmark**. Client and server share one machine and run-to-run
variance is large, so the thresholds are generous and only catch big regressions. Use
`benchmarks/RESULTS.md` methodology for real numbers. It is not run in CI because shared runners are
too noisy.

### Baselines are per machine

CPU differs across machines, so `baseline.json` stores a machine id (OS, CPU name, logical CPUs) and
the JDK. If the id does not match the current machine, the script prints a warning, records
`last-run.json` and exits 0 without comparing.

Refresh the baseline on your machine, on an otherwise idle system, after an intended change:

```
python benchmarks/guard/perf-guard.py --write-baseline
```

## token-guard.py

```
python benchmarks/guard/token-guard.py
python benchmarks/guard/token-guard.py --write-baseline   # after an intended, reviewed increase
```

All hard checks are tokenizer-agnostic so they work cleanly with Python stdlib alone:

- Progressive-disclosure sheets: `llms.txt <= 8000` chars, `llms-extras.txt <= 12000` chars, and
  `llms-agent.txt <= 8000` chars (when present). Any sheet above 85% of its cap prints `[WARN]`.
  If a matching `jolt-core/src/main/resources/META-INF/<sheet>` copy exists, it must match the root
  file byte-for-byte.
- Todo app conciseness: `benchmarks/tokens/jolt` (`src/main/**/*.java` + `pom.xml`) non-whitespace
  character count (`jolt_app_nonws_chars`) must stay within +5% of `token-baseline.json`.
- Informational tokens: when `tiktoken` (`cl100k_base`) is installed, token counts are printed
  alongside char counts for visibility; missing `tiktoken` or minor tokenizer variance never fails
  the guard.
