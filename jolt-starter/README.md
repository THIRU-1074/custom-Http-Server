# Jolt starter

A vertical-slice todos API on [Jolt](https://github.com/THIRU-1074/custom-Http-Server) with RFC 9457 problem JSON, capability scopes, sealed outcomes, and live hot-swap. Copy this folder and build from it.

## Quick start

1. Install JDK 21 and Maven.
2. Copy this folder: `cp -r jolt-starter my-app && cd my-app`
3. Run the tests: `mvn -q test`
4. Start the server: `mvn -q exec:java` (set `PORT` to change the port, default `8080`)
5. Or run the hot-swap dev loop (`DevMain`):

```
mvn -q compile exec:exec -Dexec.executable=java "-Dexec.args=-cp %classpath app.DevMain"
```

6. Try it:

```
curl -X POST localhost:8080/todos -H 'Content-Type: application/json' -d '{"title":"learn Jolt"}'
curl localhost:8080/todos
curl -X DELETE localhost:8080/todos/1
```

When running `DevMain`, inspect `http://127.0.0.1:8080/_jolt/dev/status` and `http://127.0.0.1:8080/_jolt/dev/traces`, and check `target/contracts/api.d.ts` and `target/contracts/llms.txt`.

## Layout

- `src/main/java/app/Main.java`: application factory (`create()`), middleware, and production `main`.
- `src/main/java/app/TodoFeature.java`: vertical `Feature` slice with `Capability`, `OutcomeMap`, and `Validate`.
- `src/main/java/app/DevMain.java`: hot-swap development runner (`HotSwapServer`) with contract emission.
- `src/test/java/app/TodoAppTest.java`: in-memory `JoltTest`, `RouteAudit`, and `Contracts.verify` tests.
- `llms.txt`, `llms-extras.txt`, `llms-agent.txt`: Jolt API reference sheets for AI tools. `AGENTS.md` tells them how to use them.

The server binds to `127.0.0.1` only. To expose it, use `JoltConfig.defaults().bindAddress("0.0.0.0")`.
