package in.jolt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class Http2Test {

    private static final byte[] BIG = new byte[1024 * 1024];

    static {
        for (int i = 0; i < BIG.length; i++) {
            BIG[i] = (byte) (i * 31);
        }
    }

    private static HttpClient client;

    @BeforeAll
    static void setUp() throws Exception {
        client =
                HttpClient.newBuilder()
                        .sslContext(TestCerts.trusting())
                        .version(HttpClient.Version.HTTP_2)
                        .connectTimeout(Duration.ofSeconds(5))
                        .build();
    }

    private static JoltConfig tls() throws Exception {
        return JoltConfig.defaults().tls(TestCerts.keystore(), TestCerts.PASSWORD);
    }

    private static App app(JoltConfig config) {
        App app = Jolt.create(config);
        app.get("/proto", (req, res) -> res.text(req.protocol() + " " + req.scheme()));
        app.post("/echo", (req, res) -> res.send(req.body()));
        app.get("/big", (req, res) -> res.send(BIG));
        app.get(
                "/boom",
                (req, res) -> {
                    throw new IllegalStateException("boom");
                });
        app.get(
                "/stream",
                (req, res) -> {
                    ResponseStream s = res.stream();
                    s.write("one,");
                    s.write("two,");
                    s.write("three");
                });
        app.get(
                "/sse",
                (req, res) -> {
                    EventStream s = res.sse();
                    s.event("1", "tick", "a");
                    s.event("b");
                });
        app.get(
                "/partial",
                (req, res) -> {
                    res.stream().write("partial");
                    throw new IllegalStateException("after streaming");
                });
        return app;
    }

    private static URI uri(Server server, String scheme, String path) {
        return URI.create(scheme + "://127.0.0.1:" + server.port() + path);
    }

    private static HttpResponse<String> get(Server server, String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(server, "https", path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void negotiatesH2AndReportsTheProtocol() throws Exception {
        try (Server server = app(tls().http2(true)).listen(0)) {
            HttpResponse<String> r = get(server, "/proto");
            assertEquals(HttpClient.Version.HTTP_2, r.version());
            assertEquals(200, r.statusCode());
            assertEquals("HTTP/2 https", r.body());
        }
    }

    @Test
    void flagOffStaysOnHttp11() throws Exception {
        try (Server server = app(tls()).listen(0)) {
            HttpResponse<String> r = get(server, "/proto");
            assertEquals(HttpClient.Version.HTTP_1_1, r.version());
            assertEquals("HTTP/1.1 https", r.body());
        }
    }

    @Test
    void postIsEchoed() throws Exception {
        try (Server server = app(tls().http2(true)).listen(0)) {
            byte[] body = Arrays.copyOf(BIG, 200_000);
            HttpResponse<byte[]> r =
                    client.send(
                            HttpRequest.newBuilder(uri(server, "https", "/echo"))
                                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                                    .build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(HttpClient.Version.HTTP_2, r.version());
            assertArrayEquals(body, r.body());
        }
    }

    @Test
    void oneMegabyteResponseHonoursFlowControl() throws Exception {
        try (Server server = app(tls().http2(true)).listen(0)) {
            HttpResponse<byte[]> r =
                    client.send(
                            HttpRequest.newBuilder(uri(server, "https", "/big")).build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(
                    String.valueOf(BIG.length), r.headers().firstValue("content-length").get());
            assertArrayEquals(BIG, r.body());
        }
    }

    @Test
    void hundredParallelRequestsShareTheConnection() throws Exception {
        try (Server server = app(tls().http2(true).maxRequestsPerConnection(1000)).listen(0)) {
            get(server, "/proto");
            List<CompletableFuture<HttpResponse<String>>> all = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                all.add(
                        client.sendAsync(
                                HttpRequest.newBuilder(uri(server, "https", "/proto")).build(),
                                HttpResponse.BodyHandlers.ofString()));
            }
            for (CompletableFuture<HttpResponse<String>> f : all) {
                HttpResponse<String> r = f.get(20, TimeUnit.SECONDS);
                assertEquals(200, r.statusCode());
                assertEquals("HTTP/2 https", r.body());
            }
        }
    }

    @Test
    void streamAndSseEndTheStreamNotTheConnection() throws Exception {
        try (Server server = app(tls().http2(true)).listen(0)) {
            assertEquals("one,two,three", get(server, "/stream").body());
            HttpResponse<String> sse = get(server, "/sse");
            assertEquals("text/event-stream", sse.headers().firstValue("content-type").get());
            assertEquals("id: 1\nevent: tick\ndata: a\n\ndata: b\n\n", sse.body());
            assertEquals(HttpClient.Version.HTTP_2, get(server, "/proto").version());
        }
    }

    @Test
    void throwingHandlerGets500WhileItsSiblingSucceeds() throws Exception {
        try (Server server = app(tls().http2(true)).listen(0)) {
            get(server, "/proto");
            var boom =
                    client.sendAsync(
                            HttpRequest.newBuilder(uri(server, "https", "/boom")).build(),
                            HttpResponse.BodyHandlers.ofString());
            var ok =
                    client.sendAsync(
                            HttpRequest.newBuilder(uri(server, "https", "/proto")).build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(500, boom.get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(200, ok.get(10, TimeUnit.SECONDS).statusCode());
        }
    }

    @Test
    void throwAfterStreamingResetsOnlyThatStream() throws Exception {
        try (Server server = app(tls().http2(true)).listen(0)) {
            get(server, "/proto");
            ExecutionException e =
                    assertThrows(
                            ExecutionException.class,
                            () ->
                                    client.sendAsync(
                                                    HttpRequest.newBuilder(
                                                                    uri(
                                                                            server,
                                                                            "https",
                                                                            "/partial"))
                                                            .build(),
                                                    HttpResponse.BodyHandlers.ofString())
                                            .get(10, TimeUnit.SECONDS));
            assertTrue(e.getCause() instanceof IOException, String.valueOf(e.getCause()));
            HttpResponse<String> after = get(server, "/proto");
            assertEquals(200, after.statusCode());
            assertEquals(HttpClient.Version.HTTP_2, after.version());
        }
    }

    @Test
    void webSocketStaysOnHttp11WhenH2IsOffered() throws Exception {
        App app = app(tls().http2(true));
        app.ws("/ws", WebSocketHandler.text((s, m) -> s.send("echo " + m)));
        try (Server server = app.listen(0)) {
            CompletableFuture<String> got = new CompletableFuture<>();
            WebSocket ws =
                    client.newWebSocketBuilder()
                            .buildAsync(
                                    uri(server, "wss", "/ws"),
                                    new WebSocket.Listener() {
                                        @Override
                                        public CompletionStage<?> onText(
                                                WebSocket w, CharSequence data, boolean last) {
                                            got.complete(data.toString());
                                            return null;
                                        }
                                    })
                            .get(10, TimeUnit.SECONDS);
            ws.sendText("hi", true).get(10, TimeUnit.SECONDS);
            assertEquals("echo hi", got.get(10, TimeUnit.SECONDS));
            ws.abort();
        }
    }

    @Test
    void headSendsHeadersOnly() throws Exception {
        try (Server server = app(tls().http2(true)).listen(0)) {
            HttpResponse<byte[]> r =
                    client.send(
                            HttpRequest.newBuilder(uri(server, "https", "/big"))
                                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                                    .build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, r.statusCode());
            assertEquals(
                    String.valueOf(BIG.length), r.headers().firstValue("content-length").get());
            assertEquals(0, r.body().length);
        }
    }

    @Test
    void oversizedBodyGets413() throws Exception {
        try (Server server = app(tls().http2(true).maxBodyBytes(1024)).listen(0)) {
            HttpResponse<String> r =
                    client.send(
                            HttpRequest.newBuilder(uri(server, "https", "/echo"))
                                    .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[4096]))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(413, r.statusCode());
            assertEquals(200, get(server, "/proto").statusCode());
        }
    }

    @Test
    void closeLetsAnInFlightStreamFinish() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        App app = app(tls().http2(true));
        app.get(
                "/slow",
                (req, res) -> {
                    entered.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                    res.text("done");
                });
        CountDownLatch draining = new CountDownLatch(1);
        app.onDraining(draining::countDown);
        Server server = app.listen(0);
        var pending =
                client.sendAsync(
                        HttpRequest.newBuilder(uri(server, "https", "/slow")).build(),
                        HttpResponse.BodyHandlers.ofString());
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        CompletableFuture<Void> closing = CompletableFuture.runAsync(server::close);
        assertTrue(draining.await(10, TimeUnit.SECONDS));
        assertTrue(!closing.isDone());
        release.countDown();
        HttpResponse<String> r = pending.get(10, TimeUnit.SECONDS);
        assertEquals(200, r.statusCode());
        assertEquals("done", r.body());
        closing.get(10, TimeUnit.SECONDS);
    }

    @Test
    void slowHandlerOutlastsTheKeepAliveTimeout() throws Exception {
        App app = app(tls().http2(true).keepAliveTimeout(Duration.ofMillis(200)));
        app.get(
                "/wait",
                (req, res) -> {
                    new CountDownLatch(1).await(700, TimeUnit.MILLISECONDS);
                    res.text("waited");
                });
        try (Server server = app.listen(0)) {
            HttpResponse<String> r = get(server, "/wait");
            assertEquals(HttpClient.Version.HTTP_2, r.version());
            assertEquals("waited", r.body());
        }
    }

    @Test
    void h2cUpgradeOnCleartextIsServedAsHttp11() throws Exception {
        try (Server server = app(JoltConfig.defaults().http2(true)).listen(0)) {
            HttpResponse<String> r =
                    client.send(
                            HttpRequest.newBuilder(uri(server, "http", "/proto")).build(),
                            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(HttpClient.Version.HTTP_1_1, r.version());
            assertEquals("HTTP/1.1 http", r.body());
        }
    }

    @Test
    void expiredHubStreamIsResetSoTheClientCanReconnect() throws Exception {
        Hub<String> hub = Hub.create();
        App app =
                app(
                        tls().http2(true)
                                .streamTimeouts(Duration.ofSeconds(30), Duration.ofMillis(300)));
        app.get("/events", (req, res) -> hub.sse("t", req, res));
        try (Server server = app.listen(0)) {
            ExecutionException e =
                    assertThrows(
                            ExecutionException.class,
                            () ->
                                    client.sendAsync(
                                                    HttpRequest.newBuilder(
                                                                    uri(server, "https", "/events"))
                                                            .build(),
                                                    HttpResponse.BodyHandlers.ofString())
                                            .get(3, TimeUnit.SECONDS));
            assertTrue(e.getCause() instanceof IOException, String.valueOf(e.getCause()));
            assertEquals(200, get(server, "/proto").statusCode());
        }
    }
}
