---
name: steward
description: House rules for looking after PRs in this repository
user-invocable: false
disable-model-invocation: true
---

- Run `MAVEN_OPTS=-Xmx448m mvn -B compile` from `jolt-http-server` before pushing any fix.
- Never push to `main`.
- Never commit `hs_err_pid*.log`, `replay_pid*.log`, or `*.db` files.
- Leave comments about API design to the author.
