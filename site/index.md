---
hide:
  - navigation
  - toc
---

<section class="jh" aria-labelledby="jh-title">
  <div class="jh-bg" aria-hidden="true">
    <div class="jh-grid"></div>
    <div class="jh-orb jh-orb--a"></div>
    <div class="jh-orb jh-orb--b"></div>
    <div class="jh-orb jh-orb--c"></div>
    <span class="jh-spark" style="--x:12%;--d:0s"></span>
    <span class="jh-spark" style="--x:34%;--d:1.6s"></span>
    <span class="jh-spark" style="--x:58%;--d:0.8s"></span>
    <span class="jh-spark" style="--x:77%;--d:2.4s"></span>
    <span class="jh-spark" style="--x:91%;--d:1.1s"></span>
  </div>

  <div class="jh-copy">
    <a class="jh-badge" href="project/releases/">
      <span class="jh-badge-dot"></span> v0.6.0 is live on Maven Central <span aria-hidden="true">&rarr;</span>
    </a>

    <h1 id="jh-title" class="jh-title">
      <svg class="jh-bolt" viewBox="0 0 24 24" aria-hidden="true"><path d="M13 2 4.5 13.5H11L10 22l8.5-11.5H12L13 2Z"/></svg>
      <span class="jh-word" data-text="Jolt">Jolt</span>
    </h1>

    <p class="jh-tag">
      HTTP for Java that is
      <span class="jh-rotate-line"><span class="jh-rotate" data-words="Express-simple.|zero-dependency.|secure by default.|fast on virtual threads.|built for AI agents.">Express-simple.</span><span class="jh-caret" aria-hidden="true"></span></span>
    </p>

    <p class="jh-lead">Write a server the way you would in Express: plain lambdas, no annotations, no container. The core runs on the JDK alone, every limit is on by default, and the whole API fits in a few short sheets that you and your AI agent can read in one sitting.</p>

    <div class="jh-actions">
      <a class="md-button md-button--primary jh-btn" href="getting-started/quickstart/">Get started in 5 minutes</a>
      <a class="md-button jh-btn jh-btn--ghost" href="getting-started/tutorial/">Build your first API</a>
      <a class="md-button jh-btn jh-btn--ghost" href="https://github.com/THIRU-1074/custom-Http-Server">GitHub</a>
    </div>
  </div>

  <div class="jh-term" role="img" aria-label="A Jolt hello-world server in Java, and a curl request returning a JSON greeting">
    <div class="jh-term-bar">
      <span class="jh-dot jh-dot--r"></span><span class="jh-dot jh-dot--y"></span><span class="jh-dot jh-dot--g"></span>
      <span class="jh-term-title">Main.java</span>
    </div>
<pre class="jh-code" data-type><span class="k">var</span> app = <span class="t">Jolt</span>.<span class="f">create</span>();

app.<span class="f">get</span>(<span class="s">"/hello/:name"</span>, (req, res) -&gt;
    res.<span class="f">json</span>(<span class="t">Map</span>.<span class="f">of</span>(<span class="s">"greeting"</span>,
        <span class="s">"Hello "</span> + req.<span class="f">param</span>(<span class="s">"name"</span>))));

app.<span class="f">listen</span>(<span class="n">8080</span>);</pre>
    <div class="jh-term-bar jh-term-bar--inner"><span class="jh-term-title">terminal</span></div>
<pre class="jh-code jh-shell" data-type><span class="p">$</span> curl localhost:8080/hello/Ada
<span class="o">{"greeting":"Hello Ada"}</span></pre>
  </div>
</section>

<div class="jh-stats" markdown="0">
  <div class="jh-stat"><span class="jh-num" data-count="0">0</span><span class="jh-label">runtime dependencies in jolt-core</span></div>
  <div class="jh-stat"><span class="jh-num" data-count="1300" data-suffix="+">1300+</span><span class="jh-label">tests across the modules in 0.6.0</span></div>
  <div class="jh-stat"><span class="jh-num" data-count="8000" data-prefix="&le;">&le;8000</span><span class="jh-label">characters in the core API sheet</span></div>
  <div class="jh-stat"><span class="jh-num" data-count="21" data-prefix="JDK ">JDK 21</span><span class="jh-label">virtual thread per connection</span></div>
</div>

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
