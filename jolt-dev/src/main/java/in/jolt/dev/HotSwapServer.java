package in.jolt.dev;

import in.jolt.App;
import in.jolt.Contracts;
import in.jolt.HttpException;
import in.jolt.HttpStatus;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.JsonMapper;
import in.jolt.Reply;
import in.jolt.Request;
import in.jolt.Response;
import in.jolt.Server;
import in.jolt.internal.http.Replies;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.MalformedURLException;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Persistent loopback-only dev proxy that compiles and hot-swaps a Jolt {@link App} in-JVM on
 * reload requests or {@code .java} file edits, keeping the last valid app live on errors.
 */
public final class HotSwapServer implements AutoCloseable {

    private static final String STATUS_PATH = "/_jolt/dev/status";
    private static final String RELOAD_PATH = "/_jolt/dev/reload";
    private static final String STATUS_OK = "OK";
    private static final String STATUS_COMPILE_ERROR = "COMPILE_ERROR";
    private static final String STATUS_LOAD_ERROR = "LOAD_ERROR";
    private static final System.Logger LOG = System.getLogger(HotSwapServer.class.getName());
    private static final JsonMapper JSON = JoltConfig.defaults().jsonMapper();

    private final HotSwapOptions options;
    private final JavaCompiler compiler;
    private final Path workRoot;
    private final WatchService watcher;
    private final Server server;
    private final Thread loop;
    private final AtomicReference<LoadedApp> activeApp = new AtomicReference<>();
    private final AtomicInteger generation = new AtomicInteger();
    private final AtomicInteger dirSeq = new AtomicInteger();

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
        try {
            this.workRoot = Files.createTempDirectory("jolt-hotswap-");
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
            App proxy = buildProxyApp();
            this.server = proxy.listen(options.port());
            reload();
            if (Files.isDirectory(options.sourceDir())) {
                registerTree(options.sourceDir());
            } else {
                LOG.log(
                        System.Logger.Level.WARNING,
                        "not watching missing source directory {0}",
                        options.sourceDir());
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

    /** Returns the latest compilation, load, and active route status. */
    public HotSwapStatus status() {
        return currentStatus;
    }

    /** Recompiles {@code sourceDir} and atomically swaps the active {@link App} on success. */
    public synchronized HotSwapStatus reload() {
        if (closed) {
            return currentStatus;
        }
        long t0 = System.nanoTime();
        List<Path> javaFiles;
        try {
            javaFiles = collectJavaFiles(options.sourceDir());
        } catch (IOException e) {
            return recordFailure(STATUS_COMPILE_ERROR, elapsedMs(t0), e.getMessage(), List.of());
        }
        if (javaFiles.isEmpty()) {
            String msg =
                    Files.isDirectory(options.sourceDir())
                            ? "No .java files found in " + options.sourceDir()
                            : "Source directory does not exist: " + options.sourceDir();
            return recordFailure(STATUS_COMPILE_ERROR, elapsedMs(t0), msg, List.of());
        }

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

        DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        boolean compiled;
        try (StandardJavaFileManager fm =
                compiler.getStandardFileManager(collector, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(javaFiles);
            List<String> args =
                    List.of("-d", outDir.toString(), "-cp", cp, "-proc:none", "-parameters");
            compiled =
                    Boolean.TRUE.equals(
                            compiler.getTask(null, fm, collector, args, null, units).call());
        } catch (IOException | RuntimeException e) {
            deleteTreeQuietly(outDir);
            return recordFailure(STATUS_COMPILE_ERROR, elapsedMs(t0), rootMessage(e), List.of());
        }

        long compileMs = elapsedMs(t0);
        if (closed) {
            deleteTreeQuietly(outDir);
            return currentStatus;
        }

        List<DevDiagnostic> diagnostics = toDiagnostics(collector.getDiagnostics());
        if (!compiled) {
            deleteTreeQuietly(outDir);
            return recordFailure(
                    STATUS_COMPILE_ERROR, compileMs, firstError(diagnostics), diagnostics);
        }

        ReloadClassLoader nextLoader = null;
        App nextApp;
        String llms;
        try {
            URL[] extraUrls = toClasspathUrls(cp);
            nextLoader =
                    new ReloadClassLoader(outDir, extraUrls, HotSwapServer.class.getClassLoader());
            Class<?> factory = nextLoader.loadClass(options.factoryClass());
            nextApp = instantiateApp(factory);
            llms = Contracts.llmsTxt(nextApp);
            if (closed) {
                closeLoader(nextLoader);
                deleteTreeQuietly(outDir);
                return currentStatus;
            }
            if (options.tsClientOut() != null || options.llmsTxtOut() != null) {
                Contracts.write(nextApp, options.tsClientOut(), options.llmsTxtOut());
            }
        } catch (Throwable t) {
            closeLoader(nextLoader);
            deleteTreeQuietly(outDir);
            return recordFailure(STATUS_LOAD_ERROR, compileMs, rootMessage(t), diagnostics);
        }

        if (closed) {
            closeLoader(nextLoader);
            deleteTreeQuietly(outDir);
            return currentStatus;
        }

        int nextGen = generation.incrementAndGet();
        LoadedApp nextLoaded = new LoadedApp(nextApp, nextLoader, outDir);
        LoadedApp prevLoaded = activeApp.getAndSet(nextLoaded);
        if (prevLoaded != null) {
            prevLoaded.retire();
        }

        currentStatus =
                new HotSwapStatus(
                        nextGen, STATUS_OK, compileMs, null, diagnostics, nextApp.routes(), llms);
        writeDiscoveryIfConfigured(currentStatus);
        return currentStatus;
    }

    @Override
    public void close() {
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
            deleteTreeQuietly(workRoot);
        }
    }

    private App buildProxyApp() {
        App proxy = Jolt.create();
        proxy.use(
                (req, res, next) -> {
                    String path = req.path();
                    if (STATUS_PATH.equals(path) || RELOAD_PATH.equals(path)) {
                        next.run();
                        return;
                    }
                    LoadedApp loaded = acquireActiveApp();
                    if (loaded == null) {
                        res.status(503).json(status());
                        return;
                    }
                    try {
                        loaded.app.dispatch(req, res);
                    } catch (Throwable t) {
                        if (res.isStreaming()) {
                            rethrow(t);
                        }
                        Response errorRes = mapFailure(loaded.app, res, req, t);
                        applyResponse(res, errorRes);
                    } finally {
                        loaded.release();
                    }
                });
        proxy.get(STATUS_PATH, (req, res) -> res.json(status()));
        proxy.post(RELOAD_PATH, (req, res) -> res.json(reload()));
        return proxy;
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

    private static Response mapFailure(App target, Response res, Request req, Throwable t) {
        JoltConfig cfg = target.config();
        try {
            Reply<?> mapped = target.mapError(t, req);
            if (mapped != null) {
                if (!(t instanceof HttpException)) {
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
        currentStatus =
                new HotSwapStatus(
                        prev.generation(),
                        statusKind,
                        compileMs,
                        lastError,
                        diagnostics,
                        prev.routes(),
                        prev.appLlmsTxt());
        writeDiscoveryIfConfigured(currentStatus);
        return currentStatus;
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
                boolean javaChanged = handleKey(key);
                while ((key = watcher.poll(debounceMs, TimeUnit.MILLISECONDS)) != null) {
                    javaChanged |= handleKey(key);
                }
                if (javaChanged && !closed) {
                    reload();
                }
            } catch (InterruptedException | ClosedWatchServiceException e) {
                return;
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "hot-swap watcher failed, continuing", e);
            }
        }
    }

    private boolean handleKey(WatchKey key) {
        Path dir = (Path) key.watchable();
        boolean javaChanged = false;
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                javaChanged = true;
                continue;
            }
            if (event.context() instanceof Path name) {
                if (name.toString().endsWith(".java")) {
                    javaChanged = true;
                }
                if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE) {
                    Path created = dir.resolve(name);
                    if (Files.isDirectory(created)) {
                        try {
                            registerTree(created);
                            if (!collectJavaFiles(created).isEmpty()) {
                                javaChanged = true;
                            }
                        } catch (IOException ignored) {
                            // directory vanished before it could be watched
                        }
                    }
                }
            }
        }
        key.reset();
        return javaChanged;
    }

    private void registerTree(Path root) throws IOException {
        Files.walkFileTree(
                root,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a)
                            throws IOException {
                        d.register(
                                watcher,
                                StandardWatchEventKinds.ENTRY_CREATE,
                                StandardWatchEventKinds.ENTRY_MODIFY,
                                StandardWatchEventKinds.ENTRY_DELETE);
                        return FileVisitResult.CONTINUE;
                    }
                });
    }

    private static List<Path> collectJavaFiles(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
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

    private static App instantiateApp(Class<?> factory) throws ReflectiveOperationException {
        Method appMethod = findStaticAppMethod(factory, "app");
        if (appMethod != null) {
            return requireApp(appMethod.invoke(null), "app()");
        }
        Method createMethod = findStaticAppMethod(factory, "create");
        if (createMethod != null) {
            return requireApp(createMethod.invoke(null), "create()");
        }
        if (Supplier.class.isAssignableFrom(factory)) {
            Constructor<?> ctor = factory.getConstructor();
            Object supplier = ctor.newInstance();
            return requireApp(((Supplier<?>) supplier).get(), "Supplier.get()");
        }
        throw new IllegalStateException(
                "Factory "
                        + factory.getName()
                        + " must define public static App app(), public static App create(), or"
                        + " public no-arg Supplier<App>");
    }

    private static Method findStaticAppMethod(Class<?> factory, String name) {
        try {
            Method m = factory.getMethod(name);
            if (Modifier.isStatic(m.getModifiers())
                    && App.class.isAssignableFrom(m.getReturnType())) {
                return m;
            }
        } catch (NoSuchMethodException ignored) {
            return null;
        }
        return null;
    }

    private static App requireApp(Object value, String source) {
        if (value instanceof App app) {
            return app;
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
        return msg == null || msg.isBlank()
                ? cur.getClass().getName()
                : cur.getClass().getSimpleName() + ": " + msg;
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
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicBoolean retired = new AtomicBoolean();
        final AtomicBoolean cleaned = new AtomicBoolean();

        LoadedApp(App app, ReloadClassLoader loader, Path outDir) {
            this.app = app;
            this.loader = loader;
            this.outDir = outDir;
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

        ReloadClassLoader(Path classesDir, URL[] extraUrls, ClassLoader parent)
                throws MalformedURLException {
            super("jolt-hotswap", new URL[] {classesDir.toUri().toURL()}, parent);
            this.extraLoader = extraUrls.length == 0 ? null : new ExtraLoader(extraUrls, this);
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
