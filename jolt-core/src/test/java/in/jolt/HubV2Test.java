package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class HubV2Test {

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;
        private final ZoneId zone;

        MutableClock(long initialMillis) {
            this(initialMillis, ZoneOffset.UTC);
        }

        private MutableClock(long initialMillis, ZoneId zone) {
            this.millis = new AtomicLong(initialMillis);
            this.zone = zone;
        }

        void advance(Duration delta) {
            millis.addAndGet(delta.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(millis.get(), zone);
        }

        @Override
        public long millis() {
            return millis.get();
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }

    private record Received(long id, String message) {}

    private record SseFrame(String id, String event, String data) {}

    private static SseFrame readFrame(BufferedReader reader) throws IOException {
        String id = null;
        String event = null;
        StringBuilder data = null;
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (data != null) {
                    return new SseFrame(id, event, data.toString());
                }
                id = null;
                event = null;
                continue;
            }
            if (line.startsWith(":")) {
                continue;
            }
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) {
                value = value.substring(1);
            }
            switch (field) {
                case "id" -> id = value;
                case "event" -> event = value;
                case "data" -> {
                    data = data == null ? new StringBuilder() : data.append('\n');
                    data.append(value);
                }
                default -> {}
            }
        }
        return null;
    }

    @Test
    void closeClosesOnlyTargetTopicAndActiveSseStreams() throws Exception {
        Hub<String> hub = Hub.create(8, 100, 4);
        BlockingQueue<Received> gotA1 = new ArrayBlockingQueue<>(8);
        BlockingQueue<Received> gotA2 = new ArrayBlockingQueue<>(8);
        BlockingQueue<Received> gotB = new ArrayBlockingQueue<>(8);

        Hub<String>.Subscription subA1 =
                hub.subscribe("a", null, (id, m) -> gotA1.add(new Received(id, m)));
        Hub<String>.Subscription subA2 =
                hub.subscribe("a", null, (id, m) -> gotA2.add(new Received(id, m)));
        Hub<String>.Subscription subB =
                hub.subscribe("b", null, (id, m) -> gotB.add(new Received(id, m)));

        hub.publishWithId("a", "hello-a");
        assertEquals("hello-a", gotA1.poll(5, TimeUnit.SECONDS).message());
        assertEquals("hello-a", gotA2.poll(5, TimeUnit.SECONDS).message());

        assertEquals(2, hub.close("a"));
        assertFalse(subA1.isOpen());
        assertFalse(subA2.isOpen());
        assertTrue(subB.isOpen());
        assertEquals(0, hub.subscribers("a"));
        assertEquals(1, hub.subscribers("b"));
        assertEquals(0, hub.close("a"));
        assertEquals(0, hub.close("missing"));
        assertThrows(NullPointerException.class, () -> hub.close(null));

        BlockingQueue<Received> afterClose = new ArrayBlockingQueue<>(8);
        try (Hub<String>.Subscription freshA =
                hub.subscribe("a", "0", (id, m) -> afterClose.add(new Received(id, m)))) {
            hub.publishWithId("a", "new-a");
            assertEquals("new-a", afterClose.poll(5, TimeUnit.SECONDS).message());
        }
        subB.close();
        hub.closeAll();

        App app = Jolt.create();
        app.get(
                "/sse/:topic",
                (req, res) ->
                        hub.sse(
                                req.param("topic"),
                                req,
                                res,
                                null,
                                () -> new Hub.SseEvent("ready", "ok")));
        try (HttpClient client = HttpClient.newHttpClient();
                Server server = app.listen(0)) {
            URI uri1 = URI.create("http://127.0.0.1:" + server.port() + "/sse/room-1");
            URI uri2 = URI.create("http://127.0.0.1:" + server.port() + "/sse/room-2");
            HttpResponse<InputStream> r1 =
                    client.send(
                            HttpRequest.newBuilder(uri1).build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            HttpResponse<InputStream> r2 =
                    client.send(
                            HttpRequest.newBuilder(uri2).build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            try (BufferedReader br1 =
                            new BufferedReader(
                                    new InputStreamReader(r1.body(), StandardCharsets.UTF_8));
                    BufferedReader br2 =
                            new BufferedReader(
                                    new InputStreamReader(r2.body(), StandardCharsets.UTF_8))) {
                assertEquals(new SseFrame(null, "ready", "ok"), readFrame(br1));
                assertEquals(new SseFrame(null, "ready", "ok"), readFrame(br2));

                assertEquals(1, hub.close("room-1"));
                assertNull(readFrame(br1));
                assertEquals(0, hub.subscribers("room-1"));
                assertEquals(1, hub.subscribers("room-2"));

                Hub.Published pub2 = hub.publishWithId("room-2", "still-open");
                assertEquals(1, pub2.delivered());
                assertEquals(
                        new SseFrame(Long.toString(pub2.id()), null, "still-open"), readFrame(br2));

                assertEquals(1, hub.close("room-2"));
                assertNull(readFrame(br2));
            }
        }
    }

    @Test
    void closeAllClosesAllTopicsAndSubscribers() throws Exception {
        Hub<String> hub = Hub.create(8, 100, 4);
        Hub<String>.Subscription s1 = hub.subscribe("t1", null, (id, m) -> {});
        Hub<String>.Subscription s2 = hub.subscribe("t1", null, (id, m) -> {});
        Hub<String>.Subscription s3 = hub.subscribe("t2", null, (id, m) -> {});
        hub.publishWithId("idle", "buffered");

        assertEquals(3, hub.topicCount());
        assertEquals(3, hub.subscribers());

        assertEquals(3, hub.closeAll());
        assertFalse(s1.isOpen());
        assertFalse(s2.isOpen());
        assertFalse(s3.isOpen());
        assertEquals(0, hub.subscribers());
        assertEquals(0, hub.topicCount());
        assertEquals(0, hub.closeAll());
    }

    @Test
    void publishWithIdReturnsIncreasingIdsAndAccurateDeliveredCounts() throws Exception {
        for (Hub<String> hub : List.of(Hub.<String>create(), Hub.<String>create(8, 100, 4))) {
            Hub.Published empty = hub.publishWithId("empty", "none");
            assertEquals(0, empty.delivered());

            BlockingQueue<Received> q1 = new ArrayBlockingQueue<>(8);
            BlockingQueue<Received> q2 = new ArrayBlockingQueue<>(8);
            try (Hub<String>.Subscription s1 =
                            hub.subscribe("t", null, (id, m) -> q1.add(new Received(id, m)));
                    Hub<String>.Subscription s2 =
                            hub.subscribe("t", null, (id, m) -> q2.add(new Received(id, m)))) {
                Hub.Published p1 = hub.publishWithId("t", "one");
                Hub.Published p2 = hub.publishWithId("t", "two");

                assertTrue(p1.id() > empty.id());
                assertTrue(p2.id() > p1.id());
                assertEquals(2, p1.delivered());
                assertEquals(2, p2.delivered());

                assertEquals(new Received(p1.id(), "one"), q1.poll(5, TimeUnit.SECONDS));
                assertEquals(new Received(p2.id(), "two"), q1.poll(5, TimeUnit.SECONDS));
                assertEquals(new Received(p1.id(), "one"), q2.poll(5, TimeUnit.SECONDS));
                assertEquals(new Received(p2.id(), "two"), q2.poll(5, TimeUnit.SECONDS));
            }
            assertThrows(NullPointerException.class, () -> hub.publishWithId(null, "x"));
            assertThrows(NullPointerException.class, () -> hub.publishWithId("t", null));
        }
    }

    @Test
    void replayTtlValidationAndExpirationWithFakeClock() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> Hub.create(8, 10, 4, null));
        assertThrows(IllegalArgumentException.class, () -> Hub.create(8, 10, 4, Duration.ZERO));
        assertThrows(
                IllegalArgumentException.class, () -> Hub.create(8, 10, 4, Duration.ofMillis(-1)));

        MutableClock clock = new MutableClock(0L);
        Hub<String> hub = Hub.create(8, 100, 4, Duration.ofSeconds(5), clock);
        Hub.Published p1 = hub.publishWithId("t", "m1");
        assertEquals(0, p1.delivered());
        assertEquals(1, hub.topicCount());

        clock.advance(Duration.ofSeconds(3));
        assertEquals(0, hub.subscribers("t"));
        assertEquals(1, hub.topicCount());

        BlockingQueue<Received> replayed = new ArrayBlockingQueue<>(8);
        Hub<String>.Subscription s1 =
                hub.subscribe("t", "0", (id, m) -> replayed.add(new Received(id, m)));
        assertEquals(new Received(p1.id(), "m1"), replayed.poll(5, TimeUnit.SECONDS));

        // Staying subscribed keeps the topic alive well past the idle TTL.
        clock.advance(Duration.ofSeconds(20));
        assertEquals(1, hub.subscribers("t"));
        assertEquals(1, hub.topicCount());

        s1.close();
        assertEquals(1, hub.topicCount());

        clock.advance(Duration.ofSeconds(4));
        assertEquals(1, hub.topicCount());

        clock.advance(Duration.ofSeconds(1));
        assertEquals(0, hub.subscribers("t"));
        assertEquals(0, hub.topicCount());

        // Stale buffer is also dropped in register and publishWithId between sweeps.
        Hub.Published pOld = hub.publishWithId("t", "old");
        clock.advance(Duration.ofMillis(4_900));
        assertEquals(0, hub.subscribers("other"));
        clock.advance(Duration.ofMillis(100));

        BlockingQueue<Received> afterExpiry = new ArrayBlockingQueue<>(8);
        try (Hub<String>.Subscription s2 =
                hub.subscribe("t", "0", (id, m) -> afterExpiry.add(new Received(id, m)))) {
            Hub.Published pFresh = hub.publishWithId("t", "fresh");
            Received got = afterExpiry.poll(5, TimeUnit.SECONDS);
            assertEquals(new Received(pFresh.id(), "fresh"), got);
            assertTrue(got.id() > pOld.id());
        }

        // Sub-second TTL starting at clock=0 still allows immediate eviction once elapsed.
        MutableClock shortClock = new MutableClock(0L);
        Hub<String> shortHub = Hub.create(8, 100, 4, Duration.ofMillis(200), shortClock);
        shortHub.publishWithId("s", "v1");
        assertEquals(1, shortHub.topicCount());
        shortClock.advance(Duration.ofMillis(200));
        assertEquals(0, shortHub.subscribers("s"));
        assertEquals(0, shortHub.topicCount());
    }

    @Test
    void sseSupportsNamedEventsInitialSnapshotAndSseEventPayload() throws Exception {
        assertThrows(NullPointerException.class, () -> new Hub.SseEvent("x", null));
        Hub.SseEvent unnamed = new Hub.SseEvent(null, "ok");
        assertNull(unnamed.name());

        Hub<Map<String, Object>> mapHub = Hub.create();
        Hub<Hub.SseEvent> eventHub = Hub.create();
        CountDownLatch nullInitReady = new CountDownLatch(1);

        App app = Jolt.create();
        app.get(
                "/named",
                (req, res) ->
                        mapHub.sse(
                                "rooms",
                                req,
                                res,
                                m -> (String) m.get("type"),
                                () -> new Hub.SseEvent("snapshot", Map.of("count", 0))));
        app.get(
                "/null-init",
                (req, res) ->
                        mapHub.sse(
                                "null-init",
                                req,
                                res,
                                m -> (String) m.get("type"),
                                () -> {
                                    nullInitReady.countDown();
                                    return null;
                                }));
        app.get(
                "/typed",
                (req, res) ->
                        eventHub.sse(
                                "typed", req, res, null, () -> new Hub.SseEvent("init", "ready")));

        try (HttpClient client = HttpClient.newHttpClient();
                Server server = app.listen(0)) {
            URI namedUri = URI.create("http://127.0.0.1:" + server.port() + "/named");
            HttpResponse<InputStream> namedRes =
                    client.send(
                            HttpRequest.newBuilder(namedUri).build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            try (BufferedReader br =
                    new BufferedReader(
                            new InputStreamReader(namedRes.body(), StandardCharsets.UTF_8))) {
                assertEquals(new SseFrame(null, "snapshot", "{\"count\":0}"), readFrame(br));

                Hub.Published p1 = mapHub.publishWithId("rooms", Map.of("type", "joined", "n", 1));
                SseFrame f1 = readFrame(br);
                assertEquals(Long.toString(p1.id()), f1.id());
                assertEquals("joined", f1.event());
                assertTrue(f1.data().contains("\"n\":1"), f1.data());
                mapHub.close("rooms");
                assertNull(readFrame(br));
            }

            URI nullUri = URI.create("http://127.0.0.1:" + server.port() + "/null-init");
            HttpResponse<InputStream> nullRes =
                    client.send(
                            HttpRequest.newBuilder(nullUri).build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            assertTrue(nullInitReady.await(5, TimeUnit.SECONDS));
            try (BufferedReader br =
                    new BufferedReader(
                            new InputStreamReader(nullRes.body(), StandardCharsets.UTF_8))) {
                Hub.Published p = mapHub.publishWithId("null-init", Map.of("type", "tick", "v", 7));
                SseFrame first = readFrame(br);
                assertEquals(Long.toString(p.id()), first.id());
                assertEquals("tick", first.event());
                assertTrue(first.data().contains("\"v\":7"), first.data());
                mapHub.close("null-init");
                assertNull(readFrame(br));
            }

            URI typedUri = URI.create("http://127.0.0.1:" + server.port() + "/typed");
            HttpResponse<InputStream> typedRes =
                    client.send(
                            HttpRequest.newBuilder(typedUri).build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            try (BufferedReader br =
                    new BufferedReader(
                            new InputStreamReader(typedRes.body(), StandardCharsets.UTF_8))) {
                assertEquals(new SseFrame(null, "init", "ready"), readFrame(br));

                Hub.Published p1 =
                        eventHub.publishWithId("typed", new Hub.SseEvent("alert", Map.of("a", 1)));
                assertEquals(
                        new SseFrame(Long.toString(p1.id()), "alert", "{\"a\":1}"), readFrame(br));

                Hub.Published p2 = eventHub.publishWithId("typed", new Hub.SseEvent(null, "plain"));
                assertEquals(new SseFrame(Long.toString(p2.id()), null, "plain"), readFrame(br));

                eventHub.close("typed");
                assertNull(readFrame(br));
            }
        }

        // Verify replay + initialEvent order: snapshot precedes replayed events.
        Hub<String> replayHub = Hub.create(8, 100, 4);
        Hub.Published missed = replayHub.publishWithId("replay-sse", "missed-msg");
        App replayApp = Jolt.create();
        replayApp.get(
                "/replay-sse",
                (req, res) ->
                        replayHub.sse(
                                "replay-sse",
                                req,
                                res,
                                m -> "msg",
                                () -> new Hub.SseEvent("snap", "v0")));
        try (HttpClient client = HttpClient.newHttpClient();
                Server server = replayApp.listen(0)) {
            URI uri = URI.create("http://127.0.0.1:" + server.port() + "/replay-sse");
            HttpResponse<InputStream> res =
                    client.send(
                            HttpRequest.newBuilder(uri).header("Last-Event-ID", "0").build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            try (BufferedReader br =
                    new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                List<SseFrame> frames = new ArrayList<>();
                frames.add(readFrame(br));
                frames.add(readFrame(br));
                assertEquals(
                        List.of(
                                new SseFrame(null, "snap", "v0"),
                                new SseFrame(Long.toString(missed.id()), "msg", "missed-msg")),
                        frames);
                replayHub.close("replay-sse");
                assertNull(readFrame(br));
            }
        }
    }
}
