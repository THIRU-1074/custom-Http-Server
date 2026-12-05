package in.jolt;

import in.jolt.ActionStore.StoredAction;
import in.jolt.internal.json.BuiltInJsonMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durable, resumable asynchronous HTTP action endpoint with step checkpointing, idempotency,
 * cooperative cancellation, and SSE progress streaming.
 */
public final class AsyncAction<I, O> {

    /** Typed handler taking deserialized request input and an {@link ActionContext}. */
    @FunctionalInterface
    public interface Handler<I, O> {
        O run(I input, ActionContext ctx) throws Exception;
    }

    /** Handler for actions without a request body. */
    @FunctionalInterface
    public interface BodilessHandler<O> {
        O run(ActionContext ctx) throws Exception;
    }

    private record Delivered(long id, Map<String, Object> event) {}

    private static final System.Logger LOG = System.getLogger("in.jolt");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_IDEMPOTENCY_KEY = 128;
    private static final int MAX_WAIT_SECONDS = 30;
    private static final Duration RESUME_WAIT = Duration.ofSeconds(5);
    private static final String STATUS_RUNNING = "running";
    private static final String STATUS_DONE = "done";
    private static final String STATUS_FAILED = "failed";
    private static final String STATUS_CANCELLED = "cancelled";
    private static final String GENERIC_ERROR = "Action failed";

    private final String path;
    private final Class<I> inputType;
    private final AsyncActionOptions options;
    private final Handler<I, O> handler;
    private final Hub<Map<String, Object>> hub;
    private final Map<String, ActionRun> activeRuns = new ConcurrentHashMap<>();
    private final Set<String> publishedTerminal = ConcurrentHashMap.newKeySet();
    private final Object admissionLock = new Object();
    private volatile JsonMapper mapper = new BuiltInJsonMapper();

    private AsyncAction(
            String path, Class<I> inputType, AsyncActionOptions options, Handler<I, O> handler) {
        this.path = normalizePath(path);
        this.inputType = inputType;
        this.options = Objects.requireNonNull(options, "options");
        this.handler = Objects.requireNonNull(handler, "handler");
        int replay = options.replayEvents();
        this.hub = Hub.create(Math.max(64, replay), 10_000, replay);
    }

    public static <I, O> AsyncAction<I, O> create(
            String path, Class<I> inputType, Handler<I, O> handler) {
        return create(path, inputType, AsyncActionOptions.defaults(), handler);
    }

    public static <I, O> AsyncAction<I, O> create(
            String path, Class<I> inputType, AsyncActionOptions options, Handler<I, O> handler) {
        Objects.requireNonNull(inputType, "inputType");
        return new AsyncAction<>(path, inputType, options, handler);
    }

    public static <O> AsyncAction<Void, O> create(String path, BodilessHandler<O> handler) {
        return create(path, AsyncActionOptions.defaults(), handler);
    }

    public static <O> AsyncAction<Void, O> create(
            String path, AsyncActionOptions options, BodilessHandler<O> handler) {
        Objects.requireNonNull(handler, "handler");
        return new AsyncAction<>(path, null, options, (ignored, ctx) -> handler.run(ctx));
    }

    /** Registers the action's GET/DELETE/POST routes and shutdown hook on {@code app}. */
    public App mount(App app) {
        Objects.requireNonNull(app, "app");
        this.mapper = app.config().jsonMapper();
        String prefix = path.equals("/") ? "" : path;
        app.get(prefix + "/:id/events", this::handleEvents);
        app.get(prefix + "/:id", this::handleGet);
        app.delete(prefix + "/:id", this::handleDelete);
        app.route("POST", path, this::handlePost, null, inputType, null);
        app.onStopIfNotListening(this::shutdown);
        return app;
    }

    /**
     * Resumes a stored {@code running} or {@code failed} action from its last saved step
     * checkpoints; returns {@code false} if missing, already running, {@code done}, or {@code
     * cancelled}.
     */
    public boolean resume(String id) {
        Objects.requireNonNull(id, "id");
        long deadline = System.nanoTime() + RESUME_WAIT.toNanos();
        while (true) {
            CompletableFuture<Void> finishing;
            synchronized (admissionLock) {
                ActionRun active = activeRuns.get(id);
                if (active == null) {
                    return resumeInactive(id);
                }
                if (!active.isTerminal()) {
                    return false;
                }
                finishing = active.exited;
            }
            try {
                finishing.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                return false;
            } catch (ExecutionException ignored) {
                // never completed exceptionally
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private boolean resumeInactive(String id) {
        Optional<StoredAction> found = options.store().find(id);
        if (found.isEmpty()) {
            return false;
        }
        StoredAction stored = found.get();
        if (!path.equals(stored.actionName())
                || STATUS_DONE.equals(stored.status())
                || STATUS_CANCELLED.equals(stored.status())) {
            return false;
        }
        I input = null;
        if (inputType != null && stored.inputJson() != null) {
            input = mapper.read(stored.inputJson().getBytes(StandardCharsets.UTF_8), inputType);
        }
        StoredAction running =
                new StoredAction(
                        stored.id(),
                        stored.actionName(),
                        STATUS_RUNNING,
                        stored.percent(),
                        stored.stage(),
                        stored.owner(),
                        stored.idempotencyKey(),
                        stored.inputJson(),
                        null,
                        null,
                        options.clock().millis());
        options.store().save(running);
        publishedTerminal.remove(id);
        hub.clearTopic(id);
        ActionRun run = new ActionRun(running);
        activeRuns.put(id, run);
        try {
            startRun(run, input);
        } catch (RuntimeException | Error e) {
            activeRuns.remove(id, run);
            throw e;
        }
        return true;
    }

    /** Resumes all {@code running} actions for this endpoint that are not active in memory. */
    public int resumePending() {
        int count = 0;
        for (StoredAction pending : options.store().findRunning(path)) {
            if (resume(pending.id())) {
                count++;
            }
        }
        return count;
    }

    private void handlePost(Request req, Response res) throws Exception {
        String owner = resolveOwner(req);
        Integer waitSeconds = parseWait(req.query("wait"));
        String idempotencyKey = req.header("Idempotency-Key");
        if (idempotencyKey != null && !validIdempotencyKey(idempotencyKey)) {
            throw new HttpException(
                    HttpStatus.BAD_REQUEST,
                    "Idempotency-Key must be 1 to 128 printable ASCII characters");
        }
        I input = null;
        String inputJson = null;
        if (inputType != null) {
            input = req.body(inputType);
            inputJson =
                    input == null ? null : new String(mapper.write(input), StandardCharsets.UTF_8);
        }

        long now = options.clock().millis();
        options.store().prune(now - options.ttl().toMillis(), options.maxRetained());

        ActionRun run = null;
        StoredAction replayed = null;
        boolean sseDirect = waitSeconds == null && acceptsSse(req);
        Hub<Map<String, Object>>.Subscription preSub = null;
        BlockingQueue<Delivered> preQueue = null;

        synchronized (admissionLock) {
            if (idempotencyKey != null) {
                Optional<StoredAction> existing =
                        options.store().findByIdempotencyKey(path, owner, idempotencyKey);
                if (existing.isPresent()) {
                    replayed = existing.get();
                }
            }
            if (replayed == null) {
                if (activeRuns.size() >= options.maxRunning()) {
                    res.header("Retry-After", "1")
                            .status(HttpStatus.SERVICE_UNAVAILABLE)
                            .text("Too many running actions");
                    return;
                }
                String id = newId();
                StoredAction initial =
                        new StoredAction(
                                id,
                                path,
                                STATUS_RUNNING,
                                0,
                                null,
                                owner,
                                idempotencyKey,
                                inputJson,
                                null,
                                null,
                                now);
                if (sseDirect) {
                    preQueue = new LinkedBlockingQueue<>();
                    preSub = subscribeToHub(id, null, preQueue);
                }
                try {
                    options.store().save(initial);
                    run = new ActionRun(initial);
                    activeRuns.put(id, run);
                    startRun(run, input);
                } catch (RuntimeException | Error e) {
                    if (run != null) {
                        activeRuns.remove(id, run);
                    }
                    if (preSub != null) {
                        preSub.close();
                    }
                    throw e;
                }
            }
        }

        if (replayed != null) {
            res.header("Location", actionHref(replayed.id()));
            res.header("Idempotency-Replayed", "true");
            if (isTerminal(replayed.status())) {
                res.status(HttpStatus.OK).json(statusPayload(replayed));
            } else {
                res.status(HttpStatus.ACCEPTED).json(acceptedPayload(replayed.id()));
            }
            return;
        }

        if (waitSeconds != null) {
            if (waitSeconds > 0) {
                awaitRun(run, waitSeconds);
            }
            StoredAction latest = options.store().find(run.id).orElse(run.snapshot());
            if (isTerminal(latest.status())) {
                res.header("Location", actionHref(run.id));
                res.status(HttpStatus.OK).json(statusPayload(latest));
                return;
            }
            if (acceptsSse(req)) {
                res.header("Location", actionHref(run.id));
                serveEvents(run.id, req, res);
                return;
            }
        } else if (sseDirect) {
            res.header("Location", actionHref(run.id));
            streamEvents(run.id, res, preSub, preQueue);
            return;
        }

        res.header("Location", actionHref(run.id))
                .status(HttpStatus.ACCEPTED)
                .json(acceptedPayload(run.id));
    }

    private void handleGet(Request req, Response res) {
        String owner = resolveOwner(req);
        Integer waitSeconds = parseWait(req.query("wait"));
        String id = req.param("id");
        StoredAction action = findOwned(id, owner);
        if (STATUS_RUNNING.equals(action.status())) {
            ActionRun run = activeRuns.get(id);
            if (run != null && waitSeconds != null && waitSeconds > 0) {
                awaitRun(run, waitSeconds);
            }
            action = options.store().find(id).orElse(action);
        }
        res.status(HttpStatus.OK).json(statusPayload(action));
    }

    private void handleEvents(Request req, Response res) throws IOException {
        String owner = resolveOwner(req);
        String id = req.param("id");
        findOwned(id, owner);
        serveEvents(id, req, res);
    }

    private void handleDelete(Request req, Response res) {
        String owner = resolveOwner(req);
        String id = req.param("id");
        String status;
        synchronized (admissionLock) {
            ActionRun run = activeRuns.get(id);
            StoredAction fresh = findOwned(id, owner);
            if (run != null) {
                status = run.cancel().status();
            } else if (STATUS_RUNNING.equals(fresh.status())) {
                StoredAction cancelled =
                        new StoredAction(
                                fresh.id(),
                                fresh.actionName(),
                                STATUS_CANCELLED,
                                fresh.percent(),
                                fresh.stage(),
                                fresh.owner(),
                                fresh.idempotencyKey(),
                                fresh.inputJson(),
                                null,
                                null,
                                options.clock().millis());
                options.store().save(cancelled);
                publishTerminal(id, terminalPayload(cancelled));
                status = STATUS_CANCELLED;
            } else {
                status = fresh.status();
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("status", status);
        res.status(HttpStatus.OK).json(body);
    }

    private void serveEvents(String id, Request req, Response res) throws IOException {
        BlockingQueue<Delivered> queue = new LinkedBlockingQueue<>();
        String afterId = req.lastEventId() != null ? req.lastEventId() : "0";
        Hub<Map<String, Object>>.Subscription sub = subscribeToHub(id, afterId, queue);
        streamEvents(id, res, sub, queue);
    }

    private Hub<Map<String, Object>>.Subscription subscribeToHub(
            String id, String lastEventId, BlockingQueue<Delivered> queue) {
        return hub.subscribe(id, lastEventId, (evId, ev) -> queue.add(new Delivered(evId, ev)));
    }

    private void streamEvents(
            String id,
            Response res,
            Hub<Map<String, Object>>.Subscription sub,
            BlockingQueue<Delivered> queue)
            throws IOException {
        EventStream sse = null;
        try {
            sse = res.sse();
            StoredAction initial = options.store().find(id).orElse(null);
            if (initial != null
                    && isTerminal(initial.status())
                    && (options.replayEvents() == 0 || !publishedTerminal.contains(id))) {
                writeTerminalDirect(sse, initial);
                return;
            }
            while (true) {
                ActionRun run = activeRuns.get(id);
                boolean expectingTerminalDrain = false;
                if (run == null || run.future.isDone()) {
                    StoredAction check = options.store().find(id).orElse(null);
                    if (check != null && isTerminal(check.status())) {
                        expectingTerminalDrain = true;
                    }
                }
                long timeoutMs = expectingTerminalDrain ? 50L : 15_000L;
                Delivered d = queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
                if (d == null) {
                    StoredAction latest = options.store().find(id).orElse(null);
                    if (latest != null && isTerminal(latest.status())) {
                        writeTerminalDirect(sse, latest);
                        return;
                    }
                    sse.comment("");
                    continue;
                }
                String type = String.valueOf(d.event().get("type"));
                String json = new String(mapper.write(d.event()), StandardCharsets.UTF_8);
                sse.event(Long.toString(d.id()), type, json);
                if (isTerminal(type)) {
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            sub.close();
            if (sse != null) {
                try {
                    sse.close();
                } catch (IOException ignored) {
                    // stream already closed
                }
            }
        }
    }

    private void writeTerminalDirect(EventStream sse, StoredAction action) throws IOException {
        String json = new String(mapper.write(terminalPayload(action)), StandardCharsets.UTF_8);
        sse.event(null, action.status(), json);
    }

    private void startRun(ActionRun run, I input) {
        ActionContext ctx =
                new ActionContext(
                        run.id,
                        run.owner,
                        options.store(),
                        hub,
                        mapper,
                        run.cancelled,
                        run::tryProgress);
        Thread thread =
                Thread.ofVirtual()
                        .name("jolt-action-" + run.id)
                        .unstarted(
                                () -> {
                                    try {
                                        O output = handler.run(input, ctx);
                                        run.finishSuccess(output);
                                    } catch (Throwable t) {
                                        run.finishFailure(t);
                                    } finally {
                                        run.exit();
                                    }
                                });
        run.setThread(thread);
        thread.start();
    }

    CompletableFuture<StoredAction> activeCompletion(String id) {
        ActionRun run = activeRuns.get(id);
        return run == null ? null : run.future;
    }

    private void shutdown() {
        for (ActionRun run : activeRuns.values()) {
            run.interruptForShutdown();
        }
    }

    private void awaitRun(ActionRun run, int waitSeconds) {
        try {
            run.future.get(waitSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException | ExecutionException ignored) {
            // caller re-reads store state
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String resolveOwner(Request req) {
        if (options.owner() == null) {
            return null;
        }
        String owner = options.owner().apply(req);
        if (owner == null) {
            throw new HttpException(HttpStatus.UNAUTHORIZED, "Unauthorized");
        }
        return owner;
    }

    private StoredAction findOwned(String id, String owner) {
        StoredAction action =
                options.store()
                        .find(id)
                        .orElseThrow(
                                () -> new HttpException(HttpStatus.NOT_FOUND, "Action not found"));
        if (!path.equals(action.actionName())
                || (options.owner() != null && !Objects.equals(owner, action.owner()))) {
            throw new HttpException(HttpStatus.NOT_FOUND, "Action not found");
        }
        return action;
    }

    private void publishTerminal(String id, Map<String, Object> payload) {
        if (publishedTerminal.size() > Math.max(1024, options.maxRetained() * 2)) {
            publishedTerminal.clear();
        }
        publishedTerminal.add(id);
        hub.publish(id, payload);
    }

    private String actionHref(String id) {
        return (path.equals("/") ? "" : path) + "/" + id;
    }

    private Map<String, Object> acceptedPayload(String id) {
        String href = actionHref(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("status", STATUS_RUNNING);
        m.put("href", href);
        m.put("eventsHref", href + "/events");
        return m;
    }

    private Map<String, Object> statusPayload(StoredAction a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.id());
        m.put("status", a.status());
        m.put("percent", a.percent());
        m.put("stage", a.stage());
        m.put("steps", options.store().completedSteps(a.id()));
        m.put("result", decodeResult(a.resultJson()));
        m.put("error", a.error());
        return m;
    }

    private Map<String, Object> terminalPayload(StoredAction a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", a.status());
        m.put("id", a.id());
        m.put("status", a.status());
        if (STATUS_DONE.equals(a.status())) {
            m.put("percent", a.percent());
            m.put("steps", options.store().completedSteps(a.id()));
            m.put("result", decodeResult(a.resultJson()));
        } else if (STATUS_FAILED.equals(a.status())) {
            m.put("error", a.error());
        }
        return Collections.unmodifiableMap(m);
    }

    private Object decodeResult(String resultJson) {
        if (resultJson == null) {
            return null;
        }
        return mapper.read(resultJson.getBytes(StandardCharsets.UTF_8), Object.class);
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path must not be blank");
        }
        String p = path.strip();
        if (!p.startsWith("/")) {
            throw new IllegalArgumentException("path must start with '/': " + path);
        }
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static Integer parseWait(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            int sec = Integer.parseInt(raw.strip());
            if (sec < 0 || sec > MAX_WAIT_SECONDS) {
                throw new HttpException(
                        HttpStatus.BAD_REQUEST, "wait must be between 0 and " + MAX_WAIT_SECONDS);
            }
            return sec;
        } catch (NumberFormatException e) {
            throw new HttpException(
                    HttpStatus.BAD_REQUEST, "wait must be between 0 and " + MAX_WAIT_SECONDS);
        }
    }

    private static boolean validIdempotencyKey(String key) {
        int n = key.length();
        if (n < 1 || n > MAX_IDEMPOTENCY_KEY) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            char c = key.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    private static boolean acceptsSse(Request req) {
        String accept = req.header("Accept");
        return accept != null && accept.toLowerCase(Locale.ROOT).contains("text/event-stream");
    }

    private static boolean isTerminal(String status) {
        return STATUS_DONE.equals(status)
                || STATUS_FAILED.equals(status)
                || STATUS_CANCELLED.equals(status);
    }

    private static String newId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private final class ActionRun {
        private final String id;
        private final String owner;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean shuttingDown = new AtomicBoolean();
        private final CompletableFuture<StoredAction> future = new CompletableFuture<>();
        private final CompletableFuture<Void> exited = new CompletableFuture<>();
        private final Object lock = new Object();
        private StoredAction current;
        private Thread thread;
        private volatile boolean terminal;
        private boolean cancelUnsaved;

        private ActionRun(StoredAction initial) {
            this.id = initial.id();
            this.owner = initial.owner();
            this.current = initial;
        }

        private void setThread(Thread thread) {
            boolean interrupt;
            synchronized (lock) {
                this.thread = thread;
                interrupt = cancelled.get() || shuttingDown.get();
            }
            if (interrupt) {
                thread.interrupt();
            }
        }

        private boolean isTerminal() {
            return terminal;
        }

        private StoredAction snapshot() {
            synchronized (lock) {
                return current;
            }
        }

        private boolean tryProgress(String stage, int percent) {
            synchronized (lock) {
                if (terminal || cancelled.get() || shuttingDown.get()) {
                    return false;
                }
                Optional<StoredAction> stored = options.store().find(id);
                if (stored.isPresent() && !STATUS_RUNNING.equals(stored.get().status())) {
                    return false;
                }
                current =
                        new StoredAction(
                                id,
                                current.actionName(),
                                STATUS_RUNNING,
                                percent,
                                stage,
                                owner,
                                current.idempotencyKey(),
                                current.inputJson(),
                                null,
                                null,
                                options.clock().millis());
                options.store().save(current);
                return true;
            }
        }

        private void finishSuccess(O output) {
            String resultJson =
                    output == null
                            ? null
                            : new String(mapper.write(output), StandardCharsets.UTF_8);
            StoredAction finished;
            synchronized (lock) {
                if (terminal || cancelled.get()) {
                    return;
                }
                terminal = true;
                current =
                        new StoredAction(
                                id,
                                current.actionName(),
                                STATUS_DONE,
                                100,
                                current.stage(),
                                owner,
                                current.idempotencyKey(),
                                current.inputJson(),
                                resultJson,
                                null,
                                options.clock().millis());
                finished = current;
            }
            record(finished, true);
        }

        private void finishFailure(Throwable t) {
            boolean isCancel = cancelled.get();
            boolean isShutdown = shuttingDown.get() && !isCancel;
            StoredAction finished;
            synchronized (lock) {
                if (terminal) {
                    return;
                }
                if (isShutdown) {
                    finished = current;
                } else {
                    terminal = true;
                    if (isCancel) {
                        current =
                                new StoredAction(
                                        id,
                                        current.actionName(),
                                        STATUS_CANCELLED,
                                        current.percent(),
                                        current.stage(),
                                        owner,
                                        current.idempotencyKey(),
                                        current.inputJson(),
                                        null,
                                        null,
                                        options.clock().millis());
                    } else {
                        LOG.log(
                                System.Logger.Level.WARNING,
                                "AsyncAction "
                                        + current.actionName()
                                        + " ("
                                        + id
                                        + ") failed: "
                                        + t.getClass().getName());
                        current =
                                new StoredAction(
                                        id,
                                        current.actionName(),
                                        STATUS_FAILED,
                                        current.percent(),
                                        current.stage(),
                                        owner,
                                        current.idempotencyKey(),
                                        current.inputJson(),
                                        null,
                                        GENERIC_ERROR,
                                        options.clock().millis());
                    }
                    finished = current;
                }
            }
            if (isShutdown) {
                activeRuns.remove(id, this);
                future.complete(finished);
                return;
            }
            record(finished, true);
        }

        private StoredAction cancel() {
            Thread toInterrupt = null;
            StoredAction finished = null;
            synchronized (lock) {
                cancelled.set(true);
                if (!terminal) {
                    terminal = true;
                    current =
                            new StoredAction(
                                    id,
                                    current.actionName(),
                                    STATUS_CANCELLED,
                                    current.percent(),
                                    current.stage(),
                                    owner,
                                    current.idempotencyKey(),
                                    current.inputJson(),
                                    null,
                                    null,
                                    options.clock().millis());
                    toInterrupt = thread;
                    finished = current;
                    cancelUnsaved = true;
                } else if (cancelUnsaved) {
                    finished = current;
                }
            }
            if (finished == null) {
                return options.store().find(id).orElseGet(this::snapshot);
            }
            if (toInterrupt != null) {
                toInterrupt.interrupt();
            }
            record(finished, false);
            synchronized (lock) {
                cancelUnsaved = false;
            }
            return finished;
        }

        private void record(StoredAction finished, boolean handlerReturned) {
            boolean saved = false;
            try {
                options.store().save(finished);
                saved = true;
                publishLogged(finished);
            } catch (Exception e) {
                if (!handlerReturned) {
                    throw e;
                }
                logTerminalFailure("record", finished, e);
            } finally {
                if (saved || handlerReturned) {
                    activeRuns.remove(id, this);
                }
                future.complete(finished);
            }
        }

        private void publishLogged(StoredAction finished) {
            try {
                publishTerminal(id, terminalPayload(finished));
            } catch (Exception e) {
                logTerminalFailure("publish", finished, e);
            }
        }

        private void logTerminalFailure(String what, StoredAction finished, Exception e) {
            LOG.log(
                    System.Logger.Level.WARNING,
                    "AsyncAction "
                            + finished.actionName()
                            + " ("
                            + id
                            + ") could not "
                            + what
                            + " status "
                            + finished.status()
                            + ": "
                            + e.getClass().getName());
        }

        private void exit() {
            activeRuns.remove(id, this);
            exited.complete(null);
        }

        private void interruptForShutdown() {
            Thread toInterrupt;
            synchronized (lock) {
                shuttingDown.set(true);
                toInterrupt = thread;
            }
            if (toInterrupt != null) {
                toInterrupt.interrupt();
            }
        }
    }
}
