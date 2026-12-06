package in.jolt.dev;

import in.jolt.App;
import in.jolt.Contracts;
import in.jolt.DevClock;
import in.jolt.FlightRecorder;
import in.jolt.HttpException;
import in.jolt.HttpStatus;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.JsonMapper;
import in.jolt.Middleware;
import in.jolt.Reply;
import in.jolt.Request;
import in.jolt.RequestId;
import in.jolt.RequestTrace;
import in.jolt.Response;
import in.jolt.RouteSpec;
import in.jolt.Server;
import in.jolt.internal.http.Replies;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Persistent loopback-only dev proxy that compiles and hot-swaps a Jolt {@link App} in-JVM on
 * reload requests or source/resource edits, keeping the last valid app live on errors.
 */
public final class HotSwapServer implements AutoCloseable {

    private static final String DEV_PREFIX = "/_jolt/dev/";
    private static final String STATUS_PATH = "/_jolt/dev/status";
    private static final String RELOAD_PATH = "/_jolt/dev/reload";
    private static final String TRACES_PATH = "/_jolt/dev/traces";
    private static final String MCP_PATH = "/_jolt/dev/mcp";
    private static final String STATE_PATH = "/_jolt/dev/state";
    private static final String CLOCK_PATH = "/_jolt/dev/clock";
    private static final String TASKS_PATH = "/_jolt/dev/tasks";
    private static final String FAULTS_PATH = "/_jolt/dev/faults";
    private static final int MAX_ERROR_TEXT = 200;
    private static final Duration MAX_CLOCK_OFFSET = Duration.ofDays(365_250);
    private static final Object CLOCK_LOCK = new Object();
    private static final String MCP_PROTOCOL_VERSION = "2025-06-18";
    private static final String STATUS_OK = "OK";
    private static final String STATUS_COMPILE_ERROR = "COMPILE_ERROR";
    private static final String STATUS_LOAD_ERROR = "LOAD_ERROR";
    private static final String MODE_FULL = "FULL";
    private static final String MODE_INCREMENTAL = "INCREMENTAL";
    private static final Pattern TYPE_DECL =
            Pattern.compile("\\b(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)");
    private static final int DEFAULT_TRACE_LIMIT = 50;
    private static final int RECENT_FAILURE_LIMIT = 5;
    private static final System.Logger LOG = System.getLogger(HotSwapServer.class.getName());
    private static final JsonMapper JSON = JoltConfig.defaults().jsonMapper();

    private final HotSwapOptions options;
    private final JavaCompiler compiler;
    private final Path workRoot;
    private final Path classesCacheDir;
    private final WatchService watcher;
    private final Set<WatchKey> resourceWatchKeys = ConcurrentHashMap.newKeySet();
    private final FlightRecorder recorder;
    private final DevFaults faults;
    private final DevCapture capture;
    private DevState state;
    private final Server server;
    private final Thread loop;
    private final Object closeLock = new Object();
    private final AtomicReference<LoadedApp> activeApp = new AtomicReference<>();
    private final AtomicInteger generation = new AtomicInteger();
    private final AtomicInteger dirSeq = new AtomicInteger();

    private Map<Path, String> compiledHashes = Map.of();
    private Map<Path, String> compiledResourceHashes = Map.of();
    private volatile HotSwapStatus currentStatus =
            new HotSwapStatus(
                    0, STATUS_COMPILE_ERROR, 0L, "Not compiled yet", List.of(), List.of(), "");
    private volatile boolean closed;
    private volatile boolean discoveryFileWritten;

    private HotSwapServer(HotSwapOptions options) {
        this.options = Objects.requireNonNull(options, "options");
        this.compiler = ToolProvider.getSystemJavaCompiler();
        if (this.compiler == null) {
            throw new IllegalStateException("No system Java compiler available (JDK required)");
        }
        this.recorder = FlightRecorder.bounded(options.traceCapacity()).includeErrorMessages(true);
        this.faults = options.faultsEnabled() ? new DevFaults() : null;
        this.capture =
                options.captureCapacity() > 0 ? new DevCapture(options.captureCapacity()) : null;
        try {
            this.workRoot = Files.createTempDirectory("jolt-hotswap-");
            this.classesCacheDir = this.workRoot.resolve("classes-cache");
        } catch (IOException e) {
            throw new IllegalStateException("Cannot initialize hot-swap workspace", e);
        }
        try {
            this.watcher = FileSystems.getDefault().newWatchService();
        } catch (IOException e) {
            deleteTreeQuietly(this.workRoot);
            throw new IllegalStateException("Cannot initialize hot-swap watcher", e);
        }
        try {
            if (options.stateDatabase() != null) {
                this.state = new DevState(options.stateDatabase(), workRoot.resolve("state"));
            }
            App proxy = buildProxyApp();
            this.server = proxy.listen(options.port());
            reload();
            if (Files.isDirectory(options.sourceDir())) {
                registerTree(options.sourceDir(), false);
            } else {
                LOG.log(
                        System.Logger.Level.WARNING,
                        "not watching missing source directory {0}",
                        options.sourceDir());
            }
            if (options.resourceDir() != null) {
                if (Files.isDirectory(options.resourceDir())) {
                    registerTree(options.resourceDir(), true);
                } else {
                    LOG.log(
                            System.Logger.Level.WARNING,
                            "not watching missing resource directory {0}",
                            options.resourceDir());
                }
            }
            this.loop =
                    Thread.ofPlatform().name("jolt-dev-hotswap-watch").daemon().start(this::watch);
        } catch (IOException | RuntimeException e) {
            close();
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Cannot start HotSwapServer", e);
        }
    }

    /** Starts an in-JVM hot-swap server for {@code options}. */
    public static HotSwapServer start(HotSwapOptions options) {
        return new HotSwapServer(options);
    }

    /** Returns the bound loopback port. */
    public int port() {
        return server.port();
    }

    /** Returns the latest compilation, load, route, and failure status. */
    public HotSwapStatus status() {
        HotSwapStatus cur = currentStatus;
        return new HotSwapStatus(
                cur.generation(),
                cur.status(),
                cur.compileMs(),
                cur.lastError(),
                cur.diagnostics(),
                cur.routes(),
                cur.appLlmsTxt(),
                cur.changedFiles(),
                cur.compileMode(),
                cur.contractsUpdated(),
                recorder.serverErrors(RECENT_FAILURE_LIMIT));
    }

    /** Recompiles {@code sourceDir} and atomically swaps the active {@link App} on success. */
    public synchronized HotSwapStatus reload() {
        return reload(true);
    }

    private synchronized HotSwapStatus reload(boolean force) {
        if (closed) {
            return status();
        }
        long t0 = System.nanoTime();
        Path sourceRoot = options.sourceDir().toAbsolutePath().normalize();
        List<Path> javaFiles;
        try {
            javaFiles = collectJavaFiles(sourceRoot);
        } catch (IOException e) {
            return recordFailure(STATUS_COMPILE_ERROR, elapsedMs(t0), e.getMessage(), List.of());
        }
        if (javaFiles.isEmpty()) {
            String msg =
                    Files.isDirectory(sourceRoot)
                            ? "No .java files found in " + options.sourceDir()
                            : "Source directory does not exist: " + options.sourceDir();
            return recordFailure(STATUS_COMPILE_ERROR, elapsedMs(t0), msg, List.of());
        }

        Map<Path, String> currentHashes;
        Map<Path, String> currentResourceHashes;
        try {
            currentHashes = hashFiles(javaFiles);
            currentResourceHashes = collectAndHashResources(options.resourceDir());
        } catch (IOException e) {
            return recordFailure(STATUS_COMPILE_ERROR, elapsedMs(t0), e.getMessage(), List.of());
        }
        if (!force
                && STATUS_OK.equals(currentStatus.status())
                && activeApp.get() != null
                && currentHashes.equals(compiledHashes)
                && currentResourceHashes.equals(compiledResourceHashes)) {
            return status();
        }

        List<Path> changedPaths = new ArrayList<>();
        List<String> changedFiles = new ArrayList<>();
        for (Map.Entry<Path, String> entry : currentHashes.entrySet()) {
            Path file = entry.getKey();
            if (!entry.getValue().equals(compiledHashes.get(file))) {
                changedPaths.add(file);
                changedFiles.add(sourceRel(sourceRoot, file));
            }
        }
        Collections.sort(changedFiles);

        String cp;
        try {
            cp = resolveClasspath();
        } catch (RuntimeException e) {
            return recordFailure(STATUS_COMPILE_ERROR, elapsedMs(t0), rootMessage(e), List.of());
        }

        Path outDir = workRoot.resolve("gen-" + dirSeq.incrementAndGet());
        try {
            Files.createDirectories(outDir);
        } catch (IOException e) {
            return recordFailure(STATUS_COMPILE_ERROR, elapsedMs(t0), e.getMessage(), List.of());
        }

        boolean incrementalEligible =
                !compiledHashes.isEmpty()
                        && currentHashes.keySet().containsAll(compiledHashes.keySet())
                        && Files.isDirectory(classesCacheDir);
        List<Path> compileSet = changedPaths;
        if (incrementalEligible && !changedPaths.isEmpty()) {
            try {
                compileSet = withDependents(javaFiles, changedPaths);
            } catch (IOException e) {
                deleteTreeQuietly(outDir);
                return recordFailure(
                        STATUS_COMPILE_ERROR, elapsedMs(t0), e.getMessage(), List.of());
            }
        }

        DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        boolean compiled;
        String compileMode;
        if (incrementalEligible && changedPaths.isEmpty()) {
            try {
                copyTree(classesCacheDir, outDir);
            } catch (IOException | RuntimeException e) {
                deleteTreeQuietly(outDir);
                return recordFailure(
                        STATUS_COMPILE_ERROR, elapsedMs(t0), rootMessage(e), List.of());
            }
            compiled = true;
            compileMode = MODE_INCREMENTAL;
        } else if (incrementalEligible && compileSet.size() < javaFiles.size()) {
            try {
                copyTree(classesCacheDir, outDir);
                String incCp = cp.isBlank() ? outDir.toString() : outDir + File.pathSeparator + cp;
                compiled = compileUnits(compileSet, outDir, incCp, collector);
                if (compiled) {
                    compileMode = MODE_INCREMENTAL;
                } else {
                    deleteTreeQuietly(outDir);
                    Files.createDirectories(outDir);
                    collector = new DiagnosticCollector<>();
                    compiled = compileUnits(javaFiles, outDir, cp, collector);
                    compileMode = MODE_FULL;
                }
            } catch (IOException | RuntimeException e) {
                deleteTreeQuietly(outDir);
                return recordFailure(
                        STATUS_COMPILE_ERROR, elapsedMs(t0), rootMessage(e), List.of());
            }
        } else {
            try {
                compiled = compileUnits(javaFiles, outDir, cp, collector);
                compileMode = MODE_FULL;
            } catch (IOException | RuntimeException e) {
                deleteTreeQuietly(outDir);
                return recordFailure(
                        STATUS_COMPILE_ERROR, elapsedMs(t0), rootMessage(e), List.of());
            }
        }

        long compileMs = elapsedMs(t0);
        if (closed) {
            deleteTreeQuietly(outDir);
            return status();
        }

        List<DevDiagnostic> diagnostics = toDiagnostics(collector.getDiagnostics());
        if (!compiled) {
            deleteTreeQuietly(outDir);
            return recordFailure(
                    STATUS_COMPILE_ERROR, compileMs, firstError(diagnostics), diagnostics);
        }

        ReloadClassLoader nextLoader = null;
        HotSwapTarget target = null;
        AutoCloseable lifecycle = null;
        String llms;
        boolean contractsUpdated = false;
        try {
            URL[] extraUrls = toClasspathUrls(cp);
            nextLoader =
                    new ReloadClassLoader(
                            outDir,
                            options.resourceDir(),
                            extraUrls,
                            HotSwapServer.class.getClassLoader());
            Class<?> factory = nextLoader.loadClass(options.factoryClass());
            target = instantiateTarget(factory);
            App nextApp = target.app();
            llms = Contracts.llmsTxt(nextApp);
            if (closed) {
                closeTargetQuietly(target.resource(), "target resource");
                closeLoader(nextLoader);
                deleteTreeQuietly(outDir);
                return status();
            }
            if (options.tsClientOut() != null || options.llmsTxtOut() != null) {
                contractsUpdated =
                        Contracts.write(nextApp, options.tsClientOut(), options.llmsTxtOut());
            }
            lifecycle = nextApp.startLifecycle();
            if (closed) {
                closeTargetQuietly(lifecycle, "lifecycle");
                closeTargetQuietly(target.resource(), "target resource");
                closeLoader(nextLoader);
                deleteTreeQuietly(outDir);
                return status();
            }
            if (!changedPaths.isEmpty() || !Files.isDirectory(classesCacheDir)) {
                syncDirectory(outDir, classesCacheDir);
            }
            compiledHashes = currentHashes;
            compiledResourceHashes = currentResourceHashes;
        } catch (Throwable t) {
            closeTargetQuietly(lifecycle, "lifecycle");
            if (target != null) {
                closeTargetQuietly(target.resource(), "target resource");
            }
            closeLoader(nextLoader);
            deleteTreeQuietly(outDir);
            return recordFailure(STATUS_LOAD_ERROR, compileMs, rootMessage(t), diagnostics);
        }

        int nextGen = generation.incrementAndGet();
        App nextApp = target.app();
        LoadedApp nextLoaded =
                new LoadedApp(nextApp, nextLoader, outDir, lifecycle, target.resource());
        LoadedApp prevLoaded = activeApp.getAndSet(nextLoaded);
        if (prevLoaded != null) {
            prevLoaded.retire();
        }

        HotSwapStatus nextStatus =
                new HotSwapStatus(
                        nextGen,
                        STATUS_OK,
                        compileMs,
                        null,
                        diagnostics,
                        nextApp.routes(),
                        llms,
                        changedFiles,
                        compileMode,
                        contractsUpdated,
                        recorder.serverErrors(RECENT_FAILURE_LIMIT));
        currentStatus = nextStatus;
        writeDiscoveryIfConfigured(nextStatus);
        return nextStatus;
    }

    @Override
    public void close() {
        synchronized (closeLock) {
            if (closed) {
                return;
            }
            closed = true;
            if (loop != null) {
                loop.interrupt();
            }
            closeQuietly(watcher);
            if (loop != null) {
                try {
                    loop.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (server != null) {
                server.close();
            }
            synchronized (this) {
                LoadedApp prev = activeApp.getAndSet(null);
                if (prev != null) {
                    prev.retire();
                }
                if (discoveryFileWritten) {
                    deleteQuietly(options.discoveryFile());
                }
                if (state != null) {
                    state.close();
                }
                deleteTreeQuietly(workRoot);
            }
        }
    }

    private App buildProxyApp() {
        App proxy = Jolt.create(JoltConfig.defaults().problemJson(true));
        Middleware recording =
                capture == null
                        ? recorder.middleware()
                        : RequestId.middleware().then(recorder.middleware());
        proxy.use(
                (req, res, next) -> {
                    String path = req.path();
                    if (path.startsWith(DEV_PREFIX)) {
                        validateLoopbackOrigin(req.header("Origin"));
                        validateLoopbackHost(req.header("Host"));
                        next.run();
                        return;
                    }
                    LoadedApp loaded = acquireActiveApp();
                    if (loaded == null) {
                        res.status(503).json(status());
                        return;
                    }
                    try {
                        recording.handle(req, res, () -> dispatchProxied(loaded.app, req, res));
                    } catch (Throwable t) {
                        if (res.isStreaming()) {
                            rethrow(t);
                        }
                        Response errorRes = mapFailure(loaded.app, res, req, t);
                        applyResponse(res, errorRes);
                    } finally {
                        loaded.release();
                        recordExchange(req, res);
                    }
                });
        proxy.get(STATUS_PATH, (req, res) -> res.json(status()));
        proxy.post(RELOAD_PATH, (req, res) -> res.json(reload()));
        proxy.get(TRACES_PATH, this::handleTraces);
        if (options.mcpEnabled()) {
            proxy.post(MCP_PATH, this::handleMcp);
        }
        if (state != null) {
            proxy.get(STATE_PATH, (req, res) -> res.json(stateCall(() -> state.list())));
            proxy.post(
                    STATE_PATH + "/snapshot",
                    (req, res) -> res.json(stateCall(() -> state.snapshot(req.query("name")))));
            proxy.get(
                    STATE_PATH + "/diff",
                    (req, res) -> res.json(stateCall(() -> state.diff(req.query("since")))));
            proxy.post(
                    STATE_PATH + "/restore",
                    (req, res) -> res.json(stateCall(() -> state.restore(req.query("name")))));
        }
        if (options.clockEnabled()) {
            proxy.get(CLOCK_PATH, (req, res) -> res.json(clockState()));
            proxy.post(CLOCK_PATH, this::handleClock);
        }
        if (options.tasksEnabled()) {
            proxy.get(TASKS_PATH, this::handleTasks);
            proxy.post(TASKS_PATH + "/:name/run", this::handleRunTask);
        }
        if (faults != null) {
            proxy.post(
                    FAULTS_PATH,
                    (req, res) -> res.status(HttpStatus.CREATED).json(faults.add(readObject(req))));
            proxy.get(FAULTS_PATH, (req, res) -> res.json(Map.of("faults", faults.list())));
            proxy.delete(FAULTS_PATH, (req, res) -> res.json(Map.of("cleared", faults.clear())));
            proxy.delete(FAULTS_PATH + "/:id", this::handleDeleteFault);
        }
        if (capture != null) {
            proxy.get(TRACES_PATH + "/:id/test", this::handleTraceTest);
        }
        return proxy;
    }

    private void dispatchProxied(App app, Request req, Response res) throws Exception {
        DevFaults.Fault fault = faults == null ? null : faults.claim(req.method(), req.path());
        if (fault != null) {
            if (fault.latencyMs() > 0) {
                try {
                    Thread.sleep(fault.latencyMs());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (fault.status() != null) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("error", "Injected fault");
                body.put("faultId", fault.id());
                res.status(fault.status()).json(body);
                return;
            }
        }
        app.dispatch(req, res);
    }

    private void recordExchange(Request req, Response res) {
        if (capture == null) {
            return;
        }
        try {
            capture.record(req, res);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Failed to capture exchange", e);
        }
    }

    private static <T> T stateCall(Supplier<T> op) {
        try {
            return op.get();
        } catch (HttpException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Dev state operation failed", e);
            throw new HttpException(
                    HttpStatus.INTERNAL_SERVER_ERROR, cleanText(rootMessage(e), MAX_ERROR_TEXT));
        }
    }

    private static Map<String, Object> clockState() {
        DevClock clock = Dev.clock();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("now", clock.instant().toString());
        out.put("offsetMs", clock.offset().toMillis());
        return out;
    }

    private void handleClock(Request req, Response res) {
        Map<?, ?> body = readObject(req);
        if (body.size() != 1) {
            throw badRequest("Body must contain exactly one of advance, set or reset");
        }
        DevClock clock = Dev.clock();
        Object key = body.keySet().iterator().next();
        Object value = body.get(key);
        try {
            switch (String.valueOf(key)) {
                case "advance" -> {
                    if (!(value instanceof String text)) {
                        throw badRequest("advance must be an ISO-8601 duration such as PT15M");
                    }
                    Duration amount = Duration.parse(text);
                    synchronized (CLOCK_LOCK) {
                        requireClockOffset(clock.offset().plus(amount));
                        clock.advance(amount);
                    }
                }
                case "set" -> {
                    if (!(value instanceof String text)) {
                        throw badRequest(
                                "set must be an ISO-8601 instant such as 2026-01-01T00:00:00Z");
                    }
                    Instant target = Instant.parse(text);
                    synchronized (CLOCK_LOCK) {
                        requireClockOffset(Duration.between(Instant.now(), target));
                        clock.set(target);
                    }
                }
                case "reset" -> {
                    if (!Boolean.TRUE.equals(value)) {
                        throw badRequest("reset must be true");
                    }
                    clock.reset();
                }
                default ->
                        throw badRequest(
                                "Unknown clock field "
                                        + cleanText(String.valueOf(key), 64)
                                        + "; use advance, set or reset");
            }
        } catch (DateTimeException | ArithmeticException e) {
            throw badRequest("Invalid clock value: " + cleanText(e.getMessage(), MAX_ERROR_TEXT));
        }
        res.json(clockState());
    }

    private static void requireClockOffset(Duration offset) {
        if (offset.abs().compareTo(MAX_CLOCK_OFFSET) > 0) {
            throw badRequest("Clock offset must stay within 1000 years");
        }
    }

    private void handleTasks(Request req, Response res) {
        LoadedApp loaded = requireActiveApp();
        try {
            res.json(Map.of("tasks", loaded.app.taskNames()));
        } finally {
            loaded.release();
        }
    }

    private void handleRunTask(Request req, Response res) {
        String name = req.param("name");
        LoadedApp loaded = requireActiveApp();
        try {
            if (!loaded.app.taskNames().contains(name)) {
                throw new HttpException(
                        HttpStatus.NOT_FOUND, "Unknown task: " + cleanText(name, 64));
            }
            long t0 = System.nanoTime();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("name", name);
            try {
                loaded.app.runTask(name);
            } catch (IllegalStateException e) {
                String running = "Task " + name + " is already running";
                if (running.equals(e.getMessage())) {
                    throw new HttpException(HttpStatus.CONFLICT, running);
                }
                taskFailed(res, out, e);
                return;
            } catch (RuntimeException | Error e) {
                taskFailed(res, out, e);
                return;
            }
            out.put("ok", true);
            out.put("durationMs", elapsedMs(t0));
            res.json(out);
        } finally {
            loaded.release();
        }
    }

    private static void taskFailed(Response res, Map<String, Object> out, Throwable e) {
        LOG.log(System.Logger.Level.WARNING, "Dev task run failed: " + out.get("name"), e);
        String msg = e.getMessage();
        out.put("ok", false);
        out.put(
                "error",
                cleanText(
                        e.getClass().getName() + (msg == null ? "" : ": " + msg), MAX_ERROR_TEXT));
        res.status(HttpStatus.INTERNAL_SERVER_ERROR).json(out);
    }

    private void handleDeleteFault(Request req, Response res) {
        String id = req.param("id");
        if (!faults.remove(id)) {
            throw new HttpException(HttpStatus.NOT_FOUND, "Unknown fault: " + cleanText(id, 64));
        }
        res.json(Map.of("removed", id));
    }

    private void handleTraceTest(Request req, Response res) {
        DevCapture.Exchange exchange = capture.get(req.param("id"));
        if (exchange == null) {
            throw new HttpException(
                    HttpStatus.NOT_FOUND, "No captured exchange for that request id");
        }
        res.text(DevCapture.testSource(exchange));
    }

    private LoadedApp requireActiveApp() {
        LoadedApp loaded = acquireActiveApp();
        if (loaded == null) {
            throw new HttpException(HttpStatus.SERVICE_UNAVAILABLE, "No active application loaded");
        }
        return loaded;
    }

    private static Map<?, ?> readObject(Request req) {
        String type = req.header("Content-Type");
        int semi = type == null ? -1 : type.indexOf(';');
        String media = type == null ? "" : (semi < 0 ? type : type.substring(0, semi)).strip();
        if (!"application/json".equalsIgnoreCase(media)) {
            throw new HttpException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Content-Type must be application/json");
        }
        Map<?, ?> body;
        try {
            body = JSON.read(req.body(), Map.class);
        } catch (RuntimeException e) {
            throw badRequest("Body must be a JSON object");
        }
        if (body == null) {
            throw badRequest("Body must be a JSON object");
        }
        return body;
    }

    private static HttpException badRequest(String message) {
        return new HttpException(HttpStatus.BAD_REQUEST, message);
    }

    private static String cleanText(String value, int max) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(value.length(), max));
        for (int i = 0; i < value.length() && sb.length() < max; i++) {
            char c = value.charAt(i);
            sb.append(Character.isISOControl(c) ? ' ' : c);
        }
        return sb.toString();
    }

    private void handleTraces(Request req, Response res) {
        String statusFilter = req.query("status");
        String featureFilter = req.query("feature");
        String pathPrefix = req.query("path");
        String requestIdFilter = req.query("requestId");
        int limit = DEFAULT_TRACE_LIMIT;
        String limitParam = req.query("limit");
        if (limitParam != null) {
            try {
                limit = Integer.parseInt(limitParam.strip());
            } catch (NumberFormatException e) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "Invalid limit: " + limitParam);
            }
            if (limit < 0) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "limit must be >= 0");
            }
        }
        res.json(queryTraces(statusFilter, featureFilter, pathPrefix, requestIdFilter, limit));
    }

    private List<RequestTrace> queryTraces(
            String statusFilter,
            String featureFilter,
            String pathPrefix,
            String requestIdFilter,
            int limit) {
        Predicate<Integer> statusPredicate = parseStatusPredicate(statusFilter);
        if (limit == 0) {
            return List.of();
        }
        List<RequestTrace> all = recorder.recent(options.traceCapacity());
        List<RequestTrace> out = new ArrayList<>();
        for (RequestTrace t : all) {
            if (statusPredicate != null && !statusPredicate.test(t.status())) {
                continue;
            }
            if (featureFilter != null
                    && !featureFilter.isEmpty()
                    && !Objects.equals(t.feature(), featureFilter)) {
                continue;
            }
            if (pathPrefix != null
                    && !pathPrefix.isEmpty()
                    && (t.path() == null || !t.path().startsWith(pathPrefix))) {
                continue;
            }
            if (requestIdFilter != null
                    && !requestIdFilter.isEmpty()
                    && !Objects.equals(t.requestId(), requestIdFilter)) {
                continue;
            }
            out.add(t);
            if (out.size() == limit) {
                break;
            }
        }
        return List.copyOf(out);
    }

    private static Predicate<Integer> parseStatusPredicate(String statusFilter) {
        if (statusFilter == null) {
            return null;
        }
        String s = statusFilter.strip();
        if ("4xx".equalsIgnoreCase(s)) {
            return code -> code >= 400 && code <= 499;
        }
        if ("5xx".equalsIgnoreCase(s)) {
            return code -> code >= 500;
        }
        try {
            int exact = Integer.parseInt(s);
            return code -> code == exact;
        } catch (NumberFormatException e) {
            throw new HttpException(
                    HttpStatus.BAD_REQUEST, "Invalid status filter: " + statusFilter);
        }
    }

    private void handleMcp(Request req, Response res) {
        Map<?, ?> msg;
        try {
            msg = JSON.read(req.body(), Map.class);
        } catch (IllegalArgumentException e) {
            res.json(mcpError(null, -32700, "Parse error: " + e.getMessage()));
            return;
        }
        if (msg == null) {
            res.json(mcpError(null, -32700, "Parse error: empty JSON object"));
            return;
        }
        if (!msg.containsKey("id")) {
            res.status(HttpStatus.ACCEPTED).send(new byte[0]);
            return;
        }
        Object id = msg.get("id");
        Object rawMethod = msg.get("method");
        if (!(rawMethod instanceof String method)) {
            res.json(mcpError(id, -32600, "Invalid Request: missing method"));
            return;
        }
        Map<?, ?> params = msg.get("params") instanceof Map<?, ?> p ? p : Map.of();
        switch (method) {
            case "initialize" ->
                    res.json(
                            mcpResult(
                                    id,
                                    Map.of(
                                            "protocolVersion", MCP_PROTOCOL_VERSION,
                                            "capabilities",
                                                    Map.of(
                                                            "tools", Map.of(),
                                                            "resources", Map.of()),
                                            "serverInfo",
                                                    Map.of("name", "jolt-dev", "version", "1"))));
            case "ping" -> res.json(mcpResult(id, Map.of()));
            case "tools/list" -> res.json(mcpResult(id, Map.of("tools", listMcpTools())));
            case "tools/call" -> res.json(callMcpTool(id, params));
            case "resources/list" ->
                    res.json(mcpResult(id, Map.of("resources", listMcpResources())));
            case "resources/read" -> res.json(readMcpResource(id, params));
            default -> res.json(mcpError(id, -32601, "Method not found: " + method));
        }
    }

    private static void validateLoopbackOrigin(String origin) {
        if (origin == null) {
            return;
        }
        try {
            URI uri = new URI(origin);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            boolean validScheme =
                    scheme != null
                            && ("http".equalsIgnoreCase(scheme)
                                    || "https".equalsIgnoreCase(scheme));
            boolean validHost =
                    host != null
                            && ("localhost".equalsIgnoreCase(host)
                                    || "127.0.0.1".equals(host)
                                    || "::1".equals(host)
                                    || "[::1]".equals(host));
            if (!validScheme || !validHost) {
                throw forbidden("Origin", origin);
            }
        } catch (URISyntaxException e) {
            throw forbidden("Origin", origin);
        }
    }

    private static void validateLoopbackHost(String hostHeader) {
        if (hostHeader == null) {
            return;
        }
        String h = hostHeader.strip();
        String name;
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            name = end < 0 ? h : h.substring(0, end + 1);
        } else {
            int colon = h.indexOf(':');
            name = colon < 0 ? h : h.substring(0, colon);
        }
        if (!"127.0.0.1".equals(name)
                && !"localhost".equalsIgnoreCase(name)
                && !"[::1]".equals(name)) {
            throw forbidden("Host", hostHeader);
        }
    }

    private static HttpException forbidden(String header, String value) {
        return new HttpException(
                HttpStatus.FORBIDDEN,
                header + " " + cleanText(value, 100) + " not allowed on " + DEV_PREFIX);
    }

    private static List<Map<String, Object>> listMcpTools() {
        Map<String, Object> emptySchema =
                Map.of("type", "object", "properties", Map.of(), "required", List.of());

        Map<String, Object> tracesProps = new LinkedHashMap<>();
        tracesProps.put(
                "status",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "HTTP status code (e.g. '404') or class ('4xx', '5xx')"));
        tracesProps.put(
                "feature", Map.of("type", "string", "description", "Exact feature slice name"));
        tracesProps.put("path", Map.of("type", "string", "description", "Request path prefix"));
        tracesProps.put("requestId", Map.of("type", "string", "description", "Exact request ID"));
        tracesProps.put(
                "limit",
                Map.of(
                        "type",
                        "integer",
                        "minimum",
                        0,
                        "description",
                        "Maximum number of traces to return (default 50)"));

        Map<String, Object> contractsProps =
                Map.of(
                        "format",
                        Map.of(
                                "type",
                                "string",
                                "enum",
                                List.of("llms", "typescript", "openapi"),
                                "description",
                                "Contract format (default: llms)"));

        return List.of(
                mcpToolDef(
                        "dev_status",
                        "Get current hot-swap build status, diagnostics, routes, and recent 5xx"
                                + " failures",
                        emptySchema,
                        true,
                        false,
                        true),
                mcpToolDef(
                        "dev_reload",
                        "Compile sources and hot-swap the active application",
                        emptySchema,
                        false,
                        false,
                        false),
                mcpToolDef(
                        "dev_traces",
                        "Query recent HTTP request traces recorded by the dev flight recorder",
                        Map.of("type", "object", "properties", tracesProps, "required", List.of()),
                        true,
                        false,
                        true),
                mcpToolDef(
                        "dev_routes",
                        "List registered routes and metadata for the active application",
                        emptySchema,
                        true,
                        false,
                        true),
                mcpToolDef(
                        "dev_contracts",
                        "Generate llms.txt, TypeScript client, or OpenAPI 3.1 contracts for the"
                                + " active application",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                contractsProps,
                                "required",
                                List.of()),
                        true,
                        false,
                        true));
    }

    private static Map<String, Object> mcpToolDef(
            String name,
            String description,
            Map<String, Object> inputSchema,
            boolean readOnly,
            boolean destructive,
            boolean idempotent) {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        tool.put("description", description);
        tool.put("inputSchema", inputSchema);
        tool.put(
                "annotations",
                Map.of(
                        "readOnlyHint", readOnly,
                        "destructiveHint", destructive,
                        "idempotentHint", idempotent,
                        "openWorldHint", false));
        return tool;
    }

    private Map<String, Object> callMcpTool(Object id, Map<?, ?> params) {
        if (!(params.get("name") instanceof String name)) {
            return mcpError(id, -32602, "Unknown tool: " + params.get("name"));
        }
        Object rawArgs = params.get("arguments");
        if (rawArgs != null && !(rawArgs instanceof Map<?, ?>)) {
            return mcpError(id, -32602, "Invalid arguments: expected object");
        }
        Map<?, ?> args = rawArgs instanceof Map<?, ?> a ? a : Map.of();

        return switch (name) {
            case "dev_status" -> mcpToolJsonResult(id, status());
            case "dev_reload" -> mcpToolJsonResult(id, reload());
            case "dev_traces" -> callDevTraces(id, args);
            case "dev_routes" -> callDevRoutes(id);
            case "dev_contracts" -> callDevContracts(id, args);
            default -> mcpError(id, -32602, "Unknown tool: " + name);
        };
    }

    private Map<String, Object> callDevTraces(Object id, Map<?, ?> args) {
        String statusFilter;
        try {
            statusFilter = optionalStatusArg(args.get("status"));
        } catch (IllegalArgumentException e) {
            return mcpError(id, -32602, e.getMessage());
        }
        String featureFilter = optionalStringArg(args.get("feature"));
        if (args.get("feature") != null && featureFilter == null) {
            return mcpError(id, -32602, "Invalid feature: expected string");
        }
        String pathPrefix = optionalStringArg(args.get("path"));
        if (args.get("path") != null && pathPrefix == null) {
            return mcpError(id, -32602, "Invalid path: expected string");
        }
        String requestId = optionalStringArg(args.get("requestId"));
        if (args.get("requestId") != null && requestId == null) {
            return mcpError(id, -32602, "Invalid requestId: expected string");
        }
        int limit = DEFAULT_TRACE_LIMIT;
        Object rawLimit = args.get("limit");
        if (rawLimit != null) {
            if (!(rawLimit instanceof Long || rawLimit instanceof Integer)) {
                return mcpError(id, -32602, "Invalid limit: expected non-negative integer");
            }
            long val = ((Number) rawLimit).longValue();
            if (val < 0 || val > Integer.MAX_VALUE) {
                return mcpError(id, -32602, "Invalid limit: must be >= 0");
            }
            limit = (int) val;
        }
        try {
            return mcpToolJsonResult(
                    id, queryTraces(statusFilter, featureFilter, pathPrefix, requestId, limit));
        } catch (HttpException e) {
            return mcpError(id, -32602, e.getMessage());
        }
    }

    private static String optionalStatusArg(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String s) {
            return s;
        }
        if (raw instanceof Long || raw instanceof Integer) {
            return String.valueOf(raw);
        }
        throw new IllegalArgumentException("Invalid status: expected string or integer");
    }

    private static String optionalStringArg(Object raw) {
        if (raw == null) {
            return null;
        }
        return raw instanceof String s ? s : null;
    }

    private Map<String, Object> callDevRoutes(Object id) {
        LoadedApp loaded = acquireActiveApp();
        if (loaded == null) {
            return mcpToolTextResult(id, "No active application loaded", true);
        }
        List<Map<String, Object>> routes;
        try {
            routes = routeSummaries(loaded.app);
        } finally {
            loaded.release();
        }
        return mcpToolJsonResult(id, routes);
    }

    private Map<String, Object> callDevContracts(Object id, Map<?, ?> args) {
        Object rawFormat = args.get("format");
        String format;
        if (rawFormat == null) {
            format = "llms";
        } else if (rawFormat instanceof String s && !s.isBlank()) {
            format = s;
        } else {
            return mcpError(id, -32602, "Invalid format: " + rawFormat);
        }
        if (!"llms".equals(format) && !"typescript".equals(format) && !"openapi".equals(format)) {
            return mcpError(id, -32602, "Unsupported format: " + format);
        }
        LoadedApp loaded = acquireActiveApp();
        if (loaded == null) {
            return mcpToolTextResult(id, "No active application loaded", true);
        }
        String text;
        try {
            text =
                    switch (format) {
                        case "llms" -> Contracts.llmsTxt(loaded.app);
                        case "typescript" -> Contracts.typescript(loaded.app);
                        case "openapi" -> Contracts.openApi(loaded.app);
                        default -> throw new IllegalStateException("Unexpected format: " + format);
                    };
        } finally {
            loaded.release();
        }
        return mcpToolTextResult(id, text, false);
    }

    private static List<Map<String, Object>> listMcpResources() {
        return List.of(
                Map.of(
                        "uri", "jolt://dev/status",
                        "name", "Hot-Swap Status",
                        "description", "Current hot-swap build status, routes, and recent failures",
                        "mimeType", "application/json"),
                Map.of(
                        "uri", "jolt://dev/traces",
                        "name", "Recent Request Traces",
                        "description", "Recent HTTP request traces from the dev flight recorder",
                        "mimeType", "application/json"),
                Map.of(
                        "uri", "jolt://dev/routes",
                        "name", "Active Route Specs",
                        "description", "Registered routes and metadata for the active application",
                        "mimeType", "application/json"),
                Map.of(
                        "uri", "jolt://dev/llms.txt",
                        "name", "Active Agent Route Map",
                        "description", "Compact llms.txt route and schema map for the active app",
                        "mimeType", "text/markdown"));
    }

    private Map<String, Object> readMcpResource(Object id, Map<?, ?> params) {
        String uri = params.get("uri") instanceof String s ? s : null;
        if (uri == null) {
            return mcpError(id, -32602, "Unknown resource: null");
        }
        String mime;
        String text;
        switch (uri) {
            case "jolt://dev/status" -> {
                mime = "application/json";
                text = new String(JSON.write(status()), StandardCharsets.UTF_8);
            }
            case "jolt://dev/traces" -> {
                mime = "application/json";
                text =
                        new String(
                                JSON.write(recorder.recent(options.traceCapacity())),
                                StandardCharsets.UTF_8);
            }
            case "jolt://dev/routes" -> {
                mime = "application/json";
                LoadedApp loaded = acquireActiveApp();
                if (loaded == null) {
                    text = "[]";
                } else {
                    try {
                        text =
                                new String(
                                        JSON.write(routeSummaries(loaded.app)),
                                        StandardCharsets.UTF_8);
                    } finally {
                        loaded.release();
                    }
                }
            }
            case "jolt://dev/llms.txt" -> {
                mime = "text/markdown";
                LoadedApp loaded = acquireActiveApp();
                if (loaded == null) {
                    text = "";
                } else {
                    try {
                        text = Contracts.llmsTxt(loaded.app);
                    } finally {
                        loaded.release();
                    }
                }
            }
            default -> {
                return mcpError(id, -32602, "Unknown resource: " + uri);
            }
        }
        return mcpResult(
                id,
                Map.of("contents", List.of(Map.of("uri", uri, "mimeType", mime, "text", text))));
    }

    private static List<Map<String, Object>> routeSummaries(App app) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (RouteSpec r : app.routeSpecs()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("method", r.method());
            entry.put("path", r.path());
            entry.put("tool", r.tool());
            entry.put("feature", r.feature());
            entry.put("capability", r.capability());
            entry.put("previewable", r.previewable());
            entry.put("inputType", r.inputType() == null ? null : r.inputType().getSimpleName());
            entry.put("outputType", r.outputType() == null ? null : r.outputType().getSimpleName());
            out.add(entry);
        }
        return out;
    }

    private static Map<String, Object> mcpToolJsonResult(Object id, Object value) {
        String text = new String(JSON.write(value), StandardCharsets.UTF_8);
        return mcpToolTextResult(id, text, false);
    }

    private static Map<String, Object> mcpToolTextResult(Object id, String text, boolean isError) {
        Map<String, Object> callResult = new LinkedHashMap<>();
        callResult.put("content", List.of(Map.of("type", "text", "text", text)));
        callResult.put("isError", isError);
        if (!isError && text.stripLeading().startsWith("{")) {
            try {
                Map<?, ?> structured = JSON.read(text.getBytes(StandardCharsets.UTF_8), Map.class);
                if (structured != null) {
                    callResult.put("structuredContent", structured);
                }
            } catch (RuntimeException ignored) {
                // Non-JSON text omits structuredContent
            }
        }
        return mcpResult(id, callResult);
    }

    private static Map<String, Object> mcpResult(Object id, Object result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    private static Map<String, Object> mcpError(Object id, int code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", Map.of("code", code, "message", message));
        return m;
    }

    private LoadedApp acquireActiveApp() {
        while (!closed) {
            LoadedApp current = activeApp.get();
            if (current == null) {
                return null;
            }
            if (current.tryAcquire()) {
                return current;
            }
        }
        return null;
    }

    private boolean compileUnits(
            List<Path> unitsToCompile,
            Path outDir,
            String cp,
            DiagnosticCollector<JavaFileObject> collector)
            throws IOException {
        try (StandardJavaFileManager fm =
                compiler.getStandardFileManager(collector, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units =
                    fm.getJavaFileObjectsFromPaths(unitsToCompile);
            List<String> args =
                    List.of("-d", outDir.toString(), "-cp", cp, "-proc:none", "-parameters");
            return Boolean.TRUE.equals(
                    compiler.getTask(null, fm, collector, args, null, units).call());
        }
    }

    private static Response mapFailure(App target, Response res, Request req, Throwable t) {
        JoltConfig cfg = target.config();
        try {
            Reply<?> mapped = target.mapError(t, req);
            if (mapped != null) {
                if (!(t instanceof HttpException) && mapped.status() >= 500) {
                    LOG.log(
                            System.Logger.Level.WARNING,
                            "Mapped exception on " + req.method() + " " + req.path(),
                            t);
                }
                return Replies.error(res, mapped, cfg, req);
            }
        } catch (HttpException e) {
            return Replies.error(res, e, cfg, req);
        } catch (Throwable e) {
            LOG.log(System.Logger.Level.ERROR, "Error mapper failed", e);
            return Replies.error(
                    res,
                    HttpStatus.INTERNAL_SERVER_ERROR.code(),
                    "Internal Server Error",
                    cfg,
                    req);
        }
        if (t instanceof HttpException e) {
            return Replies.error(res, e, cfg, req);
        }
        LOG.log(
                System.Logger.Level.ERROR,
                "Unhandled exception on " + req.method() + " " + req.path(),
                t);
        return Replies.error(
                res, HttpStatus.INTERNAL_SERVER_ERROR.code(), "Internal Server Error", cfg, req);
    }

    private static void applyResponse(Response res, Response errorRes) {
        res.status(errorRes.statusCode());
        String contentType = null;
        for (Map.Entry<String, String> h : errorRes.headers()) {
            if ("Content-Type".equalsIgnoreCase(h.getKey())) {
                contentType = h.getValue();
                break;
            }
        }
        if (contentType != null) {
            res.send(errorRes.body());
            res.header("Content-Type", contentType);
        } else if (res.body().length > 0) {
            res.send(new byte[0]);
        }
    }

    private static void rethrow(Throwable t) throws Exception {
        if (t instanceof Exception e) {
            throw e;
        }
        if (t instanceof Error err) {
            throw err;
        }
        throw new RuntimeException(t);
    }

    private HotSwapStatus recordFailure(
            String statusKind, long compileMs, String lastError, List<DevDiagnostic> diagnostics) {
        HotSwapStatus prev = currentStatus;
        HotSwapStatus failed =
                new HotSwapStatus(
                        prev.generation(),
                        statusKind,
                        compileMs,
                        lastError,
                        diagnostics,
                        prev.routes(),
                        prev.appLlmsTxt(),
                        List.of(),
                        MODE_FULL,
                        false,
                        recorder.serverErrors(RECENT_FAILURE_LIMIT));
        currentStatus = failed;
        writeDiscoveryIfConfigured(failed);
        return failed;
    }

    private String resolveClasspath() {
        String cp = options.classpath();
        if (cp != null && !cp.isBlank()) {
            return cp;
        }
        return Dev.classpath(
                System.getProperty("java.class.path"), System.getProperty("jolt.dev.classpath"));
    }

    private void writeDiscoveryIfConfigured(HotSwapStatus status) {
        Path file = options.discoveryFile();
        if (file == null || server == null || closed) {
            return;
        }
        int port = server.port();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("port", port);
        payload.put("pid", ProcessHandle.current().pid());
        payload.put("statusUrl", "http://127.0.0.1:" + port + STATUS_PATH);
        payload.put("reloadUrl", "http://127.0.0.1:" + port + RELOAD_PATH);
        payload.put("tracesUrl", "http://127.0.0.1:" + port + TRACES_PATH);
        if (options.mcpEnabled()) {
            payload.put("mcpUrl", "http://127.0.0.1:" + port + MCP_PATH);
        }
        payload.put("generation", status.generation());
        payload.put("status", status.status());

        byte[] bytes = JSON.write(payload);
        try {
            Path abs = file.toAbsolutePath();
            Path parent = abs.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = Files.createTempFile(parent, ".jolt-dev-", ".tmp");
            try {
                Files.write(tmp, bytes);
                try {
                    Files.move(
                            tmp,
                            abs,
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException | AccessDeniedException ignored) {
                    Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
                }
                discoveryFileWritten = true;
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Failed to write discovery file {0}", file, e);
        }
    }

    private void watch() {
        long debounceMs = Math.max(1L, options.debounce().toMillis());
        while (!closed) {
            try {
                WatchKey key = watcher.take();
                boolean shouldReload = handleKey(key);
                while ((key = watcher.poll(debounceMs, TimeUnit.MILLISECONDS)) != null) {
                    shouldReload |= handleKey(key);
                }
                if (shouldReload && !closed) {
                    reload(false);
                }
            } catch (InterruptedException | ClosedWatchServiceException e) {
                return;
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "hot-swap watcher failed, continuing", e);
            }
        }
    }

    private boolean handleKey(WatchKey key) {
        boolean isResource = resourceWatchKeys.contains(key);
        Path dir = (Path) key.watchable();
        boolean shouldReload = false;
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                shouldReload = true;
                continue;
            }
            if (isResource) {
                shouldReload = true;
            }
            if (event.context() instanceof Path name) {
                if (!isResource && name.toString().endsWith(".java")) {
                    shouldReload = true;
                }
                if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE) {
                    Path created = dir.resolve(name);
                    if (Files.isDirectory(created)) {
                        try {
                            registerTree(created, isResource);
                            if (!isResource && !collectJavaFiles(created).isEmpty()) {
                                shouldReload = true;
                            }
                        } catch (IOException ignored) {
                            // directory vanished before it could be watched
                        }
                    }
                }
            }
        }
        if (!key.reset()) {
            resourceWatchKeys.remove(key);
        }
        return shouldReload;
    }

    private void registerTree(Path root, boolean isResource) throws IOException {
        Files.walkFileTree(
                root,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a)
                            throws IOException {
                        WatchKey key =
                                d.register(
                                        watcher,
                                        StandardWatchEventKinds.ENTRY_CREATE,
                                        StandardWatchEventKinds.ENTRY_MODIFY,
                                        StandardWatchEventKinds.ENTRY_DELETE);
                        if (isResource) {
                            resourceWatchKeys.add(key);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
    }

    private static List<Path> collectJavaFiles(Path root) throws IOException {
        return collectFiles(root, p -> p.getFileName().toString().endsWith(".java"));
    }

    private static Map<Path, String> collectAndHashResources(Path resourceDir) throws IOException {
        return hashFiles(collectFiles(resourceDir, p -> true));
    }

    private static List<Path> collectFiles(Path root, Predicate<Path> filter) throws IOException {
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        Path normalized = root.toAbsolutePath().normalize();
        try (Stream<Path> stream = Files.walk(normalized)) {
            return stream.filter(Files::isRegularFile)
                    .filter(filter)
                    .map(p -> p.toAbsolutePath().normalize())
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
    }

    /**
     * Returns {@code changed} plus every source that transitively mentions a type they declare, so
     * unchanged callers are recompiled against new signatures instead of linking stale classes.
     */
    static List<Path> withDependents(List<Path> javaFiles, List<Path> changed) throws IOException {
        Map<Path, String> sources = new LinkedHashMap<>(javaFiles.size());
        for (Path file : javaFiles) {
            sources.put(file, new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
        }
        Set<Path> result = new LinkedHashSet<>(changed);
        Deque<Path> work = new ArrayDeque<>(changed);
        while (!work.isEmpty()) {
            Path file = work.pop();
            Set<String> names = new LinkedHashSet<>();
            String fileName = file.getFileName().toString();
            names.add(fileName.substring(0, fileName.length() - ".java".length()));
            var decls = TYPE_DECL.matcher(sources.getOrDefault(file, ""));
            while (decls.find()) {
                names.add(decls.group(1));
            }
            StringBuilder alt = new StringBuilder();
            for (String name : names) {
                alt.append(alt.isEmpty() ? "" : "|").append(Pattern.quote(name));
            }
            Pattern uses = Pattern.compile("(?<![\\w$])(?:" + alt + ")(?![\\w$])");
            for (Map.Entry<Path, String> entry : sources.entrySet()) {
                if (!result.contains(entry.getKey()) && uses.matcher(entry.getValue()).find()) {
                    result.add(entry.getKey());
                    work.add(entry.getKey());
                }
            }
        }
        return new ArrayList<>(result);
    }

    private static Map<Path, String> hashFiles(List<Path> files) throws IOException {
        Map<Path, String> hashes = new LinkedHashMap<>(files.size());
        for (Path file : files) {
            hashes.put(file, sha256Hex(file));
        }
        return hashes;
    }

    private static String sha256Hex(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        byte[] buf = new byte[8192];
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buf)) != -1) {
                digest.update(buf, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String sourceRel(Path sourceRoot, Path file) {
        return sourceRoot.relativize(file).toString().replace('\\', '/');
    }

    private static void syncDirectory(Path src, Path dst) throws IOException {
        deleteTreeQuietly(dst);
        Files.createDirectories(dst);
        copyTree(src, dst);
    }

    private static void copyTree(Path src, Path dst) throws IOException {
        Files.walkFileTree(
                src,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                            throws IOException {
                        Files.createDirectories(dst.resolve(src.relativize(dir)));
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                            throws IOException {
                        Files.copy(
                                file,
                                dst.resolve(src.relativize(file)),
                                StandardCopyOption.REPLACE_EXISTING);
                        return FileVisitResult.CONTINUE;
                    }
                });
    }

    private static List<DevDiagnostic> toDiagnostics(
            List<Diagnostic<? extends JavaFileObject>> raw) {
        return raw.stream()
                .map(
                        d ->
                                new DevDiagnostic(
                                        d.getSource() == null ? "" : d.getSource().getName(),
                                        d.getLineNumber(),
                                        d.getColumnNumber(),
                                        d.getKind().name(),
                                        d.getMessage(Locale.ROOT)))
                .toList();
    }

    private static String firstError(List<DevDiagnostic> diagnostics) {
        for (DevDiagnostic d : diagnostics) {
            if ("ERROR".equals(d.kind())) {
                return d.message();
            }
        }
        return diagnostics.isEmpty() ? "Compilation failed" : diagnostics.get(0).message();
    }

    private static HotSwapTarget instantiateTarget(Class<?> factory)
            throws ReflectiveOperationException {
        Method appMethod = findStaticTargetMethod(factory, "app");
        if (appMethod != null) {
            return requireTarget(appMethod.invoke(null), "app()");
        }
        Method createMethod = findStaticTargetMethod(factory, "create");
        if (createMethod != null) {
            return requireTarget(createMethod.invoke(null), "create()");
        }
        if (Supplier.class.isAssignableFrom(factory)) {
            Constructor<?> ctor = factory.getConstructor();
            Object supplier = ctor.newInstance();
            HotSwapTarget target;
            try {
                target = requireTarget(((Supplier<?>) supplier).get(), "Supplier.get()");
            } catch (Throwable t) {
                if (supplier instanceof AutoCloseable owner) {
                    closeTargetQuietly(owner, "factory");
                }
                throw t;
            }
            if (supplier instanceof AutoCloseable owner) {
                AutoCloseable inner = target.resource();
                return HotSwapTarget.of(target.app(), () -> closeInOrder(inner, owner));
            }
            return target;
        }
        throw new IllegalStateException(
                "Factory "
                        + factory.getName()
                        + " must define public static App/HotSwapTarget app(), public static"
                        + " App/HotSwapTarget create(), or public no-arg"
                        + " Supplier<App/HotSwapTarget>");
    }

    private static Method findStaticTargetMethod(Class<?> factory, String name) {
        try {
            Method m = factory.getMethod(name);
            Class<?> ret = m.getReturnType();
            if (Modifier.isStatic(m.getModifiers())
                    && (App.class.isAssignableFrom(ret)
                            || HotSwapTarget.class.isAssignableFrom(ret))) {
                return m;
            }
        } catch (NoSuchMethodException ignored) {
            return null;
        }
        return null;
    }

    private static HotSwapTarget requireTarget(Object value, String source) {
        if (value instanceof HotSwapTarget target) {
            return target;
        }
        if (value instanceof App app) {
            return HotSwapTarget.of(app, null);
        }
        throw new IllegalStateException(
                source + " returned " + (value == null ? "null" : value.getClass().getName()));
    }

    private static String rootMessage(Throwable t) {
        Throwable cur =
                t instanceof InvocationTargetException ite && ite.getCause() != null
                        ? ite.getCause()
                        : t;
        String msg = cur.getMessage();
        String base =
                msg == null || msg.isBlank()
                        ? cur.getClass().getName()
                        : cur.getClass().getSimpleName() + ": " + msg;
        if (cur.getCause() != null && cur.getCause() != cur) {
            String causeMsg = cur.getCause().getMessage();
            if (causeMsg != null
                    && !causeMsg.isBlank()
                    && (msg == null || !msg.contains(causeMsg))) {
                return base
                        + " ("
                        + cur.getCause().getClass().getSimpleName()
                        + ": "
                        + causeMsg
                        + ")";
            }
        }
        return base;
    }

    private static long elapsedMs(long t0) {
        return Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
    }

    private static URL[] toClasspathUrls(String cp) throws MalformedURLException {
        if (cp == null || cp.isBlank()) {
            return new URL[0];
        }
        List<URL> urls = new ArrayList<>();
        for (String entry : cp.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (!entry.isBlank()) {
                Path p = Path.of(entry.strip());
                if (Files.exists(p)) {
                    urls.add(p.toUri().toURL());
                }
            }
        }
        return urls.toArray(URL[]::new);
    }

    private static void closeInOrder(AutoCloseable first, AutoCloseable second) throws Exception {
        try {
            if (first != null) {
                first.close();
            }
        } finally {
            second.close();
        }
    }

    private static void closeTargetQuietly(AutoCloseable resource, String what) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "Failed to close " + what, t);
        }
    }

    private static void closeLoader(URLClassLoader loader) {
        if (loader == null) {
            return;
        }
        try {
            loader.close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Failed to close previous classloader", e);
        }
    }

    private static void closeQuietly(WatchService ws) {
        if (ws == null) {
            return;
        }
        try {
            ws.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // best-effort cleanup
        }
    }

    private static void deleteTreeQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try {
            Files.walkFileTree(
                    dir,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            deleteQuietly(file);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path d, IOException exc) {
                            deleteQuietly(d);
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException ignored) {
            // best-effort cleanup
        }
    }

    private static final class LoadedApp {
        final App app;
        final ReloadClassLoader loader;
        final Path outDir;
        final AutoCloseable lifecycle;
        final AutoCloseable targetResource;
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicBoolean retired = new AtomicBoolean();
        final AtomicBoolean cleaned = new AtomicBoolean();

        LoadedApp(
                App app,
                ReloadClassLoader loader,
                Path outDir,
                AutoCloseable lifecycle,
                AutoCloseable targetResource) {
            this.app = app;
            this.loader = loader;
            this.outDir = outDir;
            this.lifecycle = lifecycle;
            this.targetResource = targetResource;
        }

        boolean tryAcquire() {
            if (retired.get()) {
                return false;
            }
            inFlight.incrementAndGet();
            if (retired.get()) {
                release();
                return false;
            }
            return true;
        }

        void release() {
            if (inFlight.decrementAndGet() == 0 && retired.get()) {
                cleanupOnce();
            }
        }

        void retire() {
            retired.set(true);
            if (inFlight.get() == 0) {
                cleanupOnce();
            }
        }

        private void cleanupOnce() {
            if (cleaned.compareAndSet(false, true)) {
                closeTargetQuietly(lifecycle, "lifecycle");
                closeTargetQuietly(targetResource, "target resource");
                closeLoader(loader);
                deleteTreeQuietly(outDir);
            }
        }
    }

    private static final class ReloadClassLoader extends URLClassLoader {

        private static final List<String> PARENT_FIRST_PREFIXES =
                List.of(
                        "java.",
                        "javax.",
                        "jdk.",
                        "sun.",
                        "com.sun.",
                        "org.w3c.",
                        "org.xml.",
                        "in.jolt.");

        private final ExtraLoader extraLoader;

        ReloadClassLoader(Path classesDir, Path resourceDir, URL[] extraUrls, ClassLoader parent)
                throws MalformedURLException {
            super("jolt-hotswap", classLoaderUrls(classesDir, resourceDir), parent);
            this.extraLoader = extraUrls.length == 0 ? null : new ExtraLoader(extraUrls, this);
        }

        private static URL[] classLoaderUrls(Path classesDir, Path resourceDir)
                throws MalformedURLException {
            if (resourceDir != null && Files.isDirectory(resourceDir)) {
                return new URL[] {classesDir.toUri().toURL(), resourceDir.toUri().toURL()};
            }
            return new URL[] {classesDir.toUri().toURL()};
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    if (resolve) {
                        resolveClass(loaded);
                    }
                    return loaded;
                }
                if (isParentFirst(name)) {
                    return super.loadClass(name, resolve);
                }
                try {
                    Class<?> found = findClass(name);
                    if (resolve) {
                        resolveClass(found);
                    }
                    return found;
                } catch (ClassNotFoundException ignored) {
                    try {
                        return super.loadClass(name, resolve);
                    } catch (ClassNotFoundException parentMissing) {
                        if (extraLoader != null) {
                            return extraLoader.loadDirect(name, resolve);
                        }
                        throw parentMissing;
                    }
                }
            }
        }

        @Override
        public URL getResource(String name) {
            URL local = findResource(name);
            if (local != null) {
                return local;
            }
            ClassLoader parent = getParent();
            URL parentUrl = parent == null ? null : parent.getResource(name);
            if (parentUrl != null) {
                return parentUrl;
            }
            return extraLoader == null ? null : extraLoader.findResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            List<URL> urls = new ArrayList<>();
            addAll(urls, findResources(name));
            ClassLoader parent = getParent();
            if (parent != null) {
                addAll(urls, parent.getResources(name));
            }
            if (extraLoader != null) {
                addAll(urls, extraLoader.findResources(name));
            }
            return Collections.enumeration(urls);
        }

        @Override
        public void close() throws IOException {
            IOException first = null;
            if (extraLoader != null) {
                try {
                    extraLoader.close();
                } catch (IOException e) {
                    first = e;
                }
            }
            try {
                super.close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
            if (first != null) {
                throw first;
            }
        }

        private static void addAll(List<URL> target, Enumeration<URL> source) {
            while (source.hasMoreElements()) {
                target.add(source.nextElement());
            }
        }

        private static boolean isParentFirst(String name) {
            for (String prefix : PARENT_FIRST_PREFIXES) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        private static final class ExtraLoader extends URLClassLoader {

            ExtraLoader(URL[] urls, ClassLoader parent) {
                super("jolt-hotswap-extra", urls, parent);
            }

            Class<?> loadDirect(String name, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) {
                        loaded = findClass(name);
                    }
                    if (resolve) {
                        resolveClass(loaded);
                    }
                    return loaded;
                }
            }
        }
    }
}
