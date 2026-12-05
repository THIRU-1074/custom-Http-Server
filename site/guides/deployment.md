# Deployment

A Jolt app is a plain Java 21 program: one JAR, no application server. This page shows how to package it, configure it from the environment, run it in a container, and make it behave on platforms that put a proxy in front.

## The main class

```java
import in.jolt.App;
import in.jolt.Config;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.Logger;
import in.jolt.RequestId;

public class Main {
    public static void main(String[] args) {
        Config cfg = Config.load();                          // env, then application.properties
        int port = cfg.integer("port", 8080);                // reads PORT

        JoltConfig config = JoltConfig.fromEnv();            // JOLT_BIND_ADDRESS, JOLT_MAX_BODY_BYTES, JOLT_MAX_CONNECTIONS
        App app = Jolt.create(config);
        app.use(RequestId.middleware());
        app.use(Logger.json());
        app.exposeMetrics();                                 // /_jolt/health for probes

        app.get("/", (req, res) -> res.text("hello"));
        app.listen(port).closeOnShutdown();
    }
}
```

`closeOnShutdown()` drains in-flight requests when the platform sends SIGTERM (see [Lifecycle](lifecycle.md)).

## Packaging

Build a single runnable ("fat") JAR with the Maven Shade plugin and set the main class in the manifest:

```xml
<build>
  <plugins>
    <plugin>
      <groupId>org.apache.maven.plugins</groupId>
      <artifactId>maven-shade-plugin</artifactId>
      <version>3.5.3</version>
      <executions>
        <execution>
          <phase>package</phase>
          <goals><goal>shade</goal></goals>
          <configuration>
            <createDependencyReducedPom>false</createDependencyReducedPom>
            <transformers>
              <transformer implementation="org.apache.maven.plugins.shade.resource.ManifestResourceTransformer">
                <mainClass>app.Main</mainClass>
              </transformer>
            </transformers>
            <filters>
              <filter>
                <artifact>*:*</artifact>
                <excludes>
                  <exclude>META-INF/*.SF</exclude>
                  <exclude>META-INF/*.DSA</exclude>
                  <exclude>META-INF/*.RSA</exclude>
                </excludes>
              </filter>
            </filters>
          </configuration>
        </execution>
      </executions>
    </plugin>
  </plugins>
</build>
```

Run `mvn -q package`, then `java -jar target/app-1.0.0.jar`. With only `jolt-core` the JAR is tiny; `jolt-auth` adds `java-jwt` and `jolt-db` needs your JDBC driver.

For simple environments you can also run from source with `mvn -q compile exec:java -Dexec.mainClass=app.Main`, but a built JAR is what you should deploy.

!!! note "Hot swap is a development tool"
    Do not ship `jolt-dev` in production images. Keep it a dev dependency and out of the fat JAR unless you mean to. See [Hot swap and the dev plane](dev-plane.md).

## Configuration through environment variables

Jolt reads these itself:

| Variable | Effect |
| --- | --- |
| `JOLT_BIND_ADDRESS` | bind address (default `127.0.0.1`); read by `JoltConfig.fromEnv()` |
| `JOLT_MAX_BODY_BYTES` | request body limit |
| `JOLT_MAX_CONNECTIONS` | connection limit |
| `JOLT_PROFILE` | profile for `Config.load()`, which then reads `application-<profile>.properties` |

A blank value counts as unset and an invalid value (not a positive integer, for the numeric ones) throws `IllegalArgumentException` naming the variable, so a typo fails at startup. The older `BIND_ADDRESS` is still read, with a deprecation warning, when `JOLT_BIND_ADDRESS` is unset.

`Config.load()` resolves your own keys from the environment first, then from `application.properties` (classpath and working directory). A key `db.url` is read from `db.url` or `DB_URL`:

```java
String jdbc = cfg.string("db.url");                       // ConfigException if missing
Duration timeout = cfg.duration("http.timeout", Duration.ofSeconds(5));   // 500ms, 30s, 5m, 2h, 1d or PT30S
String secret = cfg.string("jwt.secret");                 // JWT_SECRET
```

Missing or bad values throw `ConfigException` that names only the key, and `toString()` masks `secret`, `password` and `token` keys. Keep secrets in the environment or your platform's secret store, never in the JAR.

## Binding in containers

By default Jolt listens on `127.0.0.1` only. Inside a container that means the published port reaches nothing. Bind to all interfaces explicitly:

```bash
JOLT_BIND_ADDRESS=0.0.0.0
```

or in code, `JoltConfig.defaults().bindAddress("0.0.0.0")`. Jolt never does this on its own: exposing a port is a decision. Pair it with a proxy or network rules that restrict who can connect, and with `trustProxy` if a proxy sits in front (see [TLS and proxies](tls-proxies.md)).

`PORT` is not read by Jolt itself; your `main` passes it to `listen(...)`, as above.

## Docker

```dockerfile
# build
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package

# run
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/app-1.0.0.jar app.jar
ENV JOLT_BIND_ADDRESS=0.0.0.0 \
    PORT=8080 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
USER 1000
ENTRYPOINT ["java", "-jar", "app.jar"]
```

```bash
docker build -t myapp .
docker run --rm -p 8080:8080 -e JWT_SECRET="$(openssl rand -hex 32)" myapp
```

Use the exec form of `ENTRYPOINT`, as above, so the JVM is PID 1 and receives SIGTERM directly. With a shell form the shell receives the signal and the app is killed without draining.

### JVM flags for small containers

The JVM reads cgroup limits, so most defaults are already sensible. Useful tuning:

| Flag | Why |
| --- | --- |
| `-XX:MaxRAMPercentage=75` | size the heap as a share of container memory, leaving room for thread stacks and metaspace |
| `-XX:+ExitOnOutOfMemoryError` | let the orchestrator restart a process that ran out of memory instead of limping on |
| `-XX:+UseSerialGC` | lowest overhead on one CPU and a few hundred MB |
| `-Xss512k` | smaller platform-thread stacks; handlers run on virtual threads, so this rarely matters |
| `-XX:ActiveProcessorCount=2` | only if the JVM misreads CPU limits |

Because each connection runs on a virtual thread, you do not tune a thread pool. Tune `maxConnections` and the body limits instead.

## Platforms with a proxy (Render, Fly.io, Heroku)

Platforms terminate TLS at their edge and route traffic to your app. Check these points:

- **Bind and port.** Bind `0.0.0.0` and listen on the port the platform gives you in `PORT`. Heroku and Render set `PORT`; on Fly.io set the `internal_port` in `fly.toml` to match your app.
- **TLS is handled for you.** Do not configure `JoltConfig.tls` on these platforms. Use `secureCookies(true)` so cookies carry `Secure`.
- **Client address and scheme.** The platform proxy sets `X-Forwarded-For` and `X-Forwarded-Proto`. List its address range in `trustProxy(...)` if you use rate limiting or HSTS; check the platform's documentation for the range. Trusting an over-broad range lets clients forge the address.
- **Idle timeouts.** Platform proxies close connections that are silent for their idle timeout. Heroku documents 55 seconds; others use similar values and some are configurable. Keep SSE and WebSocket traffic flowing more often than that: `Hub.sse` sends a keep-alive comment every 15 seconds, and a hand-written stream should call `EventStream.comment("")` on a timer. Jolt's own `streamTimeouts(idle, max)` must also be longer than your keep-alive interval. See [Streaming](streaming.md).
- **Keep-alive races.** If you see sporadic `502` errors, raise `keepAliveTimeout` above the proxy's upstream idle timeout, for example `JoltConfig.fromEnv().keepAliveTimeout(Duration.ofSeconds(75))`.
- **Ephemeral disks.** A file database such as SQLite on the container filesystem is lost on redeploy. Use a mounted volume or a managed database. Also remember that the in-memory `RefreshTokens` store signs users out on every restart (see [Authentication](auth.md)).

## Health checks and readiness

Expose the built-in health endpoint and register checks for real dependencies:

```java
app.exposeMetrics();
app.health("database", () -> db.queryOne("SELECT 1", rs -> 1).isPresent());
```

`GET /_jolt/health` answers `200 {"status":"UP"}`, or `503` with per-check `UP` or `DOWN` and no error details when a check fails. Point your orchestrator at it:

```yaml
# Kubernetes
readinessProbe:
  httpGet: { path: /_jolt/health, port: 8080 }
  periodSeconds: 5
livenessProbe:
  httpGet: { path: /_jolt/health, port: 8080 }
  initialDelaySeconds: 10
  periodSeconds: 10
```

```toml
# fly.toml
[[http_service.checks]]
  path = "/_jolt/health"
  interval = "10s"
  timeout = "2s"
```

Consider a separate liveness path (a plain `app.get("/live", ...)` that returns 200) so a failing database does not make the orchestrator restart a healthy process. If you expose `/_jolt/metrics`, guard it: `app.exposeMetrics(guard)`.

## Graceful shutdown on SIGTERM

On SIGTERM the JVM runs the hook installed by `closeOnShutdown()`, which stops accepting connections, runs `onDraining` hooks, waits up to 5 seconds for in-flight requests and then runs `onStop` hooks. Make sure the platform's grace period (Kubernetes `terminationGracePeriodSeconds`, Docker `--stop-timeout`, Heroku's 30 seconds) is longer than that, and close streams in `onDraining`:

```java
Hub<String> hub = Hub.create();
app.onDraining(hub::closeAll);     // end SSE streams so the drain is not held up
app.onStop(db::close);             // release resources after requests finished
```

Rolling deploys then lose no requests: the platform stops routing, Jolt finishes what it has, and the process exits.

## Checklist

- [ ] `JOLT_BIND_ADDRESS=0.0.0.0` in the container, and the port reachable only through your proxy.
- [ ] Secrets from the environment (`JWT_SECRET` of 32 bytes or more), not from files in the image.
- [ ] `closeOnShutdown()` and exec-form `ENTRYPOINT`.
- [ ] `exposeMetrics(guard)` and a health check per dependency.
- [ ] `trustProxy(...)` set to the proxy range, `secureCookies(true)`.
- [ ] Keep-alives for streams shorter than every idle timeout on the path.
- [ ] A durable `RefreshStore` and a real database if you keep state.

## See also

- [Security defaults](security.md)
- [TLS and proxies](tls-proxies.md)
- [Lifecycle and scheduled tasks](lifecycle.md)
- [Observability](observability.md)
