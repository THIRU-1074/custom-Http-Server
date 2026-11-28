# Build and review

- The server lives in `jolt-http-server` (Maven). Build and run with `mvn compile exec:java` from that folder. The demo app listens on port 5007.
- There is no test suite yet, so a green build is not proof. Exercise changes by hand and say what you ran.
- Run one build at a time with `MAVEN_OPTS=-Xmx448m`; the dev machine has little RAM.
- Never push to `main`. Never commit `hs_err_pid*.log`, `replay_pid*.log`, or `*.db` files.
- `/code-review` and `/ship` read this file. Add a rule only after the same review comment appears on at least two PRs.

# Review rules

- Known limitations are tracked in `docs/KRA.md`. A change should not make one worse (unbounded threads, sleep-polling, hardcoded secrets, no size limits).
- No hardcoded secrets or credentials.
- Public API changes need a note in the README.
