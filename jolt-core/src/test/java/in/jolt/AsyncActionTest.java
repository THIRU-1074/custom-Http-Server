package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.ActionStore.StoredAction;
import in.jolt.test.JoltTest;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class AsyncActionTest {

    record JobInput(String name) {}

    record StepOut(String value) {}

    record JobResult(String summary) {}

    @Test
    void postReturnsAcceptedAndGetWithWaitReturnsDone() {
        App app = Jolt.create();
        app.action(
                "/jobs",
                JobInput.class,
                (in, ctx) -> {
                    ctx.progress("init", 10);
                    StepOut s1 =
                            ctx.step("fetch", StepOut.class, () -> new StepOut("ok:" + in.name()));
                    ctx.progress("finish", 90);
                    return new JobResult(s1.value());
                });

        var client = JoltTest.of(app);
        var post = client.post("/jobs").json(new JobInput("alpha")).expect(202);
        String id = (String) post.jsonField("id");
        assertNotNull(id);
        post.header("Location", "/jobs/" + id)
                .jsonEquals("status", "running")
                .jsonEquals("href", "/jobs/" + id)
                .jsonEquals("eventsHref", "/jobs/" + id + "/events");

        var done = client.get("/jobs/" + id + "?wait=5").expect(200);
        done.jsonEquals("id", id)
                .jsonEquals("status", "done")
                .jsonEquals("percent", 100)
                .jsonEquals("result.summary", "ok:alpha")
                .jsonEquals("error", null);
        assertEquals(List.of("fetch"), done.jsonField("steps"));
    }

    @Test
    void postWithWaitCompletesInOneRequest() {
        App app = Jolt.create();
        app.action("/quick", ctx -> Map.of("ok", true));

        var client = JoltTest.of(app);
        var res = client.post("/quick?wait=5").expect(200);
        String id = (String) res.jsonField("id");
        res.header("Location", "/quick/" + id)
                .jsonEquals("status", "done")
                .jsonEquals("result.ok", true);

        client.post("/quick?wait=-1").expect(400);
        client.post("/quick?wait=31").expect(400);
        client.post("/quick?wait=abc").expect(400);
    }

    @Test
    void idempotencyKeyReplaysExistingAndRejectsInvalidKeys() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch gate = new CountDownLatch(1);
        App app = Jolt.create();
        app.action(
                "/imports",
                JobInput.class,
                (in, ctx) -> {
                    runs.incrementAndGet();
                    gate.await(5, TimeUnit.SECONDS);
                    return Map.of("name", in.name());
                });

        var client = JoltTest.of(app);
        client.post("/imports").header("Idempotency-Key", "").json(new JobInput("a")).expect(400);
        client.post("/imports")
                .header("Idempotency-Key", "bad key with spaces")
                .json(new JobInput("a"))
                .expect(400);
        client.post("/imports")
                .header("Idempotency-Key", "x".repeat(129))
                .json(new JobInput("a"))
                .expect(400);

        var first =
                client.post("/imports")
                        .header("Idempotency-Key", "key-1")
                        .json(new JobInput("a"))
                        .expect(202);
        String id = (String) first.jsonField("id");
        assertNull(first.header("Idempotency-Replayed"));

        var whileRunning =
                client.post("/imports")
                        .header("Idempotency-Key", "key-1")
                        .json(new JobInput("a"))
                        .expect(202);
        whileRunning
                .header("Location", "/imports/" + id)
                .header("Idempotency-Replayed", "true")
                .jsonEquals("id", id)
                .jsonEquals("status", "running");

        gate.countDown();
        client.get("/imports/" + id + "?wait=5").expect(200).jsonEquals("status", "done");

        var afterDone =
                client.post("/imports")
                        .header("Idempotency-Key", "key-1")
                        .json(new JobInput("a"))
                        .expect(200);
        afterDone
                .header("Location", "/imports/" + id)
                .header("Idempotency-Replayed", "true")
                .jsonEquals("id", id)
                .jsonEquals("status", "done")
                .jsonEquals("result.name", "a");
        assertEquals(1, runs.get());
    }

    @Test
    void postWithEventStreamAcceptHeaderStreamsProgressAndTerminatesCleanly() {
        App app = Jolt.create();
        app.action(
                "/stream",
                JobInput.class,
                (in, ctx) -> {
                    ctx.progress("loading", -10);
                    ctx.step("parse", String.class, () -> in.name());
                    ctx.progress("saving", 150);
                    return Map.of("done", in.name());
                });

        var res =
                JoltTest.of(app)
                        .post("/stream")
                        .header("Accept", "text/event-stream")
                        .json(new JobInput("batch"))
                        .expect(200);
        res.header("Content-Type", "text/event-stream");
        List<JoltTest.Event> events = res.events();
        List<String> names = events.stream().map(JoltTest.Event::name).toList();
        assertEquals(List.of("progress", "step_done", "progress", "done"), names);
        assertTrue(events.get(0).data().contains("\"percent\":0"), events.get(0).data());
        assertTrue(events.get(2).data().contains("\"percent\":100"), events.get(2).data());
        assertTrue(events.get(3).data().contains("\"status\":\"done\""), events.get(3).data());
        assertNull(res.streamError());
    }

    @Test
    void eventsEndpointReplaysMissedEventsFromLastEventIdAndTerminates() {
        App app = Jolt.create();
        app.action(
                "/replay",
                ctx -> {
                    ctx.progress("s1", 25);
                    ctx.step("one", String.class, () -> "v1");
                    ctx.progress("s2", 75);
                    return Map.of("ok", 1);
                });

        var client = JoltTest.of(app);
        String id = (String) client.post("/replay?wait=5").expect(200).jsonField("id");

        var all = client.get("/replay/" + id + "/events").expect(200).events();
        assertEquals(
                List.of("progress", "step_done", "progress", "done"),
                all.stream().map(JoltTest.Event::name).toList());

        String firstEventId = all.get(0).id();
        var missed =
                client.get("/replay/" + id + "/events")
                        .header("Last-Event-ID", firstEventId)
                        .expect(200)
                        .events();
        assertEquals(
                List.of("step_done", "progress", "done"),
                missed.stream().map(JoltTest.Event::name).toList());

        String lastEventId = all.get(all.size() - 1).id();
        var afterTerminal =
                client.get("/replay/" + id + "/events")
                        .header("Last-Event-ID", lastEventId)
                        .expect(200)
                        .events();
        assertEquals(1, afterTerminal.size());
        assertEquals("done", afterTerminal.get(0).name());
    }

    @Test
    void deleteCooperativelyCancelsBlockedAction() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean sawCancelled = new AtomicBoolean();
        App app = Jolt.create();
        app.action(
                "/long",
                ctx -> {
                    started.countDown();
                    try {
                        Thread.sleep(10_000);
                    } catch (InterruptedException e) {
                        sawCancelled.set(ctx.isCancelled());
                        throw e;
                    }
                    return "never";
                });

        var client = JoltTest.of(app);
        String id = (String) client.post("/long").expect(202).jsonField("id");
        assertTrue(started.await(5, TimeUnit.SECONDS));

        client.delete("/long/" + id)
                .expect(200)
                .jsonEquals("id", id)
                .jsonEquals("status", "cancelled");

        client.get("/long/" + id).expect(200).jsonEquals("status", "cancelled");
        client.get("/long/" + id + "/events").expect(200);
        // Wait briefly for the virtual thread to observe interrupt
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!sawCancelled.get() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(sawCancelled.get());
    }

    @Test
    void failureHidesRawExceptionMessage() {
        App app = Jolt.create();
        app.action(
                "/boom",
                ctx -> {
                    throw new IllegalStateException("secret-db-password-leak");
                });

        var client = JoltTest.of(app);
        var res = client.post("/boom?wait=5").expect(200);
        res.jsonEquals("status", "failed").jsonEquals("error", "Action failed");
        assertFalse(res.text().contains("secret-db-password-leak"));

        String id = (String) res.jsonField("id");
        var events = client.get("/boom/" + id + "/events").expect(200).events();
        assertEquals("failed", events.get(events.size() - 1).name());
        assertFalse(events.get(events.size() - 1).data().contains("secret-db-password-leak"));
    }

    @Test
    void ownerIsolationEnforces401WhenMissingAnd404ForWrongOwner() {
        App app = Jolt.create();
        AsyncActionOptions opts = AsyncActionOptions.defaults().owner(req -> req.header("X-User"));
        app.action("/owned", opts, ctx -> Map.of("owner", ctx.owner()));

        var client = JoltTest.of(app);
        client.post("/owned").expect(401);

        String id =
                (String)
                        client.post("/owned?wait=5")
                                .header("X-User", "alice")
                                .expect(200)
                                .jsonField("id");

        client.get("/owned/" + id).expect(401);
        client.get("/owned/" + id).header("X-User", "bob").expect(404);
        client.get("/owned/" + id + "/events").header("X-User", "bob").expect(404);
        client.delete("/owned/" + id).header("X-User", "bob").expect(404);
        client.get("/owned/" + id)
                .header("X-User", "alice")
                .expect(200)
                .jsonEquals("result.owner", "alice");
    }

    @Test
    void capacityBoundReturns503WithRetryAfter() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        App app = Jolt.create();
        app.action(
                "/bounded",
                AsyncActionOptions.defaults().maxRunning(1),
                ctx -> {
                    started.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return "ok";
                });

        var client = JoltTest.of(app);
        String id = (String) client.post("/bounded").expect(202).jsonField("id");
        assertTrue(started.await(5, TimeUnit.SECONDS));

        client.post("/bounded").expect(503).header("Retry-After", "1");

        release.countDown();
        client.get("/bounded/" + id + "?wait=5").expect(200).jsonEquals("status", "done");
        client.post("/bounded?wait=5").expect(200).jsonEquals("status", "done");
    }

    @Test
    void inMemoryStepCheckpointingAndResumeSkipsCompletedSteps() {
        ActionStore store = ActionStore.inMemory();
        AtomicInteger step1Calls = new AtomicInteger();
        AtomicInteger nullStepCalls = new AtomicInteger();
        AtomicBoolean failStep2 = new AtomicBoolean(true);

        AsyncAction<JobInput, JobResult> action =
                AsyncAction.create(
                        "/resumable",
                        JobInput.class,
                        AsyncActionOptions.defaults().store(store),
                        (in, ctx) -> {
                            String s1 =
                                    ctx.step(
                                            "step1",
                                            String.class,
                                            () -> {
                                                step1Calls.incrementAndGet();
                                                return "first:" + in.name();
                                            });
                            ctx.step(
                                    "null-step",
                                    Void.class,
                                    () -> {
                                        nullStepCalls.incrementAndGet();
                                        return null;
                                    });
                            String s2 =
                                    ctx.step(
                                            "step2",
                                            String.class,
                                            () -> {
                                                if (failStep2.get()) {
                                                    throw new IllegalStateException("transient");
                                                }
                                                return s1 + "+second";
                                            });
                            return new JobResult(s2);
                        });

        App app = Jolt.create().action(action);
        var client = JoltTest.of(app);
        var failed = client.post("/resumable?wait=5").json(new JobInput("item")).expect(200);
        String id = (String) failed.jsonField("id");
        failed.jsonEquals("status", "failed");
        assertEquals(1, step1Calls.get());
        assertEquals(1, nullStepCalls.get());

        failStep2.set(false);
        assertTrue(action.resume(id));

        var done = client.get("/resumable/" + id + "?wait=5").expect(200);
        done.jsonEquals("status", "done").jsonEquals("result.summary", "first:item+second");
        assertEquals(1, step1Calls.get());
        assertEquals(1, nullStepCalls.get());
        assertFalse(action.resume(id));
        assertFalse(action.resume("missing"));
    }

    @Test
    void shutdownInterruptsRunningActionsWithoutMarkingCancelledAndResumePendingRecovers()
            throws Exception {
        ActionStore store = ActionStore.inMemory();
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();

        AsyncAction<Void, String> firstAction =
                AsyncAction.create(
                        "/jobs",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> {
                            attempts.incrementAndGet();
                            entered.countDown();
                            Thread.sleep(Duration.ofSeconds(30));
                            return "done";
                        });

        App app1 = Jolt.create().action(firstAction);
        try (Server server = app1.listen(0)) {
            var res =
                    java.net.http.HttpClient.newHttpClient()
                            .send(
                                    java.net.http.HttpRequest.newBuilder(
                                                    java.net.URI.create(
                                                            "http://127.0.0.1:"
                                                                    + server.port()
                                                                    + "/jobs"))
                                            .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(202, res.statusCode());
            assertTrue(entered.await(5, TimeUnit.SECONDS));
        }

        List<StoredAction> pending = store.findRunning("/jobs");
        assertEquals(1, pending.size());
        String id = pending.get(0).id();

        AsyncAction<Void, String> secondAction =
                AsyncAction.create(
                        "/jobs",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> "recovered-" + attempts.incrementAndGet());
        App app2 = Jolt.create().action(secondAction);
        assertEquals(1, secondAction.resumePending());

        JoltTest.of(app2)
                .get("/jobs/" + id + "?wait=5")
                .expect(200)
                .jsonEquals("status", "done")
                .jsonEquals("result", "recovered-2");
    }

    @Test
    void sharedStoreIsolatesDifferentActionEndpoints() {
        ActionStore store = ActionStore.inMemory();
        AsyncActionOptions opts = AsyncActionOptions.defaults().store(store);
        App app =
                Jolt.create()
                        .action("/alpha", opts, ctx -> Map.of("from", "alpha"))
                        .action("/beta", opts, ctx -> Map.of("from", "beta"));

        var client = JoltTest.of(app);
        String alphaId = (String) client.post("/alpha?wait=5").expect(200).jsonField("id");

        client.get("/alpha/" + alphaId).expect(200).jsonEquals("result.from", "alpha");
        client.get("/beta/" + alphaId).expect(404);
        client.get("/beta/" + alphaId + "/events").expect(404);
        client.delete("/beta/" + alphaId).expect(404);
    }

    @Test
    void deleteOnDoneActionPreservesStatusAndResult() {
        App app = Jolt.create().action("/done-job", ctx -> Map.of("answer", 42));
        var client = JoltTest.of(app);
        String id = (String) client.post("/done-job?wait=5").expect(200).jsonField("id");

        client.delete("/done-job/" + id)
                .expect(200)
                .jsonEquals("id", id)
                .jsonEquals("status", "done");

        client.get("/done-job/" + id)
                .expect(200)
                .jsonEquals("status", "done")
                .jsonEquals("result.answer", 42);
    }

    @Test
    void resumeAfterFailureClearsStaleFailedEventForSseSubscribers() throws Exception {
        AtomicBoolean fail = new AtomicBoolean(true);
        CountDownLatch resumedEntered = new CountDownLatch(1);
        CountDownLatch releaseResumed = new CountDownLatch(1);

        AsyncAction<Void, Map<String, Object>> action =
                AsyncAction.create(
                        "/retry-sse",
                        ctx -> {
                            if (fail.get()) {
                                ctx.progress("first-try", 10);
                                throw new IllegalStateException("fail-once");
                            }
                            resumedEntered.countDown();
                            releaseResumed.await(5, TimeUnit.SECONDS);
                            ctx.progress("retrying", 60);
                            return Map.of("ok", true);
                        });
        App app = Jolt.create().action(action);
        var client = JoltTest.of(app);

        String id =
                (String)
                        client.post("/retry-sse?wait=5")
                                .expect(200)
                                .jsonEquals("status", "failed")
                                .jsonField("id");

        fail.set(false);
        assertTrue(action.resume(id));
        assertTrue(resumedEntered.await(5, TimeUnit.SECONDS));

        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                Thread.sleep(30);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            releaseResumed.countDown();
                        });

        var events = client.get("/retry-sse/" + id + "/events").expect(200).events();
        List<String> names = events.stream().map(JoltTest.Event::name).toList();
        assertEquals(List.of("progress", "done"), names);
        assertTrue(events.get(0).data().contains("\"retrying\""), events.get(0).data());
        assertTrue(events.get(1).data().contains("\"status\":\"done\""), events.get(1).data());
    }

    @Test
    void rapidFailWaitAndImmediateResumeNeverSeesStaleActiveRun() {
        AtomicBoolean shouldFail = new AtomicBoolean(true);
        AtomicInteger runs = new AtomicInteger();

        AsyncAction<Void, Map<String, Object>> action =
                AsyncAction.create(
                        "/stress-resume",
                        ctx -> {
                            int n = runs.incrementAndGet();
                            if (shouldFail.get()) {
                                throw new IllegalStateException("transient-" + n);
                            }
                            return Map.of("run", n);
                        });
        App app = Jolt.create().action(action);
        var client = JoltTest.of(app);

        for (int i = 0; i < 50; i++) {
            shouldFail.set(true);
            var failed = client.post("/stress-resume?wait=5").expect(200);
            failed.jsonEquals("status", "failed");
            String id = (String) failed.jsonField("id");

            shouldFail.set(false);
            assertTrue(action.resume(id), "iteration " + i);

            var done = client.get("/stress-resume/" + id + "?wait=5").expect(200);
            int expectedRun = (i + 1) * 2;
            done.jsonEquals("status", "done").jsonEquals("result.run", expectedRun);
            assertEquals(expectedRun, runs.get());
        }
    }

    @Test
    void waitersAreReleasedOnlyAfterTheRunLeavesActiveRuns() throws Exception {
        AtomicReference<CountDownLatch> gate = new AtomicReference<>();
        AtomicBoolean fail = new AtomicBoolean();
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/ordered",
                        ctx -> {
                            gate.get().await(5, TimeUnit.SECONDS);
                            if (fail.get()) {
                                throw new IllegalStateException("boom");
                            }
                            return "ok";
                        });
        var client = JoltTest.of(Jolt.create().action(action));

        for (String outcome : List.of("done", "failed", "cancelled")) {
            CountDownLatch release = new CountDownLatch(1);
            gate.set(release);
            fail.set(outcome.equals("failed"));
            String id = (String) client.post("/ordered").expect(202).jsonField("id");
            CompletableFuture<Boolean> activeAtRelease =
                    action.activeCompletion(id)
                            .thenApply(finished -> action.activeCompletion(id) != null);
            if (outcome.equals("cancelled")) {
                client.delete("/ordered/" + id).expect(200);
            } else {
                release.countDown();
            }
            assertFalse(activeAtRelease.get(5, TimeUnit.SECONDS), outcome);
            client.get("/ordered/" + id).expect(200).jsonEquals("status", outcome);
        }
    }

    @Test
    void resumeAfterStoreShowsFailedWaitsForTheFinishingRun() throws Exception {
        GatedStore store = new GatedStore();
        AtomicBoolean fail = new AtomicBoolean(true);
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/gated-resume",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> {
                            if (fail.get()) {
                                throw new IllegalStateException("transient");
                            }
                            return "recovered";
                        });
        var client = JoltTest.of(Jolt.create().action(action));
        store.pauseOnFailedSave.set(true);

        String id = (String) client.post("/gated-resume").expect(202).jsonField("id");
        assertTrue(store.paused.await(5, TimeUnit.SECONDS));
        assertEquals("failed", store.find(id).orElseThrow().status());

        fail.set(false);
        AtomicReference<Boolean> resumed = new AtomicReference<>();
        Thread resumer = new Thread(() -> resumed.set(action.resume(id)));
        resumer.start();
        assertTrue(parkedInResume(resumer));
        CompletableFuture<StoredAction> finishing = action.activeCompletion(id);
        assertNotNull(finishing);
        assertFalse(finishing.isDone());
        assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> client.post("/gated-resume?wait=5").expect(200).jsonEquals("status", "done"));

        store.release.countDown();
        resumer.join(Duration.ofSeconds(5));
        assertFalse(resumer.isAlive());

        assertEquals(Boolean.TRUE, resumed.get());
        client.get("/gated-resume/" + id + "?wait=5")
                .expect(200)
                .jsonEquals("status", "done")
                .jsonEquals("result", "recovered");
    }

    @Test
    void deleteRacingCompletionLeavesWaitersToTheFinishingRun() throws Exception {
        GatedStore store = new GatedStore();
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/gated-delete", AsyncActionOptions.defaults().store(store), ctx -> "ok");
        var client = JoltTest.of(Jolt.create().action(action));
        store.pauseOnTerminalSteps.set(true);

        String id = (String) client.post("/gated-delete").expect(202).jsonField("id");
        assertTrue(store.paused.await(5, TimeUnit.SECONDS));
        CompletableFuture<StoredAction> completion = action.activeCompletion(id);
        assertNotNull(completion);

        client.delete("/gated-delete/" + id).expect(200).jsonEquals("status", "done");
        assertFalse(completion.isDone());
        assertNotNull(action.activeCompletion(id));

        store.release.countDown();
        assertEquals("done", completion.get(5, TimeUnit.SECONDS).status());
        assertNull(action.activeCompletion(id));
        List<String> names =
                client.get("/gated-delete/" + id + "/events").expect(200).events().stream()
                        .map(JoltTest.Event::name)
                        .toList();
        assertEquals(List.of("done"), names);
    }

    @Test
    void terminalStoreWriteFailureReleasesWaitersAndKeepsTheActionUsable() {
        GatedStore store = new GatedStore();
        AtomicBoolean fail = new AtomicBoolean();
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/store-down",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> {
                            if (fail.get()) {
                                throw new IllegalStateException("handler");
                            }
                            return "ok";
                        });
        var client = JoltTest.of(Jolt.create().action(action));

        for (boolean handlerFails : new boolean[] {true, false}) {
            store.failTerminalSaves.set(true);
            fail.set(handlerFails);
            String id =
                    assertTimeoutPreemptively(
                            Duration.ofSeconds(5),
                            () ->
                                    (String)
                                            client.post("/store-down?wait=10")
                                                    .expect(202)
                                                    .jsonField("id"));
            assertNull(action.activeCompletion(id));
            assertEquals("running", store.find(id).orElseThrow().status());

            store.failTerminalSaves.set(false);
            fail.set(false);
            assertTimeoutPreemptively(
                    Duration.ofSeconds(5),
                    () ->
                            client.post("/store-down?wait=5")
                                    .expect(200)
                                    .jsonEquals("status", "done"));
            assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(5), () -> action.resume(id)));
            client.get("/store-down/" + id + "?wait=5").expect(200).jsonEquals("status", "done");
        }
    }

    @Test
    void cancelWhoseStoreWriteFailsStillInterruptsAndReleasesTheRun() throws Exception {
        GatedStore store = new GatedStore();
        AtomicBoolean block = new AtomicBoolean(true);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/cancel-down",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> {
                            if (block.get()) {
                                started.countDown();
                                try {
                                    new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    interrupted.countDown();
                                    throw e;
                                }
                            }
                            return "ok";
                        });
        var client = JoltTest.of(Jolt.create().action(action));
        String id = (String) client.post("/cancel-down").expect(202).jsonField("id");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        CompletableFuture<StoredAction> completion = action.activeCompletion(id);

        store.failTerminalSaves.set(true);
        client.delete("/cancel-down/" + id).expect(500);
        assertTrue(interrupted.await(5, TimeUnit.SECONDS));
        assertTrue(completion.isDone());

        store.failTerminalSaves.set(false);
        block.set(false);
        assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(5), () -> action.resume(id)));
        client.get("/cancel-down/" + id + "?wait=5").expect(200).jsonEquals("status", "done");
    }

    @Test
    void deleteThatReadsBeforeTheRunFinishesNeverOverwritesDone() throws Exception {
        GatedStore store = new GatedStore();
        CountDownLatch finish = new CountDownLatch(1);
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/delete-order",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> {
                            finish.await(5, TimeUnit.SECONDS);
                            return "kept";
                        });
        var client = JoltTest.of(Jolt.create().action(action));
        String id = (String) client.post("/delete-order").expect(202).jsonField("id");
        CompletableFuture<StoredAction> completion = action.activeCompletion(id);
        store.pauseOnDeleterFind.set(true);

        AtomicReference<Object> deleted = new AtomicReference<>();
        Thread deleter =
                new Thread(
                        () ->
                                deleted.set(
                                        client.delete("/delete-order/" + id)
                                                .expect(200)
                                                .jsonField("status")),
                        "deleter");
        deleter.start();
        assertTrue(store.paused.await(5, TimeUnit.SECONDS));
        finish.countDown();
        assertEquals("done", completion.get(5, TimeUnit.SECONDS).status());
        store.release.countDown();
        deleter.join(Duration.ofSeconds(5));
        assertFalse(deleter.isAlive());

        assertEquals("done", deleted.get());
        client.get("/delete-order/" + id)
                .expect(200)
                .jsonEquals("status", "done")
                .jsonEquals("result", "kept");
        List<String> names =
                client.get("/delete-order/" + id + "/events").expect(200).events().stream()
                        .map(JoltTest.Event::name)
                        .toList();
        assertEquals(List.of("done"), names);
    }

    @Test
    void failedCancelSaveKeepsResumeFromStartingASecondHandlerWhileTheFirstIsAlive()
            throws Exception {
        GatedStore store = new GatedStore();
        AtomicInteger entries = new AtomicInteger();
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finishFirst = new CountDownLatch(1);
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/stubborn",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> {
                            int n = entries.incrementAndGet();
                            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                            try {
                                if (n == 1) {
                                    started.countDown();
                                    awaitIgnoringInterrupts(finishFirst);
                                }
                                return "run-" + n;
                            } finally {
                                inFlight.decrementAndGet();
                            }
                        });
        var client = JoltTest.of(Jolt.create().action(action));
        String id = (String) client.post("/stubborn").expect(202).jsonField("id");
        assertTrue(started.await(5, TimeUnit.SECONDS));

        store.failTerminalSaves.set(true);
        client.delete("/stubborn/" + id).expect(500);
        store.failTerminalSaves.set(false);

        AtomicReference<Boolean> resumed = new AtomicReference<>();
        Thread resumer = new Thread(() -> resumed.set(action.resume(id)));
        resumer.start();
        assertTrue(parkedInResume(resumer));
        assertEquals(1, entries.get());
        assertTrue(action.activeCompletion(id).isDone());

        finishFirst.countDown();
        resumer.join(Duration.ofSeconds(5));
        assertFalse(resumer.isAlive());
        assertEquals(Boolean.TRUE, resumed.get());
        client.get("/stubborn/" + id + "?wait=5")
                .expect(200)
                .jsonEquals("status", "done")
                .jsonEquals("result", "run-2");
        assertEquals(2, entries.get());
        assertEquals(1, maxInFlight.get());
    }

    @Test
    void deleteLosingToAFinishingRunReportsTheStoredStatus() throws Exception {
        GatedStore store = new GatedStore();
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/lost-race", AsyncActionOptions.defaults().store(store), ctx -> "ok");
        var client = JoltTest.of(Jolt.create().action(action));
        store.pauseBeforeDoneSave.set(true);
        store.failTerminalSaves.set(true);

        String id = (String) client.post("/lost-race").expect(202).jsonField("id");
        assertTrue(store.paused.await(5, TimeUnit.SECONDS));
        client.delete("/lost-race/" + id).expect(200).jsonEquals("status", "running");

        store.release.countDown();
        client.get("/lost-race/" + id + "?wait=5").expect(200).jsonEquals("status", "running");
    }

    @Test
    void retriedDeleteAfterFailedCancelSavePersistsCancelledOnce() throws Exception {
        GatedStore store = new GatedStore();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/retry-delete",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> {
                            started.countDown();
                            awaitIgnoringInterrupts(finish);
                            return "late";
                        });
        var client = JoltTest.of(Jolt.create().action(action));
        String id = (String) client.post("/retry-delete").expect(202).jsonField("id");
        assertTrue(started.await(5, TimeUnit.SECONDS));

        store.failTerminalSaves.set(true);
        client.delete("/retry-delete/" + id).expect(500);
        store.failTerminalSaves.set(false);
        client.delete("/retry-delete/" + id).expect(200).jsonEquals("status", "cancelled");
        assertEquals("cancelled", store.find(id).orElseThrow().status());

        finish.countDown();
        List<String> names =
                client.get("/retry-delete/" + id + "/events").expect(200).events().stream()
                        .map(JoltTest.Event::name)
                        .toList();
        assertEquals(List.of("cancelled"), names);
        client.get("/retry-delete/" + id).expect(200).jsonEquals("status", "cancelled");
        assertFalse(action.resume(id));
    }

    @Test
    void publishFailureAfterSaveIsLoggedApartFromRecordFailure() {
        GatedStore store = new GatedStore();
        store.failStepsOnActionThread.set(true);
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/publish-down", AsyncActionOptions.defaults().store(store), ctx -> "ok");
        var client = JoltTest.of(Jolt.create().action(action));
        try (LogCapture logs = new LogCapture()) {
            String id =
                    (String)
                            client.post("/publish-down?wait=5")
                                    .expect(200)
                                    .jsonEquals("status", "done")
                                    .jsonField("id");
            assertNull(action.activeCompletion(id));
            assertTrue(logs.any("could not publish status done"));
            assertFalse(logs.any("could not record"));
        }
    }

    @Test
    void checkedStoreFailureOnTerminalSaveIsLogged() {
        GatedStore store = new GatedStore();
        store.sneakyTerminalSaves.set(true);
        AsyncAction<Void, String> action =
                AsyncAction.create(
                        "/sneaky", AsyncActionOptions.defaults().store(store), ctx -> "ok");
        var client = JoltTest.of(Jolt.create().action(action));
        try (LogCapture logs = new LogCapture()) {
            String id = (String) client.post("/sneaky?wait=5").expect(202).jsonField("id");
            assertTrue(logs.any("could not record status done: java.io.IOException"));
            assertEquals("running", store.find(id).orElseThrow().status());
        }
    }

    private static final class LogCapture extends Handler implements AutoCloseable {
        private final java.util.logging.Logger jul = java.util.logging.Logger.getLogger("in.jolt");
        private final List<String> messages = new CopyOnWriteArrayList<>();

        LogCapture() {
            jul.addHandler(this);
        }

        boolean any(String fragment) {
            return messages.stream().anyMatch(m -> m != null && m.contains(fragment));
        }

        @Override
        public void publish(LogRecord record) {
            messages.add(record.getMessage());
        }

        @Override
        public void flush() {}

        @Override
        public void close() {
            jul.removeHandler(this);
        }
    }

    private static boolean parkedInResume(Thread t) {
        while (true) {
            Thread.State state = t.getState();
            if (state == Thread.State.TERMINATED) {
                return false;
            }
            if (state == Thread.State.TIMED_WAITING
                    && Arrays.stream(t.getStackTrace())
                            .anyMatch(
                                    f ->
                                            f.getClassName().equals(AsyncAction.class.getName())
                                                    && f.getMethodName().equals("resume"))) {
                return true;
            }
            Thread.onSpinWait();
        }
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        while (true) {
            try {
                latch.await(5, TimeUnit.SECONDS);
                return;
            } catch (InterruptedException ignored) {
                // a step that ignores interrupts, like an uninterruptible blocking call
            }
        }
    }

    private static final class GatedStore implements ActionStore {
        private final ActionStore delegate = ActionStore.inMemory();
        final AtomicBoolean pauseOnFailedSave = new AtomicBoolean();
        final AtomicBoolean pauseOnTerminalSteps = new AtomicBoolean();
        final AtomicBoolean failTerminalSaves = new AtomicBoolean();
        final AtomicBoolean pauseBeforeDoneSave = new AtomicBoolean();
        final AtomicBoolean pauseOnDeleterFind = new AtomicBoolean();
        final AtomicBoolean failStepsOnActionThread = new AtomicBoolean();
        final AtomicBoolean sneakyTerminalSaves = new AtomicBoolean();

        @SuppressWarnings("unchecked")
        private static <T extends Throwable> T sneaky(Throwable t) throws T {
            throw (T) t;
        }

        final CountDownLatch paused = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        private void pause() {
            paused.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void save(StoredAction action) {
            if ("done".equals(action.status()) && pauseBeforeDoneSave.compareAndSet(true, false)) {
                pause();
            }
            if (sneakyTerminalSaves.get() && !"running".equals(action.status())) {
                throw GatedStore.<RuntimeException>sneaky(new IOException("disk"));
            }
            if (failTerminalSaves.get() && !"running".equals(action.status())) {
                throw new IllegalStateException("store unavailable");
            }
            delegate.save(action);
            if ("failed".equals(action.status()) && pauseOnFailedSave.compareAndSet(true, false)) {
                pause();
            }
        }

        @Override
        public List<String> completedSteps(String actionId) {
            if (failStepsOnActionThread.get()
                    && Thread.currentThread().getName().startsWith("jolt-action-")) {
                throw new IllegalStateException("steps unavailable");
            }
            if (Thread.currentThread().getName().startsWith("jolt-action-")
                    && pauseOnTerminalSteps.compareAndSet(true, false)) {
                pause();
            }
            return delegate.completedSteps(actionId);
        }

        @Override
        public Optional<StoredAction> find(String id) {
            Optional<StoredAction> found = delegate.find(id);
            if (Thread.currentThread().getName().equals("deleter")
                    && pauseOnDeleterFind.compareAndSet(true, false)) {
                pause();
            }
            return found;
        }

        @Override
        public Optional<StoredAction> findByIdempotencyKey(
                String actionName, String owner, String key) {
            return delegate.findByIdempotencyKey(actionName, owner, key);
        }

        @Override
        public void saveStep(StoredStep step) {
            delegate.saveStep(step);
        }

        @Override
        public Optional<String> findStep(String actionId, String stepName) {
            return delegate.findStep(actionId, stepName);
        }

        @Override
        public List<StoredAction> findRunning(String actionName) {
            return delegate.findRunning(actionName);
        }

        @Override
        public void prune(long olderThanEpochMs, int maxRetained) {
            delegate.prune(olderThanEpochMs, maxRetained);
        }
    }
}
