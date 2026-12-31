# Static files and SPAs

`Static` is a middleware that serves files from a directory (or from the class path). It handles content types, `index.html`, byte ranges and conditional requests, and it can fall back to `index.html` for single-page apps. Use it for assets, a documentation folder, or a built React/Vite front end.

## Minimal example

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.Static;
import java.nio.file.Path;
import java.util.Map;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create();
        app.get("/api/hello", (req, res) -> res.json(Map.of("hi", "there")));
        app.use(Static.serve("/", Path.of("public")));
        app.listen(8080).closeOnShutdown();
    }
}
```

```bash
curl -i http://127.0.0.1:8080/app.css
```

```http
HTTP/1.1 200 OK
Content-Type: text/css; charset=utf-8
ETag: "..."
Last-Modified: ...
Accept-Ranges: bytes
```

`Static.serve(prefix, dir)` answers `GET` and `HEAD` requests whose path starts with `prefix` and maps the rest of the path to a file under `dir`. Everything else (other methods, other paths, files that do not exist) falls through to the next handler, so your routes still work. `Static.serve(dir)` is the same as a prefix of `""`.

!!! note
    Static files are opt-in. Nothing is served until you register `Static`.

## Mounting under a prefix

```java
app.use(Static.serve("/assets", Path.of("public/assets")));
// GET /assets/logo.png serves public/assets/logo.png
```

A trailing slash on the prefix is ignored. A request for `/assets` itself or `/assets/...` is handled; `/assetsx` is not.

## Content types

The type comes from the file extension (case-insensitive). Text types carry `charset=utf-8`.

| Extensions | Content-Type |
| --- | --- |
| `html`, `htm` | `text/html; charset=utf-8` |
| `css` | `text/css; charset=utf-8` |
| `js`, `mjs` | `text/javascript; charset=utf-8` |
| `json`, `map` | `application/json; charset=utf-8` |
| `txt`, `csv`, `xml` | `text/plain`, `text/csv`, `application/xml` (all UTF-8) |
| `svg`, `png`, `jpg`/`jpeg`, `gif`, `webp`, `avif`, `ico` | the matching `image/*` type |
| `woff`, `woff2`, `ttf`, `otf` | `font/*` |
| `pdf`, `zip`, `wasm` | `application/pdf`, `application/zip`, `application/wasm` |
| `mp3`, `mp4`, `webm` | `audio/mpeg`, `video/mp4`, `video/webm` |
| anything else | `application/octet-stream` |

## Index files and directory redirects

- A request for a directory path ending in `/` serves `index.html` from that directory.
- A request for a directory without the trailing slash gets a `301` redirect to the same path with a slash (the query string is kept). This keeps relative links in the page working.
- If a directory has no `index.html`, the request falls through and ends as a normal 404.

## Caching and ranges

Every file response carries `ETag`, `Last-Modified` and `Accept-Ranges: bytes`. You get these without any code:

- **304 Not Modified** when `If-None-Match` or `If-Modified-Since` matches.
- **Single range** requests (`Range: bytes=0-99`, `bytes=100-`, `bytes=-500`) answer `206 Partial Content` with `Content-Range`. An unsatisfiable range answers `416` with `Content-Range: bytes */<size>`. Multiple ranges (a comma in the header) are ignored and the whole file is sent.
- **`If-Range`** is honoured: if the validator (an ETag or an HTTP date) no longer matches, the range is ignored and you get the full `200` body.

```bash
curl -i -H "Range: bytes=0-4" http://127.0.0.1:8080/hello.txt
```

```http
HTTP/1.1 206 Partial Content
Content-Range: bytes 0-4/12
Accept-Ranges: bytes
```

With [`Compress.gzip()`](middleware.md) registered before `Static`, text files such as HTML, CSS and JavaScript are compressed for clients that accept gzip. A compressed response has no `Accept-Ranges` header, because ranges apply to the uncompressed file.

For bytes that do not come from a file, such as an image stored in a database, `res.sendBytes("image/png", bytes)` gives the same `ETag`, `304` and range handling.

Static responses do not set `Cache-Control` themselves. To add long-lived caching for fingerprinted build assets, set the header in a middleware registered before `Static`:

```java
app.use((req, res, next) -> {
    if (req.path().startsWith("/assets/")) {
        res.cache(java.time.Duration.ofDays(365));
    }
    next.run();
});
app.use(Static.serve("/", Path.of("dist")));
```

The header set before `next.run()` stays on the response that `Static` sends.

## Single-page apps

A client-side router (React Router, Vue Router, SolidJS) needs the server to answer deep links such as `/todos/7` with `index.html`. Opt in with `spaFallback`:

```java
app.use(Static.serve("/", Path.of("dist")).spaFallback("index.html"));
```

The fallback only answers a request when all of these hold:

1. The method is `GET` or `HEAD`.
2. The `Accept` header includes `text/html`.
3. The last path segment has no dot (so `/app.js` and `/missing.png` stay 404s).
4. No file and no route answered the request.

Your own routes always win: `Static` runs the rest of the chain first and only serves `index.html` when the result is a "no route" 404. The fallback is sent with status `200`, and `index` must be a file under the served root.

!!! warning "fetch() and curl get 404"
    Browser navigations send `Accept: text/html,...`. `fetch()` and `curl` default to `Accept: */*`, so a deep link requested that way is a 404 by design. This is what keeps a mistyped API call from returning your HTML shell. Test the fallback with `curl -H "Accept: text/html" ...`.

### Serving a React/Vite build

Build the front end (`npm run build` writes `dist/`), then serve it next to your API:

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.Static;
import java.nio.file.Path;
import java.util.List;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create();
        app.get("/api/todos", (req, res) -> res.json(List.of("write docs")));
        app.use(Static.serve("/", Path.of("dist")).spaFallback("index.html"));
        app.listen(8080).closeOnShutdown();
    }
}
```

```bash
curl -i http://127.0.0.1:8080/api/todos                       # JSON from the route
curl -i http://127.0.0.1:8080/assets/index-abc123.js          # the built asset
curl -i -H "Accept: text/html" http://127.0.0.1:8080/todos/7  # index.html, 200
curl -i http://127.0.0.1:8080/api/nope                        # 404, no HTML
```

Keep the API under a prefix such as `/api` so that it never collides with front-end routes. During development, proxy `/api` to Jolt from the Vite dev server (`server.proxy` in `vite.config.js`) and let Vite serve the front end.

## Serving from the class path

To ship assets inside your jar, put them under `src/main/resources/static` and use:

```java
app.use(Static.classpath("/", "/static").spaFallback("index.html"));
```

`Static.classpath(root)`, `classpath(prefix, root)` and `classpath(prefix, root, ClassLoader)` follow the same rules as `serve`. The root must not be empty or contain a dot segment (`IllegalArgumentException`).

## Safety

- **Path traversal.** A request that tries to leave the root is answered `403`. The file must stay inside the root after normalisation and symlink resolution.
- **Dotfiles are hidden.** Any path segment that starts with `.` (for example `.env` or `.git/config`) is a 404.
- **Size cap.** A file larger than `JoltConfig.maxStaticFileBytes` (default 10 MB) is answered `413`, because files are read into memory. Raise it with `JoltConfig.defaults().maxStaticFileBytes(50L * 1024 * 1024)`, or serve very large files from a CDN or reverse proxy.
- **Only GET and HEAD.** Other methods never reach the file system.

You can also send a single file from a route with `res.sendFile(Path)` or `res.sendFile(root, relative)`; the second form applies the same path rules.

## Testing it

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.Static;
import in.jolt.test.JoltTest;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StaticTest {
    @Test
    void servesFilesAndFallsBack(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("index.html"), "<h1>app</h1>");
        App app = Jolt.create();
        app.use(Static.serve("/", root).spaFallback("index.html"));

        JoltTest t = JoltTest.of(app);
        t.get("/index.html").expect(200).header("Content-Type", "text/html; charset=utf-8");
        t.get("/todos/7").header("Accept", "text/html").expect(200).body("<h1>app</h1>");
        t.get("/todos/7").expect(404);
    }
}
```

## See also

- [Middleware](middleware.md)
- [Security defaults](security.md)
- [Deployment](deployment.md)
