# Installation

Jolt needs JDK 21 or newer. The core module has no runtime dependencies; the optional modules add the pieces listed below.

## Requirements

- JDK 21 or newer (`java -version` must report 21 or higher).
- Maven or Gradle.

!!! note
    `jolt-dev` compiles your sources while the app runs, so it needs a full JDK (not a JRE) at development time.

## Modules

All modules share the group `io.github.thiru-1074` and the version `0.6.0`.

| Module | Adds |
|---|---|
| `jolt-core` | The server, routing, middleware, JSON, validation, `JoltTest`. Required. |
| `jolt-auth` | JWT (HS256), Basic auth, roles, `PasswordHasher`, refresh tokens. Depends on `java-jwt`. |
| `jolt-db` | A small bounded JDBC pool with parameterized queries and migrations. You supply the JDBC driver. |
| `jolt-mcp` | Routes tagged with `.tool(...)` become MCP tools. |
| `jolt-dev` | Development-only hot swap and dev control plane. Do not ship it to production. |

`JoltTest` lives in `jolt-core`, so tests need only JUnit on top.

## Maven

=== "jolt-core"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-core</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

=== "jolt-auth"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-auth</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

=== "jolt-db"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-db</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

=== "jolt-mcp"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-mcp</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

=== "jolt-dev"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-dev</artifactId>
      <version>0.6.0</version>
    </dependency>
    ```

Set the compiler release to 21:

```xml
<properties>
  <maven.compiler.release>21</maven.compiler.release>
</properties>
```

## Gradle

=== "Groovy DSL"

    ```groovy
    java {
        toolchain { languageVersion = JavaLanguageVersion.of(21) }
    }

    dependencies {
        implementation 'io.github.thiru-1074:jolt-core:0.6.0'
        implementation 'io.github.thiru-1074:jolt-auth:0.6.0'   // optional
        implementation 'io.github.thiru-1074:jolt-db:0.6.0'     // optional
        implementation 'io.github.thiru-1074:jolt-mcp:0.6.0'    // optional
        implementation 'io.github.thiru-1074:jolt-dev:0.6.0'    // optional, development only
        testImplementation 'org.junit.jupiter:junit-jupiter:5.10.2'
    }

    test { useJUnitPlatform() }
    ```

=== "Kotlin DSL"

    ```kotlin
    java {
        toolchain { languageVersion.set(JavaLanguageVersion.of(21)) }
    }

    dependencies {
        implementation("io.github.thiru-1074:jolt-core:0.6.0")
        implementation("io.github.thiru-1074:jolt-auth:0.6.0")   // optional
        implementation("io.github.thiru-1074:jolt-db:0.6.0")     // optional
        implementation("io.github.thiru-1074:jolt-mcp:0.6.0")    // optional
        implementation("io.github.thiru-1074:jolt-dev:0.6.0")    // optional, development only
        testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    }

    tasks.test { useJUnitPlatform() }
    ```

!!! warning
    `jolt-dev` is for development. In a real project, keep it out of your production runtime classpath (a separate Gradle configuration or source set, or a Maven profile). The generated Maven project simply declares it as a normal dependency and starts `DevMain` only when you run the dev loop.

## Generate a project

The archetype creates a ready-to-run app (a `Feature`, tests, `DevMain`, and the `llms*.txt` sheets):

```bash
mvn archetype:generate \
  -DarchetypeGroupId=io.github.thiru-1074 \
  -DarchetypeArtifactId=jolt-archetype \
  -DarchetypeVersion=0.6.0
```

Maven prompts for your `groupId`, `artifactId`, `version` and `package`. It also asks for `joltVersion`, which defaults to `0.6.0`. See [Project layout](project-layout.md) for what you get.

## JitPack (alternative)

If you cannot use Maven Central, JitPack builds the same modules from the Git tags. The group is `com.github.THIRU-1074.custom-Http-Server` and the version carries a `v` prefix.

=== "Maven"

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
        <version>v0.6.0</version>
      </dependency>
    </dependencies>
    ```

=== "Gradle (Groovy)"

    ```groovy
    repositories {
        mavenCentral()
        maven { url 'https://jitpack.io' }
    }

    dependencies {
        implementation 'com.github.THIRU-1074.custom-Http-Server:jolt-core:v0.6.0'
    }
    ```

=== "Gradle (Kotlin)"

    ```kotlin
    repositories {
        mavenCentral()
        maven("https://jitpack.io")
    }

    dependencies {
        implementation("com.github.THIRU-1074.custom-Http-Server:jolt-core:v0.6.0")
    }
    ```

## Verify the install

Create `Main.java` in a new project that depends on `jolt-core`:

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.Server;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create();
        app.get("/ping", (req, res) -> res.text("pong"));
        Server server = app.listen(8080);
        System.out.println("Listening on http://127.0.0.1:" + server.port());
    }
}
```

Run it, then in another terminal:

```bash
curl -i http://127.0.0.1:8080/ping
```

```http
HTTP/1.1 200 OK
Content-Type: text/plain; charset=utf-8

pong
```

(`curl -i` also prints a few more headers, such as `Content-Length`.) If you see `pong`, the install works. Stop the server with Ctrl+C.

## Next

[Quickstart](quickstart.md) walks through your first endpoints and tests.
