# Quickstart

In about five minutes you will run a server, call it with curl, add a JSON endpoint with a typed POST body, and test it without opening a socket.

You need JDK 21 and Maven. If you would rather start from a generated project, see [Installation](installation.md#generate-a-project).

## 1. Create the project

Make a folder with this `pom.xml`:

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>demo</groupId>
  <artifactId>hello-jolt</artifactId>
  <version>1.0.0</version>

  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>

  <dependencies>
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-core</artifactId>
      <version>0.6.0</version>
    </dependency>
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <version>5.10.2</version>
      <scope>test</scope>
    </dependency>
  </dependencies>

  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <version>3.2.5</version>
      </plugin>
      <plugin>
        <groupId>org.codehaus.mojo</groupId>
        <artifactId>exec-maven-plugin</artifactId>
        <version>3.2.0</version>
        <configuration>
          <mainClass>demo.Main</mainClass>
        </configuration>
      </plugin>
    </plugins>
  </build>
</project>
```

## 2. Hello world

Create `src/main/java/demo/Main.java`:

```java
package demo;

import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.Server;

public class Main {

    public static void main(String[] args) {
        App app = Jolt.create();
        app.get("/hello", (req, res) -> res.text("Hello, Jolt"));

        Server server = app.listen(8080);
        System.out.println("Listening on http://127.0.0.1:" + server.port());
    }
}
```

Handlers take `(Request req, Response res)` and may throw. Register every route and middleware before `listen`.

## 3. Run it and curl it

```bash
mvn -q compile exec:java
```

```text
Listening on http://127.0.0.1:8080
```

In another terminal:

```bash
curl -i http://127.0.0.1:8080/hello
```

```http
HTTP/1.1 200 OK
Content-Type: text/plain; charset=utf-8

Hello, Jolt
```

!!! note
    Jolt binds to `127.0.0.1` by default, so only your own machine can reach it. To accept outside connections, set `JoltConfig.defaults().bindAddress("0.0.0.0")` explicitly. See [Security defaults](../guides/security.md).

An unknown path gets a helpful 404:

```bash
curl -i http://127.0.0.1:8080/helo
```

```http
HTTP/1.1 404 Not Found
Content-Type: text/plain; charset=utf-8

No route GET /helo, did you mean GET /hello?
```

## 4. A JSON endpoint with a path parameter

Stop the server. Add three records to the `Main` class and these routes to `main`, before `app.listen`:

```java
record Greeting(String message) {}

record NewUser(String name) {}

record User(int id, String name) {}
```

```java
// inside main, before app.listen(...); add: import in.jolt.Reply;
AtomicInteger ids = new AtomicInteger();   // import java.util.concurrent.atomic.AtomicInteger;

app.get("/greet/:name", p -> new Greeting("Hello, " + p.param("name")));

app.get("/users/:id", p -> new User(p.param("id", int.class), "Ada"));

app.post("/users", NewUser.class, (p, in) -> Reply.created(new User(ids.incrementAndGet(), in.name())));
```

These are *typed handlers*. They take a `Params` (path and query values) and return a value. Jolt writes it as JSON with status 200. A typed POST also gets the parsed request body as its second argument. Returning `Reply.created(...)` sends 201 instead.

Restart and try them:

```bash
curl -i http://127.0.0.1:8080/greet/Grace
```

```http
HTTP/1.1 200 OK
Content-Type: application/json; charset=utf-8

{"message":"Hello, Grace"}
```

```bash
curl -i -X POST http://127.0.0.1:8080/users \
  -H 'Content-Type: application/json' -d '{"name":"Ada"}'
```

```http
HTTP/1.1 201 Created
Content-Type: application/json; charset=utf-8

{"id":1,"name":"Ada"}
```

`p.param("id", int.class)` converts the path value. A bad value is a 400 that names the parameter:

```bash
curl -i http://127.0.0.1:8080/users/abc
```

```http
HTTP/1.1 400 Bad Request
Content-Type: text/plain; charset=utf-8

Invalid path parameter 'id': expected int
```

A body that is not valid JSON is also a 400 (`Body is not valid JSON at char N`). The wrong method on a known path is a 405 with an `Allow` header.

## 5. Test it with JoltTest

`JoltTest` runs requests against your `App` in memory. It goes through the same routing, middleware and error handling as a live server, without a socket.

Move your route setup into a `create()` method so tests can build the app. The complete `Main.java` now looks like this:

```java
package demo;

import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.Reply;
import in.jolt.Server;
import java.util.concurrent.atomic.AtomicInteger;

public class Main {

    record Greeting(String message) {}

    record NewUser(String name) {}

    record User(int id, String name) {}

    public static App create() {
        App app = Jolt.create();
        AtomicInteger ids = new AtomicInteger();

        app.get("/hello", (req, res) -> res.text("Hello, Jolt"));
        app.get("/greet/:name", p -> new Greeting("Hello, " + p.param("name")));
        app.get("/users/:id", p -> new User(p.param("id", int.class), "Ada"));
        app.post("/users", NewUser.class,
                (p, in) -> Reply.created(new User(ids.incrementAndGet(), in.name())));
        return app;
    }

    public static void main(String[] args) {
        Server server = create().listen(8080);
        System.out.println("Listening on http://127.0.0.1:" + server.port());
    }
}
```

Create `src/test/java/demo/MainTest.java`:

```java
package demo;

import in.jolt.test.JoltTest;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MainTest {

    private final JoltTest http = JoltTest.of(Main.create());

    @Test
    void saysHello() {
        http.get("/hello").expect(200).body("Hello, Jolt");
    }

    @Test
    void createsUser() {
        http.post("/users").json(Map.of("name", "Ada"))
                .expect(201)
                .jsonEquals("name", "Ada");
    }

    @Test
    void rejectsBadId() {
        http.get("/users/abc").expect(400);
    }
}
```

```bash
mvn -q test
```

`expect(status)` fails the test with a readable message if the status differs, and returns a result you can keep asserting on (`body`, `bodyContains`, `jsonEquals`, `header`).

## Next

- Build a complete API with validation, errors and hot swap in [Your first API](tutorial.md).
- Learn the routing rules in the [routing guide](../guides/routing.md).
- Read more about tests in [Testing with JoltTest](../guides/testing.md).
