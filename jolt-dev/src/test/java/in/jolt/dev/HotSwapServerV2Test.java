package in.jolt.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.JoltConfig;
import in.jolt.JsonMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class HotSwapServerV2Test {

    private static final JsonMapper JSON = JoltConfig.defaults().jsonMapper();

    @TempDir Path tempDir;

    private final HttpClient http = HttpClient.newHttpClient();

    public static final class Hooks {
        private static final CopyOnWriteArrayList<String> EVENTS = new CopyOnWriteArrayList<>();
        private static final AtomicInteger STARTS = new AtomicInteger();
        private static volatile CountDownLatch slowEntered = new CountDownLatch(1);
        private static volatile CountDownLatch slowRelease = new CountDownLatch(1);
        private static volatile CountDownLatch gen2Started = new CountDownLatch(1);
        private static volatile CountDownLatch resourceV1Closed = new CountDownLatch(1);
        private static volatile boolean failNextStart;

        private Hooks() {}

        static void reset() {
            EVENTS.clear();
            STARTS.set(0);
            slowEntered = new CountDownLatch(1);
            slowRelease = new CountDownLatch(1);
            gen2Started = new CountDownLatch(1);
            resourceV1Closed = new CountDownLatch(1);
            failNextStart = false;
        }

        public static int nextStartNumber() {
            return STARTS.incrementAndGet();
        }

        public static void onStart(String label) {
            if (failNextStart) {
                EVENTS.add(label + ":start-fail");
                throw new IllegalStateException("start hook failed for " + label);
            }
            EVENTS.add(label + ":start");
            if ("v2".equals(label)) {
                gen2Started.countDown();
            }
        }

        public static void record(String event) {
            EVENTS.add(event);
        }

        public static void onStop(String label) {
            EVENTS.add(label + ":stop");
        }

        public static AutoCloseable resource(String label) {
            return () -> {
                EVENTS.add(label + ":resource-close");
                if ("v1".equals(label)) {
                    resourceV1Closed.countDown();
                }
            };
        }

        public static void awaitSlowGate(String label) {
            EVENTS.add(label + ":slow-enter");
            slowEntered.countDown();
            try {
                if (!slowRelease.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for slowRelease");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted on slow gate", e);
            }
            EVENTS.add(label + ":slow-exit");
        }
    }

    @Test
    void lifecycleHooksAndHotSwapTargetDrainInFlightRequestsAndPreserveGenOnStartFailure()
            throws Exception {
        Hooks.reset();
        try {
            Path srcDir = Files.createDirectories(tempDir.resolve("lifecycle-src"));
            Path appFile =
                    Files.createDirectories(srcDir.resolve("example")).resolve("LifecycleApp.java");
            Files.writeString(appFile, lifecycleSource("v1"), StandardCharsets.UTF_8);

            try (HotSwapServer server =
                    Dev.hotSwap(
                            HotSwapOptions.of("example.LifecycleApp", srcDir)
                                    .port(0)
                                    .debounce(Duration.ofHours(1)))) {
                int port = server.port();
                assertEquals(List.of("v1:start"), Hooks.EVENTS);
                assertEquals("v1", get(port, "/version").body());

                HttpRequest slowReq =
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/slow"))
                                .GET()
                                .build();
                CompletableFuture<HttpResponse<String>> slowFuture =
                        http.sendAsync(slowReq, HttpResponse.BodyHandlers.ofString());

                assertTrue(Hooks.slowEntered.await(5, TimeUnit.SECONDS));

                Files.writeString(appFile, lifecycleSource("v2"), StandardCharsets.UTF_8);
                HotSwapStatus st2 = readStatus(post(port, "/_jolt/dev/reload"));
                assertEquals(2, st2.generation());
                assertEquals("OK", st2.status());

                assertTrue(Hooks.EVENTS.contains("v2:start"));
                assertFalse(Hooks.EVENTS.contains("v1:stop"));
                assertFalse(Hooks.EVENTS.contains("v1:resource-close"));
                assertEquals("v2", get(port, "/version").body());

                Hooks.slowRelease.countDown();
                HttpResponse<String> slowRes = slowFuture.get(5, TimeUnit.SECONDS);
                assertEquals(200, slowRes.statusCode());
                assertEquals("slow-v1", slowRes.body());
                assertTrue(Hooks.resourceV1Closed.await(5, TimeUnit.SECONDS));

                int slowExitIdx = Hooks.EVENTS.indexOf("v1:slow-exit");
                int v1StopIdx = Hooks.EVENTS.indexOf("v1:stop");
                int v1ResCloseIdx = Hooks.EVENTS.indexOf("v1:resource-close");
                int v2StartIdx = Hooks.EVENTS.indexOf("v2:start");
                assertTrue(v2StartIdx >= 0 && v2StartIdx < v1StopIdx);
                assertTrue(slowExitIdx >= 0 && slowExitIdx < v1StopIdx);
                assertTrue(v1StopIdx < v1ResCloseIdx);

                Hooks.failNextStart = true;
                Files.writeString(appFile, lifecycleSource("v3"), StandardCharsets.UTF_8);
                HotSwapStatus failed = readStatus(post(port, "/_jolt/dev/reload"));
                assertEquals(2, failed.generation());
                assertEquals("LOAD_ERROR", failed.status());
                assertNotNull(failed.lastError());
                assertTrue(failed.lastError().contains("start hook failed for v3"));

                assertTrue(Hooks.EVENTS.contains("v3:start-fail"));
                assertTrue(Hooks.EVENTS.contains("v3:resource-close"));
                assertFalse(Hooks.EVENTS.contains("v2:stop"));
                assertFalse(Hooks.EVENTS.contains("v2:resource-close"));
                assertEquals("v2", get(port, "/version").body());
            }

            assertTrue(Hooks.EVENTS.contains("v2:stop"));
            assertTrue(Hooks.EVENTS.contains("v2:resource-close"));
            assertTrue(Hooks.EVENTS.indexOf("v2:stop") < Hooks.EVENTS.indexOf("v2:resource-close"));
        } finally {
            Hooks.reset();
        }
    }

    @Test
    void supportsHotSwapTargetCreateAndSupplierFactories() throws Exception {
        Hooks.reset();
        try {
            Path createSrc = Files.createDirectories(tempDir.resolve("target-create-src"));
            Path createFile =
                    Files.createDirectories(createSrc.resolve("example"))
                            .resolve("CreateTargetApp.java");
            Files.writeString(
                    createFile,
                    """
                    package example;

                    import in.jolt.App;
                    import in.jolt.Jolt;
                    import in.jolt.dev.HotSwapServerV2Test;
                    import in.jolt.dev.HotSwapTarget;

                    public final class CreateTargetApp {
                        public static HotSwapTarget create() {
                            App app = Jolt.create();
                            app.onStart(() -> HotSwapServerV2Test.Hooks.onStart("create"));
                            app.onStop(() -> HotSwapServerV2Test.Hooks.onStop("create"));
                            app.get("/who", (req, res) -> res.text("create-target"));
                            return HotSwapTarget.of(
                                    app, HotSwapServerV2Test.Hooks.resource("create"));
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);

            try (HotSwapServer server =
                    Dev.hotSwap(HotSwapOptions.of("example.CreateTargetApp", createSrc).port(0))) {
                assertEquals("create-target", get(server.port(), "/who").body());
                assertTrue(Hooks.EVENTS.contains("create:start"));
            }
            assertTrue(Hooks.EVENTS.contains("create:stop"));
            assertTrue(Hooks.EVENTS.contains("create:resource-close"));

            Hooks.reset();
            Path supSrc = Files.createDirectories(tempDir.resolve("target-sup-src"));
            Path supFile =
                    Files.createDirectories(supSrc.resolve("example"))
                            .resolve("SupplierTargetApp.java");
            Files.writeString(
                    supFile,
                    """
                    package example;

                    import in.jolt.App;
                    import in.jolt.Jolt;
                    import in.jolt.dev.HotSwapServerV2Test;
                    import in.jolt.dev.HotSwapTarget;
                    import java.util.function.Supplier;

                    public final class SupplierTargetApp implements Supplier<HotSwapTarget> {
                        @Override
                        public HotSwapTarget get() {
                            App app = Jolt.create();
                            app.onStart(() -> HotSwapServerV2Test.Hooks.onStart("supplier"));
                            app.onStop(() -> HotSwapServerV2Test.Hooks.onStop("supplier"));
                            app.get("/who", (req, res) -> res.text("supplier-target"));
                            return HotSwapTarget.of(
                                    app, HotSwapServerV2Test.Hooks.resource("supplier"));
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);

            try (HotSwapServer server =
                    Dev.hotSwap(HotSwapOptions.of("example.SupplierTargetApp", supSrc).port(0))) {
                assertEquals("supplier-target", get(server.port(), "/who").body());
                assertTrue(Hooks.EVENTS.contains("supplier:start"));
            }
            assertTrue(Hooks.EVENTS.contains("supplier:stop"));
            assertTrue(Hooks.EVENTS.contains("supplier:resource-close"));
        } finally {
            Hooks.reset();
        }
    }

    @Test
    void resourceDirWatcherAndChildFirstLoaderServeUpdatedResources() throws Exception {
        Hooks.reset();
        try {
            Path srcDir = Files.createDirectories(tempDir.resolve("res-src"));
            Path resDir = Files.createDirectories(tempDir.resolve("res-dir"));
            Path bannerFile = resDir.resolve("banner.txt");
            Files.writeString(bannerFile, "banner-v1", StandardCharsets.UTF_8);
            Path shadowMeta =
                    Files.createDirectories(resDir.resolve("META-INF")).resolve("llms.txt");
            Files.writeString(shadowMeta, "shadowed-llms-v1", StandardCharsets.UTF_8);

            Path appFile =
                    Files.createDirectories(srcDir.resolve("example")).resolve("ResourceApp.java");
            Files.writeString(
                    appFile,
                    """
                    package example;

                    import in.jolt.App;
                    import in.jolt.Jolt;
                    import in.jolt.dev.HotSwapServerV2Test;
                    import java.io.InputStream;
                    import java.nio.charset.StandardCharsets;

                    public final class ResourceApp {
                        public static App app() {
                            App app = Jolt.create();
                            app.onStart(() -> {
                                int n = HotSwapServerV2Test.Hooks.nextStartNumber();
                                if (n == 2) {
                                    HotSwapServerV2Test.Hooks.onStart("v2");
                                } else {
                                    HotSwapServerV2Test.Hooks.onStart("v1");
                                }
                            });
                            app.get("/banner", (req, res) -> {
                                String name = req.query("name");
                                String resource = name == null ? "banner.txt" : name;
                                try (InputStream in =
                                        ResourceApp.class
                                                .getClassLoader()
                                                .getResourceAsStream(resource)) {
                                    if (in == null) {
                                        res.status(404).text("missing");
                                        return;
                                    }
                                    res.text(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                                }
                            });
                            return app;
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);

            HotSwapOptions options =
                    HotSwapOptions.of("example.ResourceApp", srcDir)
                            .resourceDir(resDir)
                            .debounce(Duration.ofMillis(60))
                            .port(0);

            try (HotSwapServer server = Dev.hotSwap(options)) {
                int port = server.port();
                assertEquals("banner-v1", get(port, "/banner").body());
                assertEquals(
                        "shadowed-llms-v1", get(port, "/banner?name=META-INF/llms.txt").body());
                assertEquals(1, server.status().generation());

                Files.writeString(bannerFile, "banner-v2", StandardCharsets.UTF_8);
                assertTrue(Hooks.gen2Started.await(5, TimeUnit.SECONDS));
                HotSwapStatus st2 = awaitGenerationAndBody(port, 2, "/banner", "banner-v2");
                assertEquals("OK", st2.status());
                assertEquals("INCREMENTAL", st2.compileMode());
                assertTrue(st2.changedFiles().isEmpty());

                int beforeNestedGen = st2.generation();
                Path nested = Files.createDirectories(resDir.resolve("nested"));
                Files.writeString(nested.resolve("note.txt"), "nested-v1", StandardCharsets.UTF_8);
                HotSwapStatus st3 =
                        awaitGenerationAndBody(
                                port,
                                beforeNestedGen + 1,
                                "/banner?name=nested/note.txt",
                                "nested-v1");
                assertEquals("OK", st3.status());
                assertEquals("INCREMENTAL", st3.compileMode());
            }
        } finally {
            Hooks.reset();
        }
    }

    @Test
    void incrementalCompileTracksChangedFilesAndFallsBackToFullOnBreakage() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("inc-src"));
        Path pkgDir = Files.createDirectories(srcDir.resolve("example"));
        Path helperFile = pkgDir.resolve("Suffix.java");
        Path greetingFile = pkgDir.resolve("Greeting.java");
        Path factoryFile = pkgDir.resolve("AppFactory.java");

        Files.writeString(
                helperFile,
                """
                package example;

                public final class Suffix {
                    public static String value() {
                        return "!";
                    }
                }
                """,
                StandardCharsets.UTF_8);
        Files.writeString(
                greetingFile,
                """
                package example;

                public final class Greeting {
                    public static String message() {
                        return "hello-v1";
                    }
                }
                """,
                StandardCharsets.UTF_8);
        Files.writeString(
                factoryFile,
                """
                package example;

                import in.jolt.App;
                import in.jolt.Jolt;

                public final class AppFactory {
                    public static App app() {
                        App app = Jolt.create();
                        String msg = Greeting.message() + Suffix.value();
                        app.get("/greet", (req, res) -> res.text(msg));
                        return app;
                    }
                }
                """,
                StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(
                        HotSwapOptions.of("example.AppFactory", srcDir)
                                .port(0)
                                // Only explicit /reload calls drive this test; a watcher
                                // reload mid-write would race the generation assertions.
                                .debounce(Duration.ofHours(1)))) {
            int port = server.port();
            HotSwapStatus st1 = readStatus(get(port, "/_jolt/dev/status"));
            assertEquals(1, st1.generation());
            assertEquals("FULL", st1.compileMode());
            assertEquals("hello-v1!", get(port, "/greet").body());

            Files.writeString(
                    greetingFile,
                    """
                    package example;

                    public final class Greeting {
                        public static String message() {
                            return "hello-v2";
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);
            HotSwapStatus st2 = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals(2, st2.generation(), () -> "st2=" + st2);
            assertEquals("OK", st2.status());
            assertEquals("INCREMENTAL", st2.compileMode());
            assertEquals(List.of("example/Greeting.java"), st2.changedFiles());
            assertEquals("hello-v2!", get(port, "/greet").body());

            Files.writeString(
                    factoryFile,
                    """
                    package example;

                    import in.jolt.App;
                    import in.jolt.Jolt;

                    public final class AppFactory {
                        public static App app() {
                            App app = Jolt.create();
                            String msg = Greeting.missing();
                            app.get("/greet", (req, res) -> res.text(msg));
                            return app;
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);
            HotSwapStatus badIncCompile = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals(
                    2, badIncCompile.generation(), () -> "st2=" + st2 + ", bad=" + badIncCompile);
            assertEquals("COMPILE_ERROR", badIncCompile.status());
            assertEquals("FULL", badIncCompile.compileMode());
            assertFalse(badIncCompile.diagnostics().isEmpty());
            assertEquals("hello-v2!", get(port, "/greet").body());

            Files.writeString(
                    greetingFile,
                    """
                    package example;

                    public final class Greeting {
                        public static String message(String name) {
                            return "hello-" + name;
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);
            Files.writeString(
                    factoryFile,
                    """
                    package example;

                    import in.jolt.App;
                    import in.jolt.Jolt;

                    public final class AppFactory {
                        public static App app() {
                            App app = Jolt.create();
                            String msg = Greeting.message() + Suffix.value();
                            app.get("/greet", (req, res) -> res.text(msg));
                            return app;
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);
            HotSwapStatus brokenSig = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals(
                    2,
                    brokenSig.generation(),
                    () -> "st2=" + st2 + ", bad=" + badIncCompile + ", brokenSig=" + brokenSig);
            // AppFactory is unchanged but uses Greeting, so it is recompiled too and the
            // signature break surfaces as a diagnostic instead of a stale-class link error.
            assertEquals("COMPILE_ERROR", brokenSig.status(), () -> "brokenSig=" + brokenSig);
            assertTrue(
                    brokenSig.diagnostics().stream()
                            .anyMatch(d -> d.file().endsWith("AppFactory.java")),
                    () -> "brokenSig=" + brokenSig);
            assertEquals("hello-v2!", get(port, "/greet").body());

            Files.writeString(
                    factoryFile,
                    """
                    package example;

                    import in.jolt.App;
                    import in.jolt.Jolt;

                    public final class AppFactory {
                        public static App app() {
                            App app = Jolt.create();
                            String msg = Greeting.message("world") + Suffix.value();
                            app.get("/greet", (req, res) -> res.text(msg));
                            return app;
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);
            HotSwapStatus st3 = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals(3, st3.generation());
            assertEquals("OK", st3.status());
            assertEquals("INCREMENTAL", st3.compileMode());
            assertEquals(
                    List.of("example/AppFactory.java", "example/Greeting.java"),
                    st3.changedFiles());
            assertEquals("hello-world!", get(port, "/greet").body());

            Files.deleteIfExists(greetingFile);
            HotSwapStatus missingDep = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals(3, missingDep.generation());
            assertEquals("COMPILE_ERROR", missingDep.status());
            assertEquals("FULL", missingDep.compileMode());
            assertFalse(missingDep.diagnostics().isEmpty());
            assertEquals("hello-world!", get(port, "/greet").body());

            Files.writeString(
                    factoryFile,
                    """
                    package example;

                    import in.jolt.App;
                    import in.jolt.Jolt;

                    public final class AppFactory {
                        public static App app() {
                            App app = Jolt.create();
                            app.get("/greet", (req, res) -> res.text("recovered-full" + Suffix.value()));
                            return app;
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);
            HotSwapStatus st4 = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals(4, st4.generation());
            assertEquals("OK", st4.status());
            assertEquals("FULL", st4.compileMode());
            assertEquals("recovered-full!", get(port, "/greet").body());
        }
    }

    @Test
    void incrementalCompileRecompilesUnchangedDependentsOfChangedFiles() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("dep-src"));
        Path pkgDir = Files.createDirectories(srcDir.resolve("example"));
        Path helperFile = pkgDir.resolve("Helper.java");
        Path factoryFile = pkgDir.resolve("AppFactory.java");
        Files.writeString(
                pkgDir.resolve("Unrelated.java"),
                """
                package example;

                final class Unrelated {}
                """,
                StandardCharsets.UTF_8);
        Files.writeString(
                helperFile,
                """
                package example;

                public final class Helper {
                    public static String text() {
                        return "v1";
                    }
                }
                """,
                StandardCharsets.UTF_8);
        Files.writeString(
                pkgDir.resolve("Middle.java"),
                """
                package example;

                public final class Middle {
                    public static String text() {
                        return Helper.text();
                    }
                }
                """,
                StandardCharsets.UTF_8);
        Files.writeString(
                factoryFile,
                """
                package example;

                import in.jolt.App;
                import in.jolt.Jolt;

                public final class AppFactory {
                    public static App app() {
                        App app = Jolt.create();
                        app.get("/t", (req, res) -> res.text(Middle.text()));
                        return app;
                    }
                }
                """,
                StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(
                        HotSwapOptions.of("example.AppFactory", srcDir)
                                .port(0)
                                .debounce(Duration.ofHours(1)))) {
            int port = server.port();
            assertEquals("v1", get(port, "/t").body());

            Files.writeString(
                    helperFile,
                    """
                    package example;

                    public final class Helper {
                        public static int text(int n) {
                            return n;
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);
            HotSwapStatus broken = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals("COMPILE_ERROR", broken.status(), () -> "broken=" + broken);
            assertEquals(1, broken.generation());
            assertTrue(
                    broken.diagnostics().stream().anyMatch(d -> d.file().endsWith("Middle.java")),
                    () -> "broken=" + broken);
            assertEquals("v1", get(port, "/t").body());

            Files.writeString(
                    helperFile,
                    """
                    package example;

                    public final class Helper {
                        public static String text() {
                            return "v2";
                        }
                    }
                    """,
                    StandardCharsets.UTF_8);
            HotSwapStatus fixed = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals("OK", fixed.status(), () -> "fixed=" + fixed);
            assertEquals("INCREMENTAL", fixed.compileMode());
            assertEquals(List.of("example/Helper.java"), fixed.changedFiles());
            assertEquals("v2", get(port, "/t").body());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void flightRecorderTracesFiltersAndRecentFailuresWork() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("trace-src"));
        Path appFile = Files.createDirectories(srcDir.resolve("example")).resolve("TraceApp.java");
        Files.writeString(
                appFile,
                """
                package example;

                import in.jolt.App;
                import in.jolt.Capability;
                import in.jolt.Feature;
                import in.jolt.FeatureContext;
                import in.jolt.Jolt;
                import in.jolt.RequestId;
                import java.util.Map;

                public final class TraceApp {
                    public static App app() {
                        App app = Jolt.create();
                        app.use(RequestId.middleware());
                        Capability<String> auth = Capability.of("auth", req -> "alice");
                        app.get("/ok", (req, res) -> res.text("ok"));
                        app.get("/boom", (req, res) -> {
                            throw new IllegalStateException("db exploded");
                        });
                        app.feature(new Feature() {
                            @Override
                            public String name() {
                                return "billing";
                            }

                            @Override
                            public String basePath() {
                                return "/api/billing";
                            }

                            @Override
                            public void register(FeatureContext ctx) {
                                ctx.routes().scoped(
                                        auth,
                                        r -> r.get(
                                                "/items/:id",
                                                (user, req) -> Map.of(
                                                        "user", user,
                                                        "id", req.param("id"))));
                            }
                        });
                        return app;
                    }
                }
                """,
                StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(HotSwapOptions.of("example.TraceApp", srcDir).port(0))) {
            int port = server.port();

            assertEquals(200, get(port, "/ok").statusCode());
            assertEquals(404, get(port, "/missing").statusCode());
            HttpResponse<String> featureRes = get(port, "/api/billing/items/42");
            assertEquals(200, featureRes.statusCode());
            String featureReqId = featureRes.headers().firstValue("X-Request-Id").orElseThrow();
            assertEquals(500, get(port, "/boom").statusCode());

            HotSwapStatus st = readStatus(get(port, "/_jolt/dev/status"));
            assertEquals(1, st.recentFailures().size());
            assertEquals(500, st.recentFailures().get(0).status());
            assertEquals("/boom", st.recentFailures().get(0).path());
            assertEquals("IllegalStateException", st.recentFailures().get(0).errorType());
            assertTrue(st.recentFailures().get(0).errorMessage().contains("db exploded"));

            List<Map<?, ?>> all = readTraceList(get(port, "/_jolt/dev/traces"));
            assertEquals(4, all.size());
            assertEquals("/boom", all.get(0).get("path"));

            List<Map<?, ?>> fiveXx = readTraceList(get(port, "/_jolt/dev/traces?status=5xx"));
            assertEquals(1, fiveXx.size());
            assertEquals("/boom", fiveXx.get(0).get("path"));

            List<Map<?, ?>> fourOhFour = readTraceList(get(port, "/_jolt/dev/traces?status=404"));
            assertEquals(1, fourOhFour.size());
            assertEquals("/missing", fourOhFour.get(0).get("path"));

            List<Map<?, ?>> byFeature =
                    readTraceList(get(port, "/_jolt/dev/traces?feature=billing"));
            assertEquals(1, byFeature.size());
            assertEquals("billing", byFeature.get(0).get("feature"));
            assertEquals("auth", byFeature.get(0).get("capability"));
            assertEquals("/api/billing/items/:id", byFeature.get(0).get("matchedRoute"));

            List<Map<?, ?>> byPath =
                    readTraceList(get(port, "/_jolt/dev/traces?path=/api/billing"));
            assertEquals(1, byPath.size());
            assertEquals("/api/billing/items/42", byPath.get(0).get("path"));

            List<Map<?, ?>> byId =
                    readTraceList(get(port, "/_jolt/dev/traces?requestId=" + featureReqId));
            assertEquals(1, byId.size());
            assertEquals(featureReqId, byId.get(0).get("requestId"));

            List<Map<?, ?>> limited = readTraceList(get(port, "/_jolt/dev/traces?limit=2"));
            assertEquals(2, limited.size());

            List<Map<?, ?>> zeroLimit = readTraceList(get(port, "/_jolt/dev/traces?limit=0"));
            assertTrue(zeroLimit.isEmpty());

            assertEquals(400, get(port, "/_jolt/dev/traces?status=nope").statusCode());
            assertEquals(400, get(port, "/_jolt/dev/traces?limit=-1").statusCode());
            assertEquals(400, get(port, "/_jolt/dev/traces?limit=abc").statusCode());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void devMcpBridgeIsOptInEnforcesLoopbackOriginAndServesToolsAndResources() throws Exception {
        Path disabledSrc = Files.createDirectories(tempDir.resolve("mcp-disabled-src"));
        Path disabledApp =
                Files.createDirectories(disabledSrc.resolve("example")).resolve("McpApp.java");
        Files.writeString(disabledApp, mcpAppSource("v1"), StandardCharsets.UTF_8);
        Path disabledDisc = tempDir.resolve("disabled.json");

        try (HotSwapServer server =
                Dev.hotSwap(
                        HotSwapOptions.of("example.McpApp", disabledSrc)
                                .discoveryFile(disabledDisc)
                                .port(0))) {
            HttpResponse<String> disabledRes =
                    postJson(
                            server.port(),
                            "/_jolt/dev/mcp",
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}");
            assertEquals(404, disabledRes.statusCode());
            assertEquals(404, get(server.port(), "/_jolt/dev/unknown").statusCode());

            Map<?, ?> disc = JSON.read(Files.readAllBytes(disabledDisc), Map.class);
            assertTrue(String.valueOf(disc.get("tracesUrl")).endsWith("/_jolt/dev/traces"));
            assertFalse(disc.containsKey("mcpUrl"));
        }

        Path enabledSrc = Files.createDirectories(tempDir.resolve("mcp-enabled-src"));
        Path enabledApp =
                Files.createDirectories(enabledSrc.resolve("example")).resolve("McpApp.java");
        Files.writeString(enabledApp, mcpAppSource("v1"), StandardCharsets.UTF_8);
        Path enabledDisc = tempDir.resolve("enabled.json");

        try (HotSwapServer server =
                Dev.hotSwap(
                        HotSwapOptions.of("example.McpApp", enabledSrc)
                                .discoveryFile(enabledDisc)
                                .enableMcp()
                                .port(0))) {
            int port = server.port();
            Map<?, ?> disc = JSON.read(Files.readAllBytes(enabledDisc), Map.class);
            assertTrue(String.valueOf(disc.get("mcpUrl")).endsWith("/_jolt/dev/mcp"));

            HttpResponse<String> evilOrigin =
                    postJson(
                            port,
                            "/_jolt/dev/mcp",
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}",
                            "Origin",
                            "https://evil.example");
            assertEquals(403, evilOrigin.statusCode());

            HttpResponse<String> localOrigin =
                    postJson(
                            port,
                            "/_jolt/dev/mcp",
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}",
                            "Origin",
                            "http://localhost:5173");
            assertEquals(200, localOrigin.statusCode());
            assertEquals(
                    200,
                    postJson(
                                    port,
                                    "/_jolt/dev/mcp",
                                    "{\"jsonrpc\":\"2.0\",\"id\":101,\"method\":\"ping\"}",
                                    "Origin",
                                    "http://127.0.0.1:3000")
                            .statusCode());
            assertEquals(
                    200,
                    postJson(
                                    port,
                                    "/_jolt/dev/mcp",
                                    "{\"jsonrpc\":\"2.0\",\"id\":102,\"method\":\"ping\"}",
                                    "Origin",
                                    "http://[::1]:3000")
                            .statusCode());
            Map<?, ?> initRpc =
                    JSON.read(localOrigin.body().getBytes(StandardCharsets.UTF_8), Map.class);
            Map<?, ?> initResult = (Map<?, ?>) initRpc.get("result");
            assertEquals("2025-06-18", initResult.get("protocolVersion"));
            Map<?, ?> caps = (Map<?, ?>) initResult.get("capabilities");
            assertTrue(caps.containsKey("tools"));
            assertTrue(caps.containsKey("resources"));

            assertEquals(
                    202,
                    postJson(
                                    port,
                                    "/_jolt/dev/mcp",
                                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
                            .statusCode());

            HttpResponse<String> parseErr = postJson(port, "/_jolt/dev/mcp", "{broken-json");
            assertEquals(200, parseErr.statusCode());
            assertTrue(parseErr.body().contains("-32700"));

            Map<?, ?> listToolsRpc =
                    mcp(port, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            List<Map<?, ?>> tools =
                    (List<Map<?, ?>>) ((Map<?, ?>) listToolsRpc.get("result")).get("tools");
            List<String> toolNames =
                    tools.stream().map(t -> String.valueOf(t.get("name"))).toList();
            assertEquals(
                    List.of(
                            "dev_status",
                            "dev_reload",
                            "dev_traces",
                            "dev_routes",
                            "dev_contracts"),
                    toolNames);
            for (Map<?, ?> tool : tools) {
                Map<?, ?> ann = (Map<?, ?>) tool.get("annotations");
                assertNotNull(ann);
                assertTrue(ann.containsKey("readOnlyHint"));
                assertTrue(ann.containsKey("destructiveHint"));
                assertTrue(ann.containsKey("idempotentHint"));
                assertEquals(Boolean.FALSE, ann.get("openWorldHint"));
            }

            assertEquals(200, get(port, "/api/orders/7").statusCode());
            assertEquals(500, get(port, "/boom").statusCode());

            Map<?, ?> statusCall =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_status\",\"arguments\":{}}}");
            Map<?, ?> statusResult = (Map<?, ?>) statusCall.get("result");
            assertEquals(Boolean.FALSE, statusResult.get("isError"));
            Map<?, ?> statusStructured = (Map<?, ?>) statusResult.get("structuredContent");
            assertEquals(1L, ((Number) statusStructured.get("generation")).longValue());
            assertEquals("OK", statusStructured.get("status"));
            assertFalse(((List<?>) statusStructured.get("recentFailures")).isEmpty());

            Files.writeString(enabledApp, mcpAppSource("v2"), StandardCharsets.UTF_8);
            Map<?, ?> reloadCall =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_reload\",\"arguments\":{}}}");
            Map<?, ?> reloadResult = (Map<?, ?>) reloadCall.get("result");
            assertEquals(Boolean.FALSE, reloadResult.get("isError"));
            Map<?, ?> reloadStructured = (Map<?, ?>) reloadResult.get("structuredContent");
            assertEquals(2L, ((Number) reloadStructured.get("generation")).longValue());
            assertEquals("v2", get(port, "/version").body());

            Map<?, ?> tracesCall =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_traces\","
                                    + "\"arguments\":{\"status\":\"5xx\",\"limit\":5}}}");
            Map<?, ?> tracesResult = (Map<?, ?>) tracesCall.get("result");
            assertEquals(Boolean.FALSE, tracesResult.get("isError"));
            assertFalse(tracesResult.containsKey("structuredContent"));
            List<?> tracesPayload =
                    JSON.read(
                            firstContentText(tracesResult).getBytes(StandardCharsets.UTF_8),
                            List.class);
            assertEquals(1, tracesPayload.size());

            Map<?, ?> badTracesCall =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_traces\","
                                    + "\"arguments\":{\"limit\":-1}}}");
            assertEquals(
                    -32602L,
                    ((Number) ((Map<?, ?>) badTracesCall.get("error")).get("code")).longValue());

            Map<?, ?> routesCall =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_routes\",\"arguments\":{}}}");
            Map<?, ?> routesResult = (Map<?, ?>) routesCall.get("result");
            assertEquals(Boolean.FALSE, routesResult.get("isError"));
            List<Map<?, ?>> routeList =
                    JSON.read(
                            firstContentText(routesResult).getBytes(StandardCharsets.UTF_8),
                            List.class);
            assertTrue(
                    routeList.stream()
                            .anyMatch(
                                    r ->
                                            "POST".equals(r.get("method"))
                                                    && "/api/orders".equals(r.get("path"))
                                                    && "CreateOrder".equals(r.get("inputType"))
                                                    && "OrderOut".equals(r.get("outputType"))
                                                    && Boolean.TRUE.equals(r.get("previewable"))));

            Map<?, ?> llmsCall =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_contracts\",\"arguments\":{\"format\":\"llms\"}}}");
            assertTrue(
                    firstContentText((Map<?, ?>) llmsCall.get("result")).contains("/api/orders"));

            Map<?, ?> tsCall =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_contracts\",\"arguments\":{\"format\":\"typescript\"}}}");
            assertTrue(firstContentText((Map<?, ?>) tsCall.get("result")).contains("CreateOrder"));

            Map<?, ?> openApiCall =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_contracts\",\"arguments\":{\"format\":\"openapi\"}}}");
            Map<?, ?> openApiResult = (Map<?, ?>) openApiCall.get("result");
            assertTrue(((Map<?, ?>) openApiResult.get("structuredContent")).containsKey("openapi"));

            Map<?, ?> resList =
                    mcp(port, "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"resources/list\"}");
            List<Map<?, ?>> resources =
                    (List<Map<?, ?>>) ((Map<?, ?>) resList.get("result")).get("resources");
            List<String> uris = resources.stream().map(r -> String.valueOf(r.get("uri"))).toList();
            assertEquals(
                    List.of(
                            "jolt://dev/status",
                            "jolt://dev/traces",
                            "jolt://dev/routes",
                            "jolt://dev/llms.txt"),
                    uris);

            Map<?, ?> statusRes =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"resources/read\","
                                    + "\"params\":{\"uri\":\"jolt://dev/status\"}}");
            Map<?, ?> statusEntry = firstResourceEntry(statusRes);
            assertEquals("application/json", statusEntry.get("mimeType"));
            Map<?, ?> statusDoc =
                    JSON.read(
                            String.valueOf(statusEntry.get("text"))
                                    .getBytes(StandardCharsets.UTF_8),
                            Map.class);
            assertEquals(2L, ((Number) statusDoc.get("generation")).longValue());

            Map<?, ?> llmsRes =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"resources/read\","
                                    + "\"params\":{\"uri\":\"jolt://dev/llms.txt\"}}");
            Map<?, ?> llmsEntry = firstResourceEntry(llmsRes);
            assertEquals("text/markdown", llmsEntry.get("mimeType"));
            assertTrue(String.valueOf(llmsEntry.get("text")).contains("/api/orders"));

            Map<?, ?> unknownRes =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":14,\"method\":\"resources/read\","
                                    + "\"params\":{\"uri\":\"jolt://dev/missing\"}}");
            assertEquals(
                    -32602L,
                    ((Number) ((Map<?, ?>) unknownRes.get("error")).get("code")).longValue());

            Map<?, ?> unknownTool =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_missing\",\"arguments\":{}}}");
            assertEquals(
                    -32602L,
                    ((Number) ((Map<?, ?>) unknownTool.get("error")).get("code")).longValue());

            Map<?, ?> tracesRes =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":16,\"method\":\"resources/read\","
                                    + "\"params\":{\"uri\":\"jolt://dev/traces\"}}");
            Map<?, ?> tracesEntry = firstResourceEntry(tracesRes);
            assertEquals("application/json", tracesEntry.get("mimeType"));
            List<?> tracesResList =
                    JSON.read(
                            String.valueOf(tracesEntry.get("text"))
                                    .getBytes(StandardCharsets.UTF_8),
                            List.class);
            assertEquals(3, tracesResList.size());

            Map<?, ?> routesRes =
                    mcp(
                            port,
                            "{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"resources/read\","
                                    + "\"params\":{\"uri\":\"jolt://dev/routes\"}}");
            Map<?, ?> routesEntry = firstResourceEntry(routesRes);
            assertEquals("application/json", routesEntry.get("mimeType"));
            List<?> routesResList =
                    JSON.read(
                            String.valueOf(routesEntry.get("text"))
                                    .getBytes(StandardCharsets.UTF_8),
                            List.class);
            assertFalse(routesResList.isEmpty());
        }
    }

    @Test
    void devMcpReportsIsErrorWhenNoActiveAppIsLoaded() throws Exception {
        Path brokenSrc = Files.createDirectories(tempDir.resolve("mcp-broken-src"));
        Path brokenApp =
                Files.createDirectories(brokenSrc.resolve("example")).resolve("BrokenApp.java");
        Files.writeString(
                brokenApp,
                "package example; public class BrokenApp { invalid syntax }",
                StandardCharsets.UTF_8);

        try (HotSwapServer server =
                Dev.hotSwap(
                        HotSwapOptions.of("example.BrokenApp", brokenSrc).enableMcp().port(0))) {
            Map<?, ?> routesCall =
                    mcp(
                            server.port(),
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_routes\",\"arguments\":{}}}");
            Map<?, ?> routesRes = (Map<?, ?>) routesCall.get("result");
            assertEquals(Boolean.TRUE, routesRes.get("isError"));

            Map<?, ?> contractsCall =
                    mcp(
                            server.port(),
                            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                                    + "\"params\":{\"name\":\"dev_contracts\",\"arguments\":{}}}");
            Map<?, ?> contractsRes = (Map<?, ?>) contractsCall.get("result");
            assertEquals(Boolean.TRUE, contractsRes.get("isError"));
        }
    }

    @Test
    void contractsUpdatedReflectsRouteSurfaceChanges() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("contracts-src"));
        Path appFile =
                Files.createDirectories(srcDir.resolve("example")).resolve("ContractsApp.java");
        Path tsOut = tempDir.resolve("contracts-out").resolve("client.ts");
        Path llmsOut = tempDir.resolve("contracts-out").resolve("llms.txt");
        Files.createDirectories(tsOut.getParent());
        Files.writeString(appFile, contractsSource("one", false), StandardCharsets.UTF_8);

        HotSwapOptions options =
                HotSwapOptions.of("example.ContractsApp", srcDir)
                        .emitContracts(tsOut, llmsOut)
                        .debounce(Duration.ofHours(1))
                        .port(0);
        try (HotSwapServer server = Dev.hotSwap(options)) {
            int port = server.port();
            assertTrue(server.status().contractsUpdated());
            assertTrue(Files.isRegularFile(tsOut));
            assertTrue(Files.isRegularFile(llmsOut));
            String ts1 = Files.readString(tsOut, StandardCharsets.UTF_8);
            String llms1 = Files.readString(llmsOut, StandardCharsets.UTF_8);
            assertFalse(llms1.contains("/extra"));

            Files.writeString(appFile, contractsSource("two", false), StandardCharsets.UTF_8);
            HotSwapStatus same = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals(2, same.generation());
            assertEquals("OK", same.status());
            assertFalse(same.contractsUpdated());
            assertEquals(ts1, Files.readString(tsOut, StandardCharsets.UTF_8));
            assertEquals(llms1, Files.readString(llmsOut, StandardCharsets.UTF_8));

            Files.writeString(appFile, contractsSource("two", true), StandardCharsets.UTF_8);
            HotSwapStatus added = readStatus(post(port, "/_jolt/dev/reload"));
            assertEquals(3, added.generation());
            assertEquals("OK", added.status());
            assertTrue(added.contractsUpdated());
            assertTrue(Files.readString(llmsOut, StandardCharsets.UTF_8).contains("/extra"));
            assertFalse(ts1.equals(Files.readString(tsOut, StandardCharsets.UTF_8)));
        }
    }

    @Test
    void autoCloseableSupplierFactoryIsClosedOnceAfterSwapRollbackAndServerClose()
            throws Exception {
        Hooks.reset();
        try {
            Path srcDir = Files.createDirectories(tempDir.resolve("closeable-src"));
            Path appFile =
                    Files.createDirectories(srcDir.resolve("example")).resolve("CloseableApp.java");
            Files.writeString(
                    appFile, closeableSupplierSource("a1", false), StandardCharsets.UTF_8);

            try (HotSwapServer server =
                    Dev.hotSwap(
                            HotSwapOptions.of("example.CloseableApp", srcDir)
                                    .port(0)
                                    .debounce(Duration.ofHours(1)))) {
                int port = server.port();
                assertEquals("a1", get(port, "/who").body());
                assertEquals(0, count("a1:factory-close"));

                Files.writeString(
                        appFile, closeableSupplierSource("a2", true), StandardCharsets.UTF_8);
                assertEquals("OK", readStatus(post(port, "/_jolt/dev/reload")).status());
                awaitCount("a1:factory-close", 1);
                assertEquals(0, count("a2:factory-close"));
                assertEquals("a2", get(port, "/who").body());

                Hooks.failNextStart = true;
                Files.writeString(
                        appFile, closeableSupplierSource("a3", false), StandardCharsets.UTF_8);
                HotSwapStatus failed = readStatus(post(port, "/_jolt/dev/reload"));
                assertEquals("LOAD_ERROR", failed.status());
                assertEquals(1, count("a3:factory-close"));
                assertEquals(0, count("a2:factory-close"));
                assertEquals("a2", get(port, "/who").body());
            }

            assertEquals(1, count("a1:factory-close"));
            assertEquals(1, count("a2:factory-close"));
            assertEquals(1, count("a3:factory-close"));
            assertEquals(1, count("a2:resource-close"));
            assertTrue(
                    Hooks.EVENTS.indexOf("a2:resource-close")
                            < Hooks.EVENTS.indexOf("a2:factory-close"));
        } finally {
            Hooks.reset();
        }
    }

    @Test
    void sqlMigrationChangesTriggerDebouncedReloadAndAreReadChildFirst() throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("mig-src"));
        Path resDir = Files.createDirectories(tempDir.resolve("mig-res"));
        Path sql =
                Files.createDirectories(resDir.resolve("db").resolve("migration"))
                        .resolve("V1__init.sql");
        Files.writeString(sql, "create table t1 (id int);", StandardCharsets.UTF_8);
        Path appFile =
                Files.createDirectories(srcDir.resolve("example")).resolve("MigrationApp.java");
        Files.writeString(
                appFile,
                """
                package example;

                import in.jolt.App;
                import in.jolt.Jolt;
                import java.io.InputStream;
                import java.nio.charset.StandardCharsets;

                public final class MigrationApp {
                    public static App app() {
                        App app = Jolt.create();
                        app.get("/sql", (req, res) -> {
                            try (InputStream in =
                                    MigrationApp.class
                                            .getClassLoader()
                                            .getResourceAsStream("db/migration/V1__init.sql")) {
                                res.text(
                                        in == null
                                                ? "missing"
                                                : new String(
                                                        in.readAllBytes(),
                                                        StandardCharsets.UTF_8));
                            }
                        });
                        return app;
                    }
                }
                """,
                StandardCharsets.UTF_8);

        HotSwapOptions options =
                HotSwapOptions.of("example.MigrationApp", srcDir)
                        .resourceDir(resDir)
                        .debounce(Duration.ofMillis(60))
                        .port(0);
        try (HotSwapServer server = Dev.hotSwap(options)) {
            int port = server.port();
            assertEquals("create table t1 (id int);", get(port, "/sql").body());
            assertEquals(1, server.status().generation());

            Files.writeString(sql, "create table t1 (id int, name text);", StandardCharsets.UTF_8);
            HotSwapStatus st =
                    awaitGenerationAndBody(port, 2, "/sql", "create table t1 (id int, name text);");
            assertEquals("OK", st.status());
        }
    }

    private static String contractsSource(String body, boolean withExtra) {
        return """
                package example;

                import in.jolt.App;
                import in.jolt.Jolt;

                public final class ContractsApp {
                    public static App app() {
                        App app = Jolt.create();
                        app.get("/hello", (req, res) -> res.text("%s"));
                        %s
                        return app;
                    }
                }
                """
                .formatted(
                        body,
                        withExtra ? "app.get(\"/extra\", (req, res) -> res.text(\"x\"));" : "");
    }

    private static String closeableSupplierSource(String label, boolean withResource) {
        return """
                package example;

                import in.jolt.App;
                import in.jolt.Jolt;
                import in.jolt.dev.HotSwapServerV2Test;
                import in.jolt.dev.HotSwapTarget;
                import java.util.function.Supplier;

                public final class CloseableApp implements Supplier<Object>, AutoCloseable {
                    @Override
                    public Object get() {
                        App app = Jolt.create();
                        app.onStart(() -> HotSwapServerV2Test.Hooks.onStart("%s"));
                        app.get("/who", (req, res) -> res.text("%s"));
                        return %s;
                    }

                    @Override
                    public void close() {
                        HotSwapServerV2Test.Hooks.record("%s:factory-close");
                    }
                }
                """
                .formatted(
                        label,
                        label,
                        withResource
                                ? "HotSwapTarget.of(app, HotSwapServerV2Test.Hooks.resource(\""
                                        + label
                                        + "\"))"
                                : "app",
                        label);
    }

    private static int count(String event) {
        return java.util.Collections.frequency(Hooks.EVENTS, event);
    }

    private static void awaitCount(String event, int expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        CountDownLatch pause = new CountDownLatch(1);
        while (count(event) != expected && System.nanoTime() < deadline) {
            pause.await(15, TimeUnit.MILLISECONDS);
        }
        assertEquals(expected, count(event));
    }

    private static String lifecycleSource(String label) {
        return """
                package example;

                import in.jolt.App;
                import in.jolt.Jolt;
                import in.jolt.dev.HotSwapServerV2Test;
                import in.jolt.dev.HotSwapTarget;

                public final class LifecycleApp {
                    public static HotSwapTarget app() {
                        App app = Jolt.create();
                        app.onStart(() -> HotSwapServerV2Test.Hooks.onStart("%s"));
                        app.onStop(() -> HotSwapServerV2Test.Hooks.onStop("%s"));
                        app.get("/version", (req, res) -> res.text("%s"));
                        app.get("/slow", (req, res) -> {
                            HotSwapServerV2Test.Hooks.awaitSlowGate("%s");
                            res.text("slow-%s");
                        });
                        return HotSwapTarget.of(app, HotSwapServerV2Test.Hooks.resource("%s"));
                    }
                }
                """
                .formatted(label, label, label, label, label, label);
    }

    private static String mcpAppSource(String version) {
        return """
                package example;

                import in.jolt.App;
                import in.jolt.Capability;
                import in.jolt.Feature;
                import in.jolt.FeatureContext;
                import in.jolt.Jolt;

                public final class McpApp {
                    public record CreateOrder(String item) {}

                    public record OrderOut(String id, String item) {}

                    public static App app() {
                        App app = Jolt.create();
                        Capability<String> auth = Capability.of("auth", req -> "u1");
                        app.get("/version", (req, res) -> res.text("%s"));
                        app.get("/boom", (req, res) -> {
                            throw new IllegalStateException("mcp boom");
                        });
                        app.feature(new Feature() {
                            @Override
                            public String name() {
                                return "orders";
                            }

                            @Override
                            public String basePath() {
                                return "/api/orders";
                            }

                            @Override
                            public void register(FeatureContext ctx) {
                                ctx.routes().scoped(
                                        auth,
                                        r -> {
                                            r.get("/:id", (u, req) -> new OrderOut(req.param("id"), u))
                                                    .returns(OrderOut.class)
                                                    .tool("Fetch order");
                                            r.post(
                                                            "/",
                                                            CreateOrder.class,
                                                            (u, req, in) -> new OrderOut("new", in.item()))
                                                    .returns(OrderOut.class)
                                                    .previewable()
                                                    .tool("Create order");
                                        });
                            }
                        });
                        return app;
                    }
                }
                """
                .formatted(version);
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

    private HttpResponse<String> postJson(int port, String path, String body, String... headers)
            throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Map<?, ?> mcp(int port, String jsonRpcBody, String... headers) throws Exception {
        HttpResponse<String> res = postJson(port, "/_jolt/dev/mcp", jsonRpcBody, headers);
        assertEquals(200, res.statusCode(), res.body());
        return JSON.read(res.body().getBytes(StandardCharsets.UTF_8), Map.class);
    }

    private HotSwapStatus awaitGenerationAndBody(
            int port, int minGeneration, String path, String expectedBody) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        CountDownLatch pause = new CountDownLatch(1);
        HotSwapStatus status = readStatus(get(port, "/_jolt/dev/status"));
        HttpResponse<String> res = get(port, path);
        while ((status.generation() < minGeneration
                        || res.statusCode() != 200
                        || !expectedBody.equals(res.body()))
                && System.nanoTime() < deadline) {
            pause.await(15, TimeUnit.MILLISECONDS);
            status = readStatus(get(port, "/_jolt/dev/status"));
            res = get(port, path);
        }
        assertTrue(
                status.generation() >= minGeneration,
                "Timed out waiting for generation " + minGeneration);
        assertEquals(200, res.statusCode());
        assertEquals(expectedBody, res.body());
        return status;
    }

    private static HotSwapStatus readStatus(HttpResponse<String> res) {
        assertEquals(200, res.statusCode());
        return JSON.read(res.body().getBytes(StandardCharsets.UTF_8), HotSwapStatus.class);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<?, ?>> readTraceList(HttpResponse<String> res) {
        assertEquals(200, res.statusCode());
        return JSON.read(res.body().getBytes(StandardCharsets.UTF_8), List.class);
    }

    @SuppressWarnings("unchecked")
    private static String firstContentText(Map<?, ?> callResult) {
        List<Map<?, ?>> content = (List<Map<?, ?>>) callResult.get("content");
        return String.valueOf(content.get(0).get("text"));
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> firstResourceEntry(Map<?, ?> rpcResponse) {
        Map<?, ?> result = (Map<?, ?>) rpcResponse.get("result");
        List<Map<?, ?>> contents = (List<Map<?, ?>>) result.get("contents");
        return contents.get(0);
    }
}
