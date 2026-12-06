# Your first API

You will build a small notes API: list, fetch, create and delete notes. Along the way you will use the pieces Jolt apps are made of: a `Feature` slice, typed handlers, validation with problem+json errors, a `Capability` that guards writes, an `OutcomeMap` for delete, request ids, JSON logs, a health endpoint, tests with `JoltTest`, and hot swap with `jolt-dev`.

The code follows the layout of `jolt-starter` (the project the archetype generates), so every pattern here is one the starter and its tests exercise. Allow about 30 minutes.

??? note "What the finished API looks like"

    | Method and path | Auth | Result |
    |---|---|---|
    | `GET /notes` | none | `200` `{"items":[...]}` |
    | `GET /notes/:id` | none | `200` a note, or `404` |
    | `POST /notes` | `X-Api-Key` | `201` the new note, `422` on invalid input |
    | `DELETE /notes/:id` | `X-Api-Key` | `204`, or `404` |
    | `GET /_jolt/health` | none | `200` `{"status":"UP",...}` |

## 1. Create the project

Use the archetype (Maven prompts for the coordinates; use package `app` to match this tutorial):

```bash
mvn archetype:generate \
  -DarchetypeGroupId=io.github.thiru-1074 \
  -DarchetypeArtifactId=jolt-archetype \
  -DarchetypeVersion=0.6.0
```

Or create the folder yourself with this `pom.xml`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>app</groupId>
  <artifactId>notes-api</artifactId>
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
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-dev</artifactId>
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
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.13.0</version>
        <configuration>
          <release>21</release>
        </configuration>
      </plugin>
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
          <mainClass>app.Main</mainClass>
        </configuration>
      </plugin>
    </plugins>
  </build>
</project>
```

All Java files below go in `src/main/java/app/` (and tests in `src/test/java/app/`). If you used the archetype, replace its `TodoFeature` and `TodoAppTest` with the notes versions.

## 2. The application factory

`Main.create()` builds the whole app and returns it without starting a server. Tests and the dev runner both call it.

```java
package app;

import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.Logger;
import in.jolt.RequestId;

public class Main {

    public static App create() {
        App app = Jolt.create(JoltConfig.defaults().problemJson(true));
        app.use(RequestId.middleware());
        app.use(Logger.json());
        app.feature(new NotesFeature());
        app.exposeMetrics();
        app.exposeRoutes();
        return app;
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        var server = create().listen(port).closeOnShutdown();
        System.out.println("Listening on http://127.0.0.1:" + server.port());
    }
}
```

What each line does:

- `problemJson(true)` turns every error response into [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) `application/problem+json` (step 5).
- `RequestId.middleware()` gives every request an id, echoes it as `X-Request-Id`, and puts it in error bodies (step 8).
- `Logger.json()` logs one JSON line per request (step 8). Middleware runs in registration order, so `RequestId` is registered first and the logger can read the id.
- `app.feature(...)` registers a vertical slice.
- `exposeMetrics()` adds `GET /_jolt/health` and `GET /_jolt/metrics`. `exposeRoutes()` adds `GET /_jolt/routes` and `GET /_jolt/openapi.json`.

!!! warning
    `/_jolt/metrics` and `/_jolt/routes` are unauthenticated. Pass a guard (`exposeMetrics(guard)`) or leave them out when the server is reachable from untrusted networks.

## 3. The Notes feature: read routes

A `Feature` is one slice of your API: a name, a base path, and a `register` method that adds routes to an isolated router. Start with the records and the two read routes.

```java
package app;

import in.jolt.Feature;
import in.jolt.FeatureContext;
import in.jolt.HttpException;
import java.util.List;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class NotesFeature implements Feature {

    public record NewNote(String title, String body) {}

    public record Note(int id, String title, String body) {}

    public record NoteList(List<Note> items) {}

    private final ConcurrentSkipListMap<Integer, Note> notes = new ConcurrentSkipListMap<>();
    private final AtomicInteger ids = new AtomicInteger();

    @Override
    public String name() {
        return "notes";
    }

    @Override
    public String basePath() {
        return "/notes";
    }

    @Override
    public void register(FeatureContext ctx) {
        var routes = ctx.routes();

        routes.get("/", p -> new NoteList(List.copyOf(notes.values())))
                .returns(NoteList.class)
                .tool("List all notes");

        routes.get(
                        "/:id",
                        p -> {
                            int id = p.param("id", int.class);
                            Note note = notes.get(id);
                            if (note == null) {
                                throw new HttpException(404, "Note " + id + " not found");
                            }
                            return note;
                        })
                .returns(Note.class)
                .tool("Fetch a note by id");
    }
}
```

Points to notice:

- Route paths are relative to `basePath()`. `"/"` here is `GET /notes`.
- `p -> ...` is a typed handler: it takes `Params` and returns a value, which Jolt writes as JSON with status 200.
- `p.param("id", int.class)` converts the path value and answers `400` if it is not an int.
- `.returns(Note.class)` records the response type for the generated TypeScript client, OpenAPI and `llms.txt`. `.tool("...")` marks the route as an MCP tool when you add `jolt-mcp`.
- A feature must start with a lowercase letter in its name (`[a-z][a-z0-9_-]{0,63}`) and its `basePath` must start with `/`.

Compile and run:

```bash
mvn -q compile exec:java
```

```bash
curl -i http://127.0.0.1:8080/notes
```

```http
HTTP/1.1 200 OK
Content-Type: application/json; charset=utf-8
X-Request-Id: c743ffa3e7c4f795

{"items":[]}
```

Your request id will differ.

## 4. A guarded write route

Reads are public, but writes should need permission. Jolt models this with a `Capability<C>`: a named pair of a *guard* (middleware that authorizes the request) and an *extractor* (turns the authorized request into a typed value your handler receives).

Add these imports to `NotesFeature`:

```java
import in.jolt.Capability;
import in.jolt.Reply;
import in.jolt.Validate;
import java.util.Optional;
```

Add a constant next to the fields:

```java
private static final String API_KEY = System.getenv().getOrDefault("NOTES_API_KEY", "dev-key");
```

!!! warning
    `dev-key` is a placeholder so the tutorial runs. In production, load a real secret and use a real mechanism such as `jolt-auth`'s `JwtAuth` (`jwt.capability()` gives you a ready-made `Capability<Principal>`). See [Authentication](../guides/auth.md).

At the top of `register`, define the capability, then add the scoped route after the read routes:

```java
Capability<String> writer =
        Capability.of(
                "notes.write",
                (req, res, next) -> {
                    if (!API_KEY.equals(req.header("X-Api-Key"))) {
                        throw new HttpException(401, "Missing or invalid API key");
                    }
                    next.run();
                },
                req -> Optional.ofNullable(req.header("X-Actor")).orElse("anonymous"));
```

```java
routes.scoped(
        writer,
        sr -> {
            sr.post(
                            "/",
                            NewNote.class,
                            (actor, p, in) -> {
                                Validate.check(
                                        rules ->
                                                rules.notBlank("title", in.title())
                                                        .size("title", in.title(), 1, 80));
                                Note note =
                                        new Note(
                                                ids.incrementAndGet(),
                                                in.title(),
                                                in.body() == null ? "" : in.body());
                                notes.put(note.id(), note);
                                return Reply.created(note);
                            })
                    .returns(Note.class)
                    .tool("Create a note");
        });
```

How this works:

- Inside `routes.scoped(writer, sr -> ...)`, every route runs the guard first. A guard that throws `HttpException(401, ...)` stops the request before your handler runs.
- Handlers on a `ScopedRouter` get the extracted value first: `(actor, p, in)` is the actor string, the `Params`, and the parsed `NewNote` body.
- `Reply.created(note)` answers `201` with the note as JSON.
- `Validate.check` collects every failed rule, then throws one `ValidationException` (status 422) listing all of them.

Try it (restart the server first):

```bash
curl -i -X POST http://127.0.0.1:8080/notes \
  -H 'Content-Type: application/json' -d '{"title":"Buy milk"}'
```

```http
HTTP/1.1 401 Unauthorized
Content-Type: application/problem+json; charset=utf-8

{"type":"about:blank","title":"Unauthorized","status":401,"detail":"Missing or invalid API key","requestId":"2a55b790e14b4e22"}
```

```bash
curl -i -X POST http://127.0.0.1:8080/notes \
  -H 'X-Api-Key: dev-key' -H 'X-Actor: ada' \
  -H 'Content-Type: application/json' -d '{"title":"Buy milk","body":"2 litres"}'
```

```http
HTTP/1.1 201 Created
Content-Type: application/json; charset=utf-8

{"id":1,"title":"Buy milk","body":"2 litres"}
```

## 5. Validation and problem+json errors

Send a blank title:

```bash
curl -i -X POST http://127.0.0.1:8080/notes \
  -H 'X-Api-Key: dev-key' \
  -H 'Content-Type: application/json' -d '{"title":"  "}'
```

```http
HTTP/1.1 422 Unprocessable Entity
Content-Type: application/problem+json; charset=utf-8

{"type":"about:blank","title":"Unprocessable Entity","status":422,"detail":"Validation failed","errors":{"title":"must not be blank"},"requestId":"07732fb65a7a67d2"}
```

Every error now has the same shape: `type`, `title`, `status`, `detail`, optionally `errors` (per field) and `requestId`. Ask for a missing note and you get the same shape:

```bash
curl -i http://127.0.0.1:8080/notes/9
```

```http
HTTP/1.1 404 Not Found
Content-Type: application/problem+json; charset=utf-8

{"type":"about:blank","title":"Not Found","status":404,"detail":"Note 9 not found","requestId":"649e4552ff32f96a"}
```

Without `problemJson(true)` the same errors are plain text (`Note 9 not found`) and validation errors are `{"errors":{"title":"must not be blank"}}`. See [Validation and errors](../guides/errors.md).

An exception you did not map and that is not an `HttpException` becomes a plain `500 Internal Server Error` without its message, and the real exception is logged server-side.

## 6. Delete with an OutcomeMap

Delete can end two ways: the note is gone, or it never existed. Model both as a sealed type and map each case to a status. The compiler and `OutcomeMap` together make sure you cannot forget one.

Add the sealed type inside `NotesFeature`, next to the records:

```java
public sealed interface DeleteOutcome permits DeleteOutcome.Deleted, DeleteOutcome.NotFound {
    record Deleted() implements DeleteOutcome {}

    record NotFound(String error) implements DeleteOutcome {}
}
```

Add `import in.jolt.OutcomeMap;`, build the map in `register`, and add the route inside the `scoped` block, after the `post`:

```java
OutcomeMap<DeleteOutcome> deleteOutcomes =
        OutcomeMap.of(DeleteOutcome.class)
                .onNoContent(DeleteOutcome.Deleted.class)
                .on(DeleteOutcome.NotFound.class, 404)
                .build();
```

```java
sr.delete(
                "/:id",
                deleteOutcomes,
                (actor, p) -> {
                    int id = p.param("id", int.class);
                    if (notes.remove(id) == null) {
                        return new DeleteOutcome.NotFound("Note " + id + " not found");
                    }
                    return new DeleteOutcome.Deleted();
                })
        .tool("Delete a note by id");
```

`build()` throws `IllegalStateException` if any leaf subtype of the sealed type has no status, so adding a new outcome later without mapping it fails at startup, not in production. The body of a mapped outcome is the record serialized as JSON; with problem+json its fields are merged into the problem document:

```bash
curl -i -X DELETE http://127.0.0.1:8080/notes/1 -H 'X-Api-Key: dev-key'
```

```http
HTTP/1.1 204 No Content
```

Run it again and the note is gone:

```http
HTTP/1.1 404 Not Found
Content-Type: application/problem+json; charset=utf-8

{"type":"about:blank","title":"Not Found","status":404,"error":"Note 1 not found","requestId":"414d7a799fe8695b"}
```

## 7. Health endpoint

`app.exposeMetrics()` already serves `GET /_jolt/health`. A feature can add its own check through `ctx.health`, which prefixes the name with the feature name. Add one line at the top of `register`:

```java
ctx.health("store", () -> true);
```

```bash
curl http://127.0.0.1:8080/_jolt/health
```

```json
{"status":"UP","checks":{"notes.store":"UP"}}
```

If a check does not return `true`, the endpoint answers `503` with `"status":"DOWN"`. In a real app the check would ping your database.

## 8. Request ids and JSON logs

You already registered both middleware. Send a request with your own id:

```bash
curl -i http://127.0.0.1:8080/notes/1 -H 'X-Request-Id: demo-123'
```

The response echoes `X-Request-Id: demo-123`. An incoming id is kept only if it matches `[A-Za-z0-9._-]{1,64}`; otherwise Jolt generates a random 16-hex id. Error bodies carry the same value as `requestId`, so a user can quote it to you.

`Logger.json()` writes one line per request to the `in.jolt.requests` logger at INFO. With the JDK's default logging it looks like this on stderr:

```text
INFO: {"ts":"2026-12-05T12:53:45.735670600Z","method":"GET","path":"/notes/1","route":"/notes/:id","feature":"notes","status":200,"durationMs":1,"requestId":"demo-123"}
```

The log contains the path and the matched route pattern, the feature, status and duration. It never contains query strings, headers, cookies or bodies. See [Observability](../guides/observability.md).

## 9. The finished feature

Here is the complete `NotesFeature.java` with all the pieces together:

```java
package app;

import in.jolt.Capability;
import in.jolt.Feature;
import in.jolt.FeatureContext;
import in.jolt.HttpException;
import in.jolt.OutcomeMap;
import in.jolt.Reply;
import in.jolt.Validate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class NotesFeature implements Feature {

    public record NewNote(String title, String body) {}

    public record Note(int id, String title, String body) {}

    public record NoteList(List<Note> items) {}

    public sealed interface DeleteOutcome permits DeleteOutcome.Deleted, DeleteOutcome.NotFound {
        record Deleted() implements DeleteOutcome {}

        record NotFound(String error) implements DeleteOutcome {}
    }

    private static final String API_KEY = System.getenv().getOrDefault("NOTES_API_KEY", "dev-key");

    private final ConcurrentSkipListMap<Integer, Note> notes = new ConcurrentSkipListMap<>();
    private final AtomicInteger ids = new AtomicInteger();

    @Override
    public String name() {
        return "notes";
    }

    @Override
    public String basePath() {
        return "/notes";
    }

    @Override
    public void register(FeatureContext ctx) {
        ctx.health("store", () -> true);

        Capability<String> writer =
                Capability.of(
                        "notes.write",
                        (req, res, next) -> {
                            if (!API_KEY.equals(req.header("X-Api-Key"))) {
                                throw new HttpException(401, "Missing or invalid API key");
                            }
                            next.run();
                        },
                        req -> Optional.ofNullable(req.header("X-Actor")).orElse("anonymous"));

        OutcomeMap<DeleteOutcome> deleteOutcomes =
                OutcomeMap.of(DeleteOutcome.class)
                        .onNoContent(DeleteOutcome.Deleted.class)
                        .on(DeleteOutcome.NotFound.class, 404)
                        .build();

        var routes = ctx.routes();

        routes.get("/", p -> new NoteList(List.copyOf(notes.values())))
                .returns(NoteList.class)
                .tool("List all notes");

        routes.get(
                        "/:id",
                        p -> {
                            int id = p.param("id", int.class);
                            Note note = notes.get(id);
                            if (note == null) {
                                throw new HttpException(404, "Note " + id + " not found");
                            }
                            return note;
                        })
                .returns(Note.class)
                .tool("Fetch a note by id");

        routes.scoped(
                writer,
                sr -> {
                    sr.post(
                                    "/",
                                    NewNote.class,
                                    (actor, p, in) -> {
                                        Validate.check(
                                                rules ->
                                                        rules.notBlank("title", in.title())
                                                                .size("title", in.title(), 1, 80));
                                        Note note =
                                                new Note(
                                                        ids.incrementAndGet(),
                                                        in.title(),
                                                        in.body() == null ? "" : in.body());
                                        notes.put(note.id(), note);
                                        return Reply.created(note);
                                    })
                            .returns(Note.class)
                            .tool("Create a note");

                    sr.delete(
                                    "/:id",
                                    deleteOutcomes,
                                    (actor, p) -> {
                                        int id = p.param("id", int.class);
                                        if (notes.remove(id) == null) {
                                            return new DeleteOutcome.NotFound(
                                                    "Note " + id + " not found");
                                        }
                                        return new DeleteOutcome.Deleted();
                                    })
                            .tool("Delete a note by id");
                });
    }
}
```

## 10. Test it with JoltTest

`JoltTest` drives the app in memory, through the same routing, middleware and error handling as a live server. Create `src/test/java/app/NotesAppTest.java`:

```java
package app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import in.jolt.test.JoltTest;
import in.jolt.test.RouteAudit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class NotesAppTest {

    private static final String KEY = "dev-key";

    private final JoltTest http = JoltTest.of(Main.create());

    @Test
    void startsEmpty() {
        http.get("/notes").expect(200).jsonEquals("items", List.of());
    }

    @Test
    void writesNeedTheApiKey() {
        http.post("/notes").json(Map.of("title", "x")).expect(401);
        http.delete("/notes/1").expect(401);
    }

    @Test
    void createsAndFetchesANote() {
        var created =
                http.post("/notes")
                        .header("X-Api-Key", KEY)
                        .json(Map.of("title", "Buy milk", "body", "2 litres"))
                        .expect(201);
        assertEquals(
                new NotesFeature.Note(1, "Buy milk", "2 litres"),
                created.json(NotesFeature.Note.class));
        http.get("/notes/1").expect(200).jsonEquals("title", "Buy milk");
    }

    @Test
    void rejectsBlankTitleWithProblemJson() {
        http.post("/notes")
                .header("X-Api-Key", KEY)
                .json(Map.of("title", "  "))
                .expect(422)
                .problemError("title", "must not be blank");
    }

    @Test
    void unknownNoteIsA404() {
        http.get("/notes/99").expect(404).jsonEquals("detail", "Note 99 not found");
        http.get("/notes/abc").expect(400);
    }

    @Test
    void deleteUsesTheOutcomeMap() {
        http.post("/notes").header("X-Api-Key", KEY).json(Map.of("title", "x")).expect(201);
        http.delete("/notes/1").header("X-Api-Key", KEY).expect(204);
        http.delete("/notes/1").header("X-Api-Key", KEY).expect(404);
    }

    @Test
    void echoesTheRequestId() {
        http.get("/notes")
                .header("X-Request-Id", "demo-123")
                .expect(200)
                .header("X-Request-Id", "demo-123");
    }

    @Test
    void reportsHealth() {
        http.get("/_jolt/health").expect(200).jsonEquals("status", "UP");
    }

    @Test
    void passesRouteAudit() {
        RouteAudit.of(Main.create())
                .requireCapabilityOnMutations()
                .requireTypedContracts()
                .requireFeatureOwnership()
                .requireProblemJson()
                .assertClean();
    }
}
```

```bash
mvn -q test
```

Each test builds a fresh `Main.create()`, so notes do not leak between tests. `RouteAudit` is the guard rail for agents and humans alike: it fails the test if a mutating route has no capability, a route declares neither `.returns(...)` nor an `OutcomeMap`, a route belongs to no feature, or `problemJson` is off. Jolt's own `/_jolt/*` routes are exempt.

!!! note
    The tests assume the default key. If you set `NOTES_API_KEY` in your environment, unset it when running them.

## 11. Run with hot swap

`jolt-dev` can recompile your sources while the app runs and swap the new code in, keeping the old version live if the new one does not compile. Create `src/main/java/app/DevMain.java`:

```java
package app;

import in.jolt.dev.Dev;
import in.jolt.dev.HotSwapOptions;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public class DevMain {

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        var dev =
                Dev.hotSwap(
                        HotSwapOptions.of(Main.class.getName(), Path.of("src/main/java"))
                                .port(port)
                                .resourceDir(Path.of("src/main/resources"))
                                .discoveryFile(Path.of(".jolt-dev.json"))
                                .emitContracts(
                                        Path.of("target/contracts/api.d.ts"),
                                        Path.of("target/contracts/llms.txt")));
        var done = new CountDownLatch(1);
        Runtime.getRuntime()
                .addShutdownHook(
                        new Thread(
                                () -> {
                                    dev.close();
                                    done.countDown();
                                },
                                "jolt-dev-shutdown"));
        String base = "http://127.0.0.1:" + dev.port();
        System.out.println("Dev server listening on " + base);
        System.out.println("Status: " + base + "/_jolt/dev/status");
        System.out.println("Traces: " + base + "/_jolt/dev/traces");
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            dev.close();
        }
    }
}
```

`HotSwapOptions.of(factoryClass, srcDir)` names the class with the `create()` factory and the folder to watch. Start it with `exec:exec` (not `exec:java`), so the runner sees the full classpath:

```bash
mvn -q compile exec:exec -Dexec.executable=java "-Dexec.args=-cp %classpath app.DevMain"
```

```text
Dev server listening on http://127.0.0.1:8080
Status: http://127.0.0.1:8080/_jolt/dev/status
Traces: http://127.0.0.1:8080/_jolt/dev/traces
```

Now change something. In `NotesFeature`, edit the 404 message in the `GET /:id` route to `"No note with id " + id` and save. Request `GET /notes/9` again: the new message appears without restarting the process.

```bash
curl http://127.0.0.1:8080/_jolt/dev/status
```

The status JSON reports `generation` (it increases on each successful swap), `status` (`OK`, `COMPILE_ERROR` or `LOAD_ERROR`), and any compiler diagnostics. Introduce a syntax error and the status becomes `COMPILE_ERROR` while requests keep hitting the last good version. Recent requests are at `/_jolt/dev/traces` (filter with `?status=5xx`, `?path=` or `?requestId=`).

!!! warning
    The state your feature holds in memory (the notes map) belongs to the app instance, so each successful swap builds a fresh app and starts with an empty store.

!!! note
    The dev endpoints under `/_jolt/dev/*` are loopback-only and exist only while `DevMain` runs. Never include `jolt-dev` in a production runtime. Details are in [Hot swap and the dev plane](../guides/dev-plane.md).

`DevMain` also writes `.jolt-dev.json` (port, pid and the dev URLs) so tools and agents can find the running server, and regenerates `target/contracts/api.d.ts` and `target/contracts/llms.txt` after every swap.

## Where next

- [Project layout](project-layout.md) explains each file in a generated project and how to add features.
- [Features and capabilities](../guides/features.md) and [Contracts and OpenAPI](../guides/contracts.md) go deeper on what you used here.
- Swap the in-memory map for [jolt-db](../guides/database.md).
- Add real authentication with [jolt-auth](../guides/auth.md).
