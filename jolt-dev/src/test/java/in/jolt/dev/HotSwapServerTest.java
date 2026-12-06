package in.jolt.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.JoltConfig;
import in.jolt.JsonMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HotSwapServerTest {

    private static final JsonMapper JSON = JoltConfig.defaults().jsonMapper();

    @TempDir Path tempDir;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void fullHotSwapLifecycleControlPlaneAndAutoWatcher() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src"));
        Path appFile = Files.createDirectories(srcDir.resolve("sample")).resolve("SampleApp.java");
        Path discFile = tempDir.resolve(".jolt-dev.json");
        Path tsFile = tempDir.resolve("out/api.gen.ts");
        Path llmsFile = tempDir.resolve("out/app-llms.txt");

        Files.writeString(appFile, sampleSource("v1", false), StandardCharsets.UTF_8);

        HotSwapOptions options =
                HotSwapOptions.of("sample.SampleApp", srcDir)
                        .port(0)
                        .debounce(Duration.ofMillis(80))
                        .discoveryFile(discFile)
                        .emitContracts(tsFile, llmsFile);

        int port;
        try (HotSwapServer server = Dev.hotSwap(options)) {
            port = server.port();
            assertTrue(port > 0);

            HttpResponse<String> helloV1 = get(port, "/hello");
            assertEquals(200, helloV1.statusCode());
            assertEquals("v1", helloV1.body());

            HttpResponse<String> greetV1 = get(port, "/greet");
            assertEquals(200, greetV1.statusCode());
            assertTrue(greetV1.body().contains("\"v1\""));

            HotSwapStatus st1 = readStatus(get(port, "/_jolt/dev/status"));
            assertEquals(1, st1.generation());
            assertEquals("OK", st1.status());
            assertTrue(st1.routes().stream().anyMatch(r -> r.path().equals("/hello")));
            assertTrue(st1.routes().stream().anyMatch(r -> r.path().equals("/greet")));

            assertTrue(Files.exists(discFile));
            Map<?, ?> disc = JSON.read(Files.readAllBytes(discFile), Map.class);
            assertEquals(port, ((Number) disc.get("port")).intValue());
            assertEquals(ProcessHandle.current().pid(), ((Number) disc.get("pid")).longValue());
            assertEquals(1, ((Number) disc.get("generation")).intValue());
            assertEquals("OK", disc.get("status"));

            assertTrue(Files.exists(tsFile));
            assertTrue(Files.exists(llmsFile));
            assertTrue(Files.readString(tsFile).contains("Greeting"));
            assertTrue(Files.readString(llmsFile).contains("/greet"));

            Files.writeString(appFile, sampleSource("v2", true), StandardCharsets.UTF_8);
            HotSwapStatus st2 = readStatus(post(port, "/_jolt/dev/reload"));
            assertTrue(st2.generation() >= 2);
            assertEquals("OK", st2.status());
            assertEquals("v2", get(port, "/hello").body());
            assertTrue(Files.readString(tsFile).contains("version"));
            assertTrue(Files.readString(llmsFile).contains("version"));

            Files.writeString(
                    appFile,
                    "package sample; public class SampleApp { broken syntax here }",
                    StandardCharsets.UTF_8);
            HotSwapStatus broken = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals(st2.generation(), broken.generation());
            assertEquals("COMPILE_ERROR", broken.status());
            assertNotNull(broken.lastError());
            assertFalse(broken.diagnostics().isEmpty());
            DevDiagnostic diag = broken.diagnostics().get(0);
            assertTrue(diag.file().endsWith("SampleApp.java"));
            assertTrue(diag.line() > 0);
            assertFalse(diag.message().isBlank());
            assertEquals("v2", get(port, "/hello").body());

            Files.writeString(appFile, sampleSource("v3", true), StandardCharsets.UTF_8);
            HotSwapStatus st3 = readStatus(post(port, "/_jolt/dev/reload"));
            assertTrue(st3.generation() > broken.generation());
            assertEquals("OK", st3.status());
            assertEquals("v3", get(port, "/hello").body());

            Files.writeString(appFile, sampleSource("v4", true), StandardCharsets.UTF_8);
            awaitBody(port, "/hello", "v4");
            HotSwapStatus st4 = readStatus(get(port, "/_jolt/dev/status"));
            assertTrue(st4.generation() > st3.generation());
            assertEquals("OK", st4.status());
        }

        assertFalse(Files.exists(discFile));
        assertThrows(IOException.class, () -> get(port, "/hello"));
    }

    @Test
    void loadErrorPreservesLastGoodAppAndProxyMapsAppErrors() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src"));
        Path appFile = Files.createDirectories(srcDir.resolve("sample")).resolve("MappedApp.java");

        String valid =
                """
                package sample;

                import in.jolt.App;
                import in.jolt.Jolt;
                import in.jolt.Reply;
                import java.util.Map;

                public final class MappedApp {
                    public static App app() {
                        App app = Jolt.create();
                        app.onError(IllegalStateException.class, e -> Reply.status(418, Map.of("err", e.getMessage())));
                        app.get("/hello", (req, res) -> res.text("ok"));
                        app.get("/boom", (req, res) -> {
                            throw new IllegalStateException("teapot");
                        });
                        return app;
                    }
                }
                """;
        Files.writeString(appFile, valid, StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(HotSwapOptions.of("sample.MappedApp", srcDir).port(0))) {
            HttpResponse<String> boom = get(server.port(), "/boom");
            assertEquals(418, boom.statusCode());
            assertTrue(boom.body().contains("teapot"));

            String brokenLoad =
                    """
                    package sample;

                    import in.jolt.App;

                    public final class MappedApp {
                        public static App app() {
                            throw new RuntimeException("bad factory");
                        }
                    }
                    """;
            Files.writeString(appFile, brokenLoad, StandardCharsets.UTF_8);
            HotSwapStatus failed = readStatus(post(server.port(), "/_jolt/dev/reload"));
            assertEquals(1, failed.generation());
            assertEquals("LOAD_ERROR", failed.status());
            assertTrue(failed.lastError().contains("bad factory"));
            assertEquals("ok", get(server.port(), "/hello").body());
        }
    }

    @Test
    void supportsCreateMethodAndSupplierFactoryAndIgnoresNonJavaChanges() throws Exception {
        Path createSrc = Files.createDirectories(tempDir.resolve("create-src"));
        Path createFile =
                Files.createDirectories(createSrc.resolve("sample")).resolve("CreateApp.java");
        Files.writeString(
                createFile,
                """
                package sample;

                import in.jolt.App;
                import in.jolt.Jolt;

                public final class CreateApp {
                    public static App create() {
                        App app = Jolt.create();
                        app.get("/who", (req, res) -> res.text("create"));
                        return app;
                    }
                }
                """,
                StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(
                        HotSwapOptions.of("sample.CreateApp", createSrc)
                                .port(0)
                                .debounce(Duration.ofMillis(50)))) {
            assertEquals("create", get(server.port(), "/who").body());
            Files.writeString(createSrc.resolve("readme.txt"), "ignored", StandardCharsets.UTF_8);
            Thread.sleep(250);
            assertEquals(1, server.status().generation());
        }

        Path supSrc = Files.createDirectories(tempDir.resolve("sup-src"));
        Path supFile =
                Files.createDirectories(supSrc.resolve("sample")).resolve("SupplierApp.java");
        Files.writeString(
                supFile,
                """
                package sample;

                import in.jolt.App;
                import in.jolt.Jolt;
                import java.util.function.Supplier;

                public final class SupplierApp implements Supplier<App> {
                    @Override
                    public App get() {
                        App app = Jolt.create();
                        app.get("/who", (req, res) -> res.text("supplier"));
                        return app;
                    }
                }
                """,
                StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(HotSwapOptions.of("sample.SupplierApp", supSrc).port(0))) {
            assertEquals("supplier", get(server.port(), "/who").body());
        }
    }

    @Test
    void optionsValidationRejectsInvalidValues() {
        assertThrows(IllegalArgumentException.class, () -> HotSwapOptions.of("  ", tempDir));
        assertThrows(NullPointerException.class, () -> HotSwapOptions.of("a.B", null));
        HotSwapOptions base = HotSwapOptions.of("a.B", tempDir);
        assertThrows(IllegalArgumentException.class, () -> base.port(-1));
        assertThrows(IllegalArgumentException.class, () -> base.port(65536));
        assertThrows(IllegalArgumentException.class, () -> base.debounce(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> base.debounce(Duration.ofMillis(-5)));
    }

    @Test
    void problemJsonDelegationHandlesHttpExceptionOnErrorAndUnhandled500() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("problem-src"));
        Path appFile = Files.createDirectories(srcDir.resolve("sample")).resolve("ProblemApp.java");
        Files.writeString(
                appFile,
                """
                package sample;

                import in.jolt.App;
                import in.jolt.HttpException;
                import in.jolt.HttpStatus;
                import in.jolt.Jolt;
                import in.jolt.JoltConfig;
                import in.jolt.Reply;
                import java.util.Map;

                public final class ProblemApp {
                    public static App app() {
                        App app = Jolt.create(JoltConfig.defaults().problemJson(true));
                        app.onError(
                                IllegalArgumentException.class,
                                e -> Reply.status(400, Map.of("detail", e.getMessage(), "code", "BAD")));
                        app.get("/bad-arg", (req, res) -> {
                            throw new IllegalArgumentException("bad input");
                        });
                        app.get("/http-err", (req, res) -> {
                            throw new HttpException(HttpStatus.CONFLICT, "already exists");
                        });
                        app.get("/unhandled", (req, res) -> {
                            throw new RuntimeException("secret internal details");
                        });
                        return app;
                    }
                }
                """,
                StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(HotSwapOptions.of("sample.ProblemApp", srcDir).port(0))) {
            HttpResponse<String> badArg = get(server.port(), "/bad-arg");
            assertEquals(400, badArg.statusCode());
            assertTrue(
                    badArg.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .startsWith("application/problem+json"));
            Map<?, ?> badBody =
                    JSON.read(badArg.body().getBytes(StandardCharsets.UTF_8), Map.class);
            assertEquals(400, ((Number) badBody.get("status")).intValue());
            assertEquals("bad input", badBody.get("detail"));
            assertEquals("BAD", badBody.get("code"));

            HttpResponse<String> httpErr = get(server.port(), "/http-err");
            assertEquals(409, httpErr.statusCode());
            assertTrue(
                    httpErr.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .startsWith("application/problem+json"));
            Map<?, ?> httpBody =
                    JSON.read(httpErr.body().getBytes(StandardCharsets.UTF_8), Map.class);
            assertEquals(409, ((Number) httpBody.get("status")).intValue());
            assertEquals("already exists", httpBody.get("detail"));

            HttpResponse<String> unhandled = get(server.port(), "/unhandled");
            assertEquals(500, unhandled.statusCode());
            assertTrue(
                    unhandled
                            .headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .startsWith("application/problem+json"));
            assertFalse(unhandled.body().contains("secret internal details"));
            Map<?, ?> unhandledBody =
                    JSON.read(unhandled.body().getBytes(StandardCharsets.UTF_8), Map.class);
            assertEquals(500, ((Number) unhandledBody.get("status")).intValue());
            assertEquals("Internal Server Error", unhandledBody.get("detail"));
        }
    }

    @Test
    void contractsWriteFailurePreservesPreviousAppGenerationAndDiscoveryFile() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("contracts-src"));
        Path appFile = Files.createDirectories(srcDir.resolve("sample")).resolve("SampleApp.java");
        Path discFile = tempDir.resolve(".jolt-dev.json");
        Path tsFile = tempDir.resolve("contracts/api.gen.ts");
        Path llmsFile = tempDir.resolve("contracts/app-llms.txt");
        Files.writeString(appFile, sampleSource("v1", false), StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(
                        HotSwapOptions.of("sample.SampleApp", srcDir)
                                .port(0)
                                .discoveryFile(discFile)
                                .emitContracts(tsFile, llmsFile))) {
            assertEquals("v1", get(server.port(), "/hello").body());
            assertEquals(1, server.status().generation());

            Files.deleteIfExists(tsFile);
            Files.createDirectory(tsFile);
            Files.writeString(appFile, sampleSource("v2", true), StandardCharsets.UTF_8);

            HotSwapStatus failed = readStatus(post(server.port(), "/_jolt/dev/reload"));
            assertEquals("LOAD_ERROR", failed.status());
            assertEquals(1, failed.generation());
            assertEquals("v1", get(server.port(), "/hello").body());

            Map<?, ?> disc = JSON.read(Files.readAllBytes(discFile), Map.class);
            assertEquals(1, ((Number) disc.get("generation")).intValue());
            assertEquals("LOAD_ERROR", disc.get("status"));
        }
    }

    @Test
    void controlPlaneRejectsWrongHttpMethodsWith405() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("method-src"));
        Path appFile = Files.createDirectories(srcDir.resolve("sample")).resolve("SampleApp.java");
        Files.writeString(appFile, sampleSource("v1", false), StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(HotSwapOptions.of("sample.SampleApp", srcDir).port(0))) {
            HttpResponse<String> postStatus = post(server.port(), "/_jolt/dev/status");
            assertEquals(405, postStatus.statusCode());
            assertTrue(postStatus.headers().firstValue("Allow").orElse("").contains("GET"));

            HttpResponse<String> getReload = get(server.port(), "/_jolt/dev/reload");
            assertEquals(405, getReload.statusCode());
            assertTrue(getReload.headers().firstValue("Allow").orElse("").contains("POST"));
        }
    }

    @Test
    void initialCompileFailureReturns503AndRecoversTo200OnFix() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("broken-init-src"));
        Path appFile = Files.createDirectories(srcDir.resolve("sample")).resolve("SampleApp.java");
        Files.writeString(
                appFile,
                "package sample; public class SampleApp { not valid java }",
                StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(
                        HotSwapOptions.of("sample.SampleApp", srcDir)
                                .port(0)
                                .debounce(Duration.ofHours(1)))) {
            HttpResponse<String> unready = get(server.port(), "/hello");
            assertEquals(503, unready.statusCode());
            HotSwapStatus unreadyStatus =
                    JSON.read(unready.body().getBytes(StandardCharsets.UTF_8), HotSwapStatus.class);
            assertEquals(0, unreadyStatus.generation());
            assertEquals("COMPILE_ERROR", unreadyStatus.status());

            Files.writeString(appFile, sampleSource("v1", false), StandardCharsets.UTF_8);
            HotSwapStatus recovered = readStatus(post(server.port(), "/_jolt/dev/reload"));
            assertEquals(1, recovered.generation());
            assertEquals("OK", recovered.status());

            HttpResponse<String> ok = get(server.port(), "/hello");
            assertEquals(200, ok.statusCode());
            assertEquals("v1", ok.body());
        }
    }

    @Test
    void concurrentSlowRequestSurvivesReloadWithoutClassNotFound() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("slow-src"));
        Path pkgDir = Files.createDirectories(srcDir.resolve("sample"));
        Path appFile = pkgDir.resolve("SlowApp.java");
        Path helperFile = pkgDir.resolve("Helper.java");
        Path enteredMarker = tempDir.resolve("entered.marker");

        Files.writeString(
                helperFile,
                """
                package sample;

                public final class Helper {
                    public static String message() {
                        return "slow-v1";
                    }
                }
                """,
                StandardCharsets.UTF_8);
        Files.writeString(
                appFile,
                """
                package sample;

                import in.jolt.App;
                import in.jolt.Jolt;
                import java.nio.file.Files;
                import java.nio.file.Path;

                public final class SlowApp {
                    public static App app() {
                        App app = Jolt.create();
                        app.get("/slow", (req, res) -> {
                            Files.writeString(Path.of("%s"), "entered");
                            Thread.sleep(250);
                            res.text(Helper.message());
                        });
                        return app;
                    }
                }
                """
                        .formatted(enteredMarker.toString().replace("\\", "\\\\")),
                StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(
                        HotSwapOptions.of("sample.SlowApp", srcDir)
                                .port(0)
                                .debounce(Duration.ofHours(1)))) {
            HttpRequest slowReq =
                    HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + server.port() + "/slow"))
                            .GET()
                            .build();
            CompletableFuture<HttpResponse<String>> inFlight =
                    http.sendAsync(slowReq, HttpResponse.BodyHandlers.ofString());

            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (!Files.exists(enteredMarker) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(Files.exists(enteredMarker));

            Files.writeString(
                    helperFile,
                    """
                    package sample;

                    public final class Helper {
                        public static String message() {
                            return "slow-v2";
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);
            HotSwapStatus reloaded = readStatus(post(server.port(), "/_jolt/dev/reload"));
            assertEquals(2, reloaded.generation());
            assertEquals("OK", reloaded.status());

            HttpResponse<String> slowRes = inFlight.get();
            assertEquals(200, slowRes.statusCode());
            assertEquals("slow-v1", slowRes.body());

            HttpResponse<String> nextRes = get(server.port(), "/slow");
            assertEquals(200, nextRes.statusCode());
            assertEquals("slow-v2", nextRes.body());
        }
    }

    private static String sampleSource(String version, boolean withVersionField) {
        if (!withVersionField) {
            return """
                    package sample;

                    import in.jolt.App;
                    import in.jolt.Jolt;

                    public final class SampleApp {
                        public record Greeting(String message) {}

                        public static App app() {
                            App app = Jolt.create();
                            app.get("/hello", (req, res) -> res.text("%s"));
                            app.get("/greet", params -> new Greeting("%s")).returns(Greeting.class);
                            return app;
                        }
                    }
                    """
                    .formatted(version, version);
        }
        return """
                package sample;

                import in.jolt.App;
                import in.jolt.Jolt;

                public final class SampleApp {
                    public record Greeting(String message, int version) {}

                    public static App app() {
                        App app = Jolt.create();
                        app.get("/hello", (req, res) -> res.text("%s"));
                        app.get("/greet", params -> new Greeting("%s", 2)).returns(Greeting.class);
                        return app;
                    }
                }
                """
                .formatted(version, version);
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        HttpRequest req =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(int port, String path) throws Exception {
        HttpRequest req =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static HotSwapStatus readStatus(HttpResponse<String> res) {
        assertEquals(200, res.statusCode());
        return JSON.read(res.body().getBytes(StandardCharsets.UTF_8), HotSwapStatus.class);
    }

    private void awaitBody(int port, String path, String expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        String last = "";
        while (System.nanoTime() < deadline) {
            last = get(port, path).body();
            if (expected.equals(last)) {
                return;
            }
            Thread.sleep(30);
        }
        assertEquals(expected, last);
    }
}
