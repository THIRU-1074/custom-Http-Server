---
hide:
  - navigation
---

<div class="jolt-hero" markdown>

# Jolt

<p class="lead">An Express-style HTTP framework for Java 21. No annotations, no container, no runtime dependencies in the core, and secure defaults. It is built so that both people and AI coding agents can use it correctly.</p>

[Get started](getting-started/quickstart.md){ .md-button .md-button--primary }
[Read the guides](guides/index.md){ .md-button }
[View on GitHub](https://github.com/THIRU-1074/custom-Http-Server){ .md-button }

</div>

```java
import in.jolt.Jolt;
import java.util.Map;

public class Main {
    public static void main(String[] args) {
        var app = Jolt.create();
        app.get("/hello/:name", (req, res) ->
                res.json(Map.of("greeting", "Hello " + req.param("name"))));
        app.listen(8080);
    }
}
```

```bash
$ curl http://127.0.0.1:8080/hello/Ada
{"greeting":"Hello Ada"}
```

## Why Jolt

<div class="grid cards" markdown>

-   **Small and explicit**

    ---

    A route is one line and a server is a handful. Handlers are plain lambdas over `Request` and `Response`. There is no reflection magic to learn first.

    [Routing guide](guides/routing.md)

-   **Zero-dependency core**

    ---

    `jolt-core` uses the JDK only, and CI checks it on every build. Optional modules add JWT auth, JDBC, MCP and a dev server.

    [Modules](reference/modules.md)

-   **Secure by default**

    ---

    Jolt binds to loopback, and every limit is on out of the box. It rejects request smuggling and header injection. Risky features such as CORS, route listing, metrics, MCP and the dev plane are opt-in.

    [Security defaults](guides/security.md)

-   **Fast on virtual threads**

    ---

    It runs HTTP/1.1 keep-alive and pipelining with one virtual thread per connection, and includes TLS 1.2+, SSE, WebSockets and a pub/sub `Hub`.

    [Streaming](guides/streaming.md)

-   **Verifiable contracts**

    ---

    Scoped handlers receive the authenticated capability value as a typed argument, `RouteAudit` fails your build if a mutating route has no guard, and sealed outcomes are checked for completeness at startup. You can generate an OpenAPI spec, a TypeScript client and a drift test.

    [Features and capabilities](guides/features.md)

-   **Built for AI agents**

    ---

    It ships three short API sheets (`llms*.txt`), an in-memory test client, MCP tools, and a dev plane that can turn a reproduced bug into a regression test in one call.

    [AI agents](ai-agents.md)

</div>

## A slightly bigger example

This example adds JSON request logging, request ids, `application/problem+json` errors, a validated typed body and a test, all without a running socket.

=== "App"

    ```java
    import in.jolt.App;
    import in.jolt.Jolt;
    import in.jolt.JoltConfig;
    import in.jolt.Logger;
    import in.jolt.Reply;
    import in.jolt.RequestId;
    import in.jolt.Validate;

    public class Main {
        public record NewNote(String text) {}

        public record Note(int id, String text) {}

        public static App create() {
            var app = Jolt.create(JoltConfig.defaults().problemJson(true));
            app.use(RequestId.middleware());
            app.use(Logger.json());
            app.post("/notes", NewNote.class, (params, body) -> {
                Validate.check(r -> r.notBlank("text", body == null ? null : body.text()));
                return Reply.created(new Note(1, body.text()));
            });
            return app;
        }

        public static void main(String[] args) {
            create().listen(8080).closeOnShutdown();
        }
    }
    ```

=== "Test"

    ```java
    import in.jolt.test.JoltTest;
    import java.util.Map;
    import org.junit.jupiter.api.Test;

    class MainTest {
        @Test
        void createsAndValidatesNotes() {
            var t = JoltTest.of(Main.create());
            t.post("/notes").json(Map.of("text", "ship it")).send()
                    .expect(201)
                    .jsonEquals("text", "ship it");
            t.post("/notes").json(Map.of("text", "")).send()
                    .expect(422)
                    .problemError("text");
        }
    }
    ```

!!! note "Typed handler shape"
    The exact typed-handler signatures are covered in [Routing](guides/routing.md#typed-handlers). The [quickstart](getting-started/quickstart.md) walks through this app step by step.

## Install

=== "Maven"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-core</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

=== "Gradle (Kotlin)"

    ```kotlin
    implementation("io.github.thiru-1074:jolt-core:0.6.0")
    ```

=== "New project"

    ```bash
    mvn archetype:generate \
      -DarchetypeGroupId=io.github.thiru-1074 \
      -DarchetypeArtifactId=jolt-archetype \
      -DarchetypeVersion=0.6.0
    ```

Jolt needs JDK 21 or newer. See [Installation](getting-started/installation.md) for every module.

## Where to go next

| You want to... | Read |
|---|---|
| Build your first API step by step | [Your first API](getting-started/tutorial.md) |
| Look up an option or default | [Configuration reference](reference/configuration.md) |
| Structure a larger app | [Features and capabilities](guides/features.md) |
| Ship to production | [Deployment](guides/deployment.md) and [Security defaults](guides/security.md) |
| Debug with an AI agent | [Hot swap and the dev plane](guides/dev-plane.md) |
| See what changed | [Release notes](project/releases.md) |
