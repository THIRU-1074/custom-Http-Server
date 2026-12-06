# Agent rules

- Read [llms.txt](llms.txt), [llms-extras.txt](llms-extras.txt), and [llms-agent.txt](llms-agent.txt) before writing code.
- Build new capabilities as vertical `Feature` slices registered in `src/main/java/app/Main.java`.
- Protect mutating routes with `Capability` scopes, map sealed outcomes with `OutcomeMap`, and declare response contracts with `.returns(...)`.
- Iterate with `app.DevMain` (`HotSwapServer`), checking `/_jolt/dev/status` for compile/load diagnostics and `/_jolt/dev/traces` for recent requests (`FlightRecorder` `RequestTrace`s; filter with `?status=5xx&path=&requestId=`). Add `app.use(FlightRecorder.bounded(n).middleware())` to keep traces in a running app.
- Run `mvn -q test` after every change and keep `JoltTest`, `RouteAudit`, and `Contracts.verify` assertions passing in `src/test/java/app`.
- Add no dependencies beyond Jolt and JUnit; keep handlers concise and free of comments that restate the code.
