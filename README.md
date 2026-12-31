# Jolt

**An Express-style HTTP framework for Java, built from raw sockets.**

Documentation: **https://thiru-1074.github.io/custom-Http-Server/**

Write a Java web server the way you write one in Express.js: no annotations, no beans, no container to learn first. `jolt-core` has no runtime dependencies and needs JDK 21.

```java
var app = Jolt.create();
app.get("/hello/:name", (req, res) -> res.json(Map.of("greeting", "Hello " + req.param("name"))));
app.listen(8080);
```

## Install

Jolt is published on [Maven Central](https://central.sonatype.com/artifact/io.github.thiru-1074/jolt-core) (`io.github.thiru-1074`, `0.7.0`) and [JitPack](https://jitpack.io). Current release: `v0.7.0`.

Maven Central coordinates (`0.5.1`+):

```xml
<dependencies>
  <dependency>
    <groupId>io.github.thiru-1074</groupId>
    <artifactId>jolt-core</artifactId>
    <version>0.7.0</version>
  </dependency>
</dependencies>
```

JitPack coordinates (`v0.7.0`):

```xml
<repositories>
  <repository>
    <id>jitpack.io</id>
    <url>https://jitpack.io</url>
  </repository>
</repositories>

<dependencies>
  <dependency>
    <groupId>com.github.THIRU-1074.custom-Http-Server</groupId>
    <artifactId>jolt-core</artifactId>
    <version>v0.7.0</version>
  </dependency>
</dependencies>
```

Optional modules use the same group and version:

| Module | Adds |
|---|---|
| `jolt-auth` | JWT (HS256), Basic auth, roles, `PasswordHasher`, refresh tokens. Uses `java-jwt`. |
| `jolt-mcp` | Routes tagged with `.tool(...)` become MCP tools |
| `jolt-db` | Small bounded JDBC pool with parameterized queries, transactions (`TxMode.IMMEDIATE`, `READ_ONLY`), migrations and ordered SQLite writers |
| `jolt-dev` | Dev-only restart runner and error page |
| `jolt-archetype` | `mvn archetype:generate` scaffold (see `llms-extras.txt`) |

`jolt-starter/` is a standalone todos project to copy and start from.

## The story

I learned backend development with Express.js. A route is one line and a server is ten. In Java the standard answer is Spring Boot: annotations, dependency injection, auto-configuration and a lot of hidden machinery. It is powerful, but the entry barrier is high, and it is why many college students stay with Node.

So I asked: **what would a Java framework look like if it felt like Express?** To hide nothing, I built it from the lowest level: a `ServerSocket` and my own HTTP parser (v0.1.0). A review of that version found 15 real problems (L1-L15). The code was then rewritten as a multi-module library and each problem was closed. The record is in [docs/KRA.md](docs/KRA.md).

## What it does

Full API sheets: [llms.txt](llms.txt) (core), [llms-extras.txt](llms-extras.txt) (optional features) and [llms-agent.txt](llms-agent.txt) (agent-facing features). Design: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

| Area | Features |
|---|---|
| Routing and middleware | `get/post/put/delete/patch/head/options`, `:param`, `*`, regex constraints and optional params, `Router` mounting, route-level middleware, `RouteModule` and typed handlers, `onError` mappers |
| Request | Query, form, cookies, JSON into records, multipart, typed params (`req.param("id", Long.class)`), validation (422), JSON dates/UUID/enums/Optional |
| Response | `json/text/html/send/sendFile/sendBytes/redirect`, cookies, ETag and cache headers, in-memory `TtlCache` (LRU, single-flight loads), static files with Range, gzip, HTML templating, content negotiation and codecs, problem+json (opt-in) |
| Security | Request limits, request-smuggling and header-injection rejection, path traversal protection, loopback bind by default, security headers, CORS, CSRF, signed sessions, rate limiting |
| Auth (`jolt-auth`) | JWT, Basic, role checks, PBKDF2 `PasswordHasher`, refresh tokens with reuse detection |
| Transport | HTTP/1.1 keep-alive and pipelining on virtual threads, opt-in HTTP/2 (`JoltConfig.http2(true)`: ALPN over TLS, prior knowledge on cleartext; `req.protocol()`), TLS 1.2+, Expect: 100-continue, trusted-proxy headers, SSE (event ids, Last-Event-ID) and streaming, WebSocket, pub/sub `Hub` for both |
| Observability | Request logger, request IDs, opt-in `/_jolt/health` and `/_jolt/metrics` (Prometheus text), route listing and OpenAPI |
| Tooling | `JoltTest` in-memory client, `jolt-dev` restart runner, archetype, `JoltConfig.fromEnv()` |

Risky features (CORS, route listing, metrics, MCP, TLS, HTTP/2, static files) are off until enabled.

```mermaid
flowchart LR
    C[Client] -->|TCP| A[Accept loop + connection permit]
    A --> V[Virtual thread per connection]
    V --> P[HttpParser: size limits]
    P --> M[Middleware chain]
    M --> R[Route trie + handler]
    R --> E[Error mapping]
    E --> W[ResponseWriter]
    W -->|TCP| C
```

## AI-native

Jolt aims to be cheap for an AI coding tool to use correctly.

- [llms.txt](llms.txt) (<= 8,000 chars), [llms-extras.txt](llms-extras.txt) (<= 12,000 chars), and [llms-agent.txt](llms-agent.txt) (<= 8,000 chars): progressive-disclosure API sheets for AI tools. See [docs/AI_PLAYBOOK.md](docs/AI_PLAYBOOK.md).
- `JoltTest.of(app)`: requests without a socket, so an agent can test what it wrote.
- `jolt-mcp`: expose tagged routes as MCP tools. Checked with MCP Inspector 1.0.5 only.
- Self-sustaining verification: run `python scripts/jolt-check.py` (runs `jolt-lint.py`, `token-guard.py`, `jolt-core` zero-runtime-dep check, and `mvn -B verify`; `--full` adds `-P release`, the archetype smoke test and the starter build). `perf-guard.py` runs locally.

Token cost of the same todos API (auth, validation, one test), counted with tiktoken `cl100k_base` ([method and caveats](benchmarks/RESULTS.md)):

| Framework | Tokens |
|---|---:|
| Express | 789 |
| Jolt | 1017 |
| Javalin | 1172 |
| Spring Boot | 1320 |

Jolt is about 23% below Spring Boot and 13% below Javalin; Express is smaller than Jolt. The Jolt todo app (source plus pom, no tests) is 697 tokens and stayed there after 29 features, enforced by the token guard.

## Performance

Authenticated `GET /todos`, 50 clients, 20 s, 3 runs after warmup, via `benchmarks/guard/perf-guard.py`. One idle Windows machine (AMD Ryzen 5 5625U), JDK 24, client and server on the same host. Indicative only.

| Version | Median req/s |
|---|---:|
| v0.2.0 | 22,337 (runs 21.2k to 22.6k) |
| current main | 22,561 and 21,887 (two measurements) |

No regression within noise. In an earlier cross-framework run Jolt, Spring Boot and Javalin were statistically tied (run-to-run variance was larger than the gaps) and Express was about 5x lower. The v0.1.0 Postman test (50 VU, 1 min: 27.45 req/s, 295 ms average, [report](docs/baseline/v0.1-postman-report.html)) used a different tool, so it is not comparable. Linux and macOS were not measured.

## Project structure

```
jolt-core/        zero-dependency core (in.jolt, in.jolt.internal is not API)
jolt-auth/  jolt-mcp/  jolt-db/  jolt-dev/  jolt-archetype/
jolt-starter/     standalone todos project
examples/         todos-solid (SOLID reference)
scripts/          jolt-lint.py, jolt-check.py, release-guard.py
benchmarks/       tokens, load, verify, guard, mcp, RESULTS.md
docs/             KRA, ARCHITECTURE, SOLID, PRINCIPLES, AI_PLAYBOOK, RELEASING, adr/
site/             documentation site (MkDocs, published to GitHub Pages)
```

## Run the examples

Requires JDK 21 and Maven.

```bash
git clone https://github.com/THIRU-1074/custom-Http-Server.git
cd custom-Http-Server
mvn -B install -DskipTests
mvn -pl examples/todos-solid exec:java     # port 8080, or set PORT
```

The server binds to loopback by default (`JoltConfig.defaults()`). See [docs/examples.md](docs/examples.md). SOLID guide: [docs/SOLID.md](docs/SOLID.md).

## Contributing

Contributions are welcome, including AI-assisted ones. Start with an issue labelled [`good first issue`](https://github.com/THIRU-1074/custom-Http-Server/labels/good%20first%20issue), then follow [CONTRIBUTING.md](CONTRIBUTING.md): setup, the one check command (`python scripts/jolt-check.py`), commit rules and the PR flow.

- [CONSTITUTION.md](CONSTITUTION.md): the non-negotiable rules and how each is checked.
- [AGENTS.md](AGENTS.md): rules for AI coding agents.
- [SECURITY.md](SECURITY.md): report vulnerabilities privately.
- [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).

## Roadmap

- **v0.5.1 (released)**: Maven Central publication under `io.github.thiru-1074` ([#36](https://github.com/THIRU-1074/custom-Http-Server/issues/36), closed) completes all 30 planned v0.1-v0.5 issues (#7-#36).
- **v0.6.0 (released)** ([#120](https://github.com/THIRU-1074/custom-Http-Server/issues/120)): capability scopes, progressive-disclosure `llms-agent.txt`, cross-platform verification tooling, and next-wave framework refinements.
- **v0.7.0** ([notes](docs/RELEASE-0.7.0.md)): opt-in HTTP/2, ordered SQLite writers, `TxMode.READ_ONLY`, compressed static files and `sendBytes`.
- **Next**: the [open issues](https://github.com/THIRU-1074/custom-Http-Server/issues). Pick one up; see [Contributing](#contributing).

## Limitations

- Performance was measured on one Windows machine; Linux and macOS are unmeasured.
- The WebSocket implementation has not been run against the Autobahn conformance suite.
- TLS with client certificates is untested.
- `JoltTest` captures streams and SSE in memory but cannot upgrade to WebSocket; use a real socket for that.
- Sessions are signed, not encrypted.
