package in.jolt;

import in.jolt.internal.http.ConnectionHandler;
import in.jolt.internal.http.Health;
import in.jolt.internal.http.Metrics;
import in.jolt.internal.http.Resources;
import in.jolt.internal.openapi.OpenApi;
import in.jolt.internal.routing.Suggest;
import in.jolt.internal.task.Tasks;
import in.jolt.internal.view.Views;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** An HTTP application: a {@link Router} that can listen on a port. */
public final class App extends Router {

    static final class NoRoute extends HttpException {
        NoRoute(String message) {
            super(HttpStatus.NOT_FOUND, message);
        }
    }

    private final JoltConfig config;

    private record Entry(long order, ErrorMapper.WithRequest<?> mapper) {}

    private record MethodPath(String method, String path) {}

    private static final Pattern FEATURE_NAME = Pattern.compile("[a-z][a-z0-9_-]{0,63}");

    private final Map<Class<?>, Entry> mappers = new ConcurrentHashMap<>();
    private final Map<Class<?>, String> errorMapperOwners = new ConcurrentHashMap<>();
    private final List<FeatureInfo> registeredFeatures = new ArrayList<>();
    private volatile Views views;
    private volatile List<BodyCodec> codecs = List.of();
    private final AtomicLong registrations = new AtomicLong();
    private volatile Metrics collector;
    private final AppMetrics appMetrics = new AppMetrics();
    private final Health health = new Health();
    private final List<Server.Hook> hooks = new ArrayList<>();
    private boolean listening;
    private volatile boolean agentMapExposed;
    private final Tasks tasks = new Tasks();

    private final ConnectionHandler.Dispatcher dispatcher =
            new ConnectionHandler.Dispatcher() {
                @Override
                public void dispatch(Request req, Response res) throws Exception {
                    App.this.dispatch(req, res);
                }

                @Override
                public Reply<?> mapError(Throwable t, Request req) {
                    return App.this.mapError(t, req);
                }

                @Override
                public Metrics metrics() {
                    return collector;
                }
            };

    App(JoltConfig config) {
        this.config = config;
    }

    /** The server's view of this app. Not API. */
    public ConnectionHandler.Dispatcher dispatcher() {
        return dispatcher;
    }

    public JoltConfig config() {
        return config;
    }

    /**
     * Runs the middleware chain and matching route for one request.
     *
     * @throws HttpException 404 when no route matches
     */
    public void dispatch(Request req, Response res) throws Exception {
        req.app(this);
        res.request(req);
        run(
                req,
                res,
                req.path(),
                () -> {
                    String hint = Suggest.nearest(routes(), req.method(), req.path());
                    throw new NoRoute(
                            "No route "
                                    + req.method()
                                    + " "
                                    + req.path()
                                    + (hint == null ? "" : ", did you mean " + hint + "?"));
                });
    }

    /**
     * Maps exceptions of {@code type} (a class or an interface) to a reply. The registered type
     * closest to the exception's class, counting superclass and interface steps breadth-first,
     * wins; ties go to the first registered. Safe to call after {@link #listen}, though registering
     * before it is the norm. Unmapped exceptions keep the default handling. An {@link
     * HttpException} is mapped only by a mapper registered for {@code HttpException} or a subclass,
     * never by a broader type such as {@code RuntimeException}.
     */
    public <E> App onError(Class<E> type, ErrorMapper<E> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        return onError(type, (ErrorMapper.WithRequest<E>) (e, req) -> mapper.map(e));
    }

    /**
     * As {@link #onError(Class, ErrorMapper)} with the failed request, e.g. {@code (e, req) ->
     * Reply.status(409, Map.of("path", req.path()))}.
     */
    public <E> App onError(Class<E> type, ErrorMapper.WithRequest<E> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        mappers.put(type, new Entry(registrations.getAndIncrement(), mapper));
        return this;
    }

    void checkFeatureErrorMapper(String featureName, Class<?> type) {
        Objects.requireNonNull(type, "type");
        String owner = errorMapperOwners.get(type);
        if (owner != null && !owner.equals(featureName)) {
            throw new IllegalStateException(
                    "Error mapper for "
                            + type.getName()
                            + " is already registered by feature '"
                            + owner
                            + "'");
        }
    }

    @SuppressWarnings("unchecked")
    <E> void registerFeatureErrorMapper(
            String featureName, Class<E> type, ErrorMapper.WithRequest<?> mapper) {
        checkFeatureErrorMapper(featureName, type);
        errorMapperOwners.put(type, featureName);
        onError(type, (ErrorMapper.WithRequest<E>) mapper);
    }

    /** Registers one or more vertical {@link Feature} slices on this application. */
    public synchronized App feature(Feature... features) {
        Objects.requireNonNull(features, "features");
        for (Feature f : features) {
            Objects.requireNonNull(f, "feature");
        }
        for (Feature f : features) {
            registerFeature(f);
        }
        return this;
    }

    /** Metadata for all registered vertical {@link Feature} slices in registration order. */
    public synchronized List<FeatureInfo> features() {
        return List.copyOf(registeredFeatures);
    }

    /** Registers a typed {@link AsyncAction} at {@code path}. */
    public <I, O> App action(String path, Class<I> inputType, AsyncAction.Handler<I, O> handler) {
        return AsyncAction.create(path, inputType, handler).mount(this);
    }

    /** Registers a typed {@link AsyncAction} at {@code path} with custom {@code options}. */
    public <I, O> App action(
            String path,
            Class<I> inputType,
            AsyncActionOptions options,
            AsyncAction.Handler<I, O> handler) {
        return AsyncAction.create(path, inputType, options, handler).mount(this);
    }

    /** Registers a bodiless {@link AsyncAction} at {@code path}. */
    public <O> App action(String path, AsyncAction.BodilessHandler<O> handler) {
        return AsyncAction.create(path, handler).mount(this);
    }

    /** Registers a bodiless {@link AsyncAction} at {@code path} with custom {@code options}. */
    public <O> App action(
            String path, AsyncActionOptions options, AsyncAction.BodilessHandler<O> handler) {
        return AsyncAction.create(path, options, handler).mount(this);
    }

    /** Mounts an existing {@link AsyncAction} onto this application. */
    public App action(AsyncAction<?, ?> action) {
        return Objects.requireNonNull(action, "action").mount(this);
    }

    private void registerFeature(Feature feature) {
        String name = feature.name();
        if (name == null || !FEATURE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "Invalid feature name (must match [a-z][a-z0-9_-]{0,63}): " + name);
        }
        String basePath = normalizeFeatureBasePath(feature.basePath());
        for (FeatureInfo existing : registeredFeatures) {
            if (existing.name().equals(name)) {
                throw new IllegalStateException("Duplicate feature name: " + name);
            }
            if (basePathsOverlap(basePath, existing.basePath())) {
                throw new IllegalStateException(
                        "Feature '"
                                + name
                                + "' basePath '"
                                + basePath
                                + "' overlaps with feature '"
                                + existing.name()
                                + "' basePath '"
                                + existing.basePath()
                                + "'");
            }
        }

        Router sub = new Router();
        FeatureContext ctx = new FeatureContext(this, name, basePath, sub);
        feature.register(ctx);
        sub.stampFeature(name);

        String mountPrefix = basePath.equals("/") ? "" : basePath;
        List<RouteSpec> prefixedSpecs = new ArrayList<>();
        Set<MethodPath> existingRoutes = new HashSet<>();
        for (RouteSpec existing : routeSpecs()) {
            existingRoutes.add(
                    new MethodPath(existing.method(), normalizeRoutePath(existing.path())));
        }
        for (RouteSpec spec : sub.routeSpecs()) {
            RouteSpec prefixed = spec.withPath(Router.joinPath(mountPrefix, spec.path()));
            MethodPath mp = new MethodPath(prefixed.method(), normalizeRoutePath(prefixed.path()));
            if (!existingRoutes.add(mp)) {
                throw new IllegalStateException(
                        "Route collision for "
                                + prefixed.method()
                                + " "
                                + prefixed.path()
                                + " in feature '"
                                + name
                                + "'");
            }
            prefixedSpecs.add(prefixed);
        }

        ctx.commit();
        useFeature(basePath, sub, name);
        registeredFeatures.add(
                new FeatureInfo(name, basePath, feature.migrationsPath(), prefixedSpecs));
    }

    private static String normalizeFeatureBasePath(String raw) {
        Objects.requireNonNull(raw, "basePath");
        if (!raw.startsWith("/")) {
            throw new IllegalArgumentException("Feature basePath must start with '/': " + raw);
        }
        if (raw.contains("..")) {
            throw new IllegalArgumentException("Feature basePath must not contain '..': " + raw);
        }
        String p = raw;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static boolean basePathsOverlap(String a, String b) {
        return a.equals(b)
                || a.equals("/")
                || b.equals("/")
                || a.startsWith(b + "/")
                || b.startsWith(a + "/");
    }

    private static String normalizeRoutePath(String path) {
        String p = path;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    /**
     * The reply the closest {@link #onError} mapper gives for {@code t}.
     *
     * @deprecated request-aware mappers get a {@code null} request; use {@link #mapError(Throwable,
     *     Request)}
     */
    @Deprecated(since = "0.4.1")
    public Reply<?> mapError(Throwable t) {
        return mapError(t, null);
    }

    /**
     * The reply the closest {@link #onError} mapper gives for {@code t} on {@code req}, or null.
     */
    @SuppressWarnings("unchecked")
    public Reply<?> mapError(Throwable t, Request req) {
        boolean http = t instanceof HttpException;
        Set<Class<?>> seen = new HashSet<>();
        List<Class<?>> level = List.of(t.getClass());
        while (!level.isEmpty()) {
            Entry best = null;
            for (Class<?> c : level) {
                Entry e = http && !HttpException.class.isAssignableFrom(c) ? null : mappers.get(c);
                if (e != null && (best == null || e.order < best.order)) {
                    best = e;
                }
            }
            if (best != null) {
                return ((ErrorMapper.WithRequest<Object>) best.mapper).map(t, req);
            }
            List<Class<?>> next = new ArrayList<>();
            for (Class<?> c : level) {
                if (c.getSuperclass() != null && seen.add(c.getSuperclass())) {
                    next.add(c.getSuperclass());
                }
                for (Class<?> i : c.getInterfaces()) {
                    if (seen.add(i)) {
                        next.add(i);
                    }
                }
            }
            level = next;
        }
        return null;
    }

    /**
     * Registers a codec for its media type, replacing an earlier one for the same type. Once any
     * codec is registered, {@link Request#body(Class)} answers 415 for a {@code Content-Type} that
     * is neither JSON nor a registered type.
     */
    public synchronized App codec(BodyCodec codec) {
        List<BodyCodec> next = new ArrayList<>(codecs);
        next.removeIf(c -> c.mediaType().equalsIgnoreCase(codec.mediaType()));
        next.add(codec);
        codecs = List.copyOf(next);
        return this;
    }

    /** Serves {@code res.render(name, model)} from {@code .html} templates under {@code root}. */
    public App views(Path root) {
        return views(root, null);
    }

    /**
     * As {@link #views(Path)}, wrapping every page in the template {@code layout}, which prints the
     * page with {@code {{{content}}}}.
     */
    public App views(Path root, String layout) {
        views = new Views(root, layout);
        return this;
    }

    /**
     * As {@link #views(Path, String)} over class-path resources under {@code root} (for example
     * {@code "/views"}) of the context class loader, from exploded classes or a jar; {@code layout}
     * may be null. Templates are read once and cached.
     */
    public App viewsClasspath(String root, String layout) {
        return viewsClasspath(root, layout, Thread.currentThread().getContextClassLoader());
    }

    /** As {@link #viewsClasspath(String, String)} with an explicit class loader. */
    public App viewsClasspath(String root, String layout, ClassLoader loader) {
        views = new Views(Resources.classpath(root, loader), layout);
        return this;
    }

    Views views() {
        return views;
    }

    List<BodyCodec> codecs() {
        return codecs;
    }

    /** OpenAPI 3.1 JSON describing the registered routes and typed contracts. */
    public String openApi() {
        return OpenApi.generateSpecs(routeSpecs(), "Jolt API");
    }

    /** Opt-in introspection: {@code GET /_jolt/routes} and {@code GET /_jolt/openapi.json}. */
    public App exposeRoutes() {
        get("/_jolt/routes", (req, res) -> res.json(routes()));
        get(
                "/_jolt/openapi.json",
                (req, res) ->
                        res.send(openApi().getBytes(StandardCharsets.UTF_8))
                                .header("Content-Type", "application/json; charset=utf-8"));
        return this;
    }

    /** Opt-in agent route map at {@code GET /.well-known/llms.txt}; idempotent. */
    public App exposeAgentMap() {
        return exposeAgentMap("Jolt App", null);
    }

    /**
     * Opt-in agent route map at {@code GET /.well-known/llms.txt} with {@code guard}; idempotent.
     */
    public App exposeAgentMap(Middleware guard) {
        return exposeAgentMap("Jolt App", guard);
    }

    /**
     * Opt-in agent route map at {@code GET /.well-known/llms.txt} with {@code title}; idempotent.
     */
    public App exposeAgentMap(String title) {
        return exposeAgentMap(title, null);
    }

    /**
     * Opt-in agent route map at {@code GET /.well-known/llms.txt} with {@code title} and optional
     * {@code guard}; idempotent.
     */
    public synchronized App exposeAgentMap(String title, Middleware guard) {
        Objects.requireNonNull(title, "title");
        if (agentMapExposed) {
            return this;
        }
        agentMapExposed = true;
        Handler map =
                (req, res) ->
                        res.send(Contracts.llmsTxt(this, title).getBytes(StandardCharsets.UTF_8))
                                .header("Content-Type", "text/plain; charset=utf-8");
        if (guard == null) {
            get("/.well-known/llms.txt", map);
        } else {
            get("/.well-known/llms.txt", guard, map);
        }
        return this;
    }

    /** App-defined counters and gauges, added to {@code /_jolt/metrics} once it is exposed. */
    public AppMetrics metrics() {
        return appMetrics;
    }

    /** As {@link #health(String, Supplier, Duration)} with a 2 second timeout. */
    public App health(String name, Supplier<Boolean> check) {
        return health(name, check, Duration.ofSeconds(2));
    }

    /**
     * Registers a health check for {@code /_jolt/health}. The check passes by returning {@code
     * true}; {@code false}, {@code null}, a throw or exceeding {@code timeout} marks it DOWN. The
     * response never carries error details. Callable before or after {@link #exposeMetrics()} and
     * {@link #listen}.
     *
     * @throws IllegalArgumentException for an invalid name or non-positive timeout
     * @throws IllegalStateException if the name is already registered
     */
    public App health(String name, Supplier<Boolean> check, Duration timeout) {
        health.add(name, check, timeout);
        return this;
    }

    /**
     * Evaluates every registered {@link #health} check now and returns the snapshot; works with or
     * without {@link #exposeMetrics()}.
     */
    public HealthReport healthReport() {
        Health.Report report = health.run();
        return new HealthReport(report.up(), report.checks());
    }

    /**
     * Opt-in monitoring: {@code GET /_jolt/health} ({@code {"status":"UP"}}, or 200 or 503 with
     * {@code checks} once {@link #health} checks exist) and {@code GET /_jolt/metrics} (Prometheus
     * text: request counts by method and status class, latency histogram, connections, streams,
     * body bytes, then the {@link #metrics()} series). Counts the status each client actually
     * received, after error mappers; streams and WebSockets are counted separately and stay out of
     * the latency histogram.
     */
    public App exposeMetrics() {
        return exposeMetrics(null);
    }

    /**
     * As {@link #exposeMetrics()}, with {@code guard} run before {@code /_jolt/metrics}. A second
     * call has no effect, whatever its guard. May be called after {@link #listen}.
     */
    public App exposeMetrics(Middleware guard) {
        if (collector != null) {
            return this;
        }
        Metrics m = new Metrics();
        m.section(tasks::render);
        collector = m;
        get(
                "/_jolt/health",
                (req, res) -> {
                    Health.Report report = health.run();
                    res.status(report.up() ? 200 : 503).json(report.body());
                });
        Handler scrape =
                (req, res) ->
                        res.send(
                                        (m.render() + appMetrics.render())
                                                .getBytes(StandardCharsets.UTF_8))
                                .header("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
        if (guard == null) {
            get("/_jolt/metrics", scrape);
        } else {
            get("/_jolt/metrics", guard, scrape);
        }
        return this;
    }

    /**
     * Runs {@code hook} before {@link #listen} binds the port, in order; a throw aborts {@code
     * listen}. Register before {@code listen}, else {@code IllegalStateException}.
     */
    public App onStart(Runnable hook) {
        return register(hook, null);
    }

    /**
     * Runs {@code hook} on {@link Server#close()} after the server stops accepting and before
     * waiting for in-flight requests to drain, in reverse registration order.
     */
    public App onDraining(Runnable hook) {
        return register(null, Objects.requireNonNull(hook, "hook"), null);
    }

    /**
     * Runs {@code hook} on {@link Server#close()} after in-flight requests drained, in reverse
     * registration order; a failure is logged and the rest still run.
     */
    public App onStop(Runnable hook) {
        return register(null, hook);
    }

    synchronized void onStopIfNotListening(Runnable hook) {
        if (!listening) {
            onStop(hook);
        }
    }

    /**
     * Registers {@code start} and {@code stop} as a pair: if a later start hook fails, {@code stop}
     * runs only when {@code start} completed.
     */
    public App lifecycle(Runnable start, Runnable stop) {
        return register(
                Objects.requireNonNull(start, "start"), Objects.requireNonNull(stop, "stop"));
    }

    /**
     * Runs {@code task} every {@code period} (first run after one period) on a virtual thread from
     * {@link #listen} until {@link Server#close()}. A throw is logged and the schedule goes on; a
     * tick that finds the previous run still going is skipped. Counted as {@code jolt_task_*}
     * series under the name {@code task-N}.
     */
    public App every(Duration period, Runnable task) {
        return every(tasks.nextName(), period, task);
    }

    /** As {@link #every(Duration, Runnable)}, with a stable {@code name} for the metrics label. */
    public App every(String name, Duration period, Runnable task) {
        requirePositive(period, "period");
        return schedule(name, period, period, task);
    }

    /** Names of the tasks registered with {@link #every} and {@link #after}, sorted. */
    public List<String> taskNames() {
        return tasks.names();
    }

    /**
     * Runs the named task once now on the calling thread, whether or not the app is listening.
     * Unknown names throw {@link IllegalArgumentException}; a run already going throws {@link
     * IllegalStateException}; a throw from the task is rethrown.
     */
    public void runTask(String name) {
        tasks.run(name);
    }

    /** Runs {@code task} once, {@code delay} after {@link #listen}, as {@link #every}. */
    public App after(Duration delay, Runnable task) {
        return after(tasks.nextName(), delay, task);
    }

    /** As {@link #after(Duration, Runnable)}, with a stable {@code name} for the metrics label. */
    public App after(String name, Duration delay, Runnable task) {
        Objects.requireNonNull(delay, "delay");
        if (delay.isNegative()) {
            throw new IllegalArgumentException("delay must not be negative");
        }
        return schedule(name, delay, null, task);
    }

    private static void requirePositive(Duration d, String what) {
        Objects.requireNonNull(d, what);
        if (d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException(what + " must be positive");
        }
    }

    synchronized void validateHealth(String name, Supplier<Boolean> check, Duration timeout) {
        health.validate(name, check, timeout);
    }

    synchronized void validateHook(Runnable start, Runnable stop) {
        validateHook(start, null, stop);
    }

    synchronized void validateDrainingHook(Runnable hook) {
        validateHook(null, Objects.requireNonNull(hook, "hook"), null);
    }

    private void validateHook(Runnable start, Runnable draining, Runnable stop) {
        if (listening) {
            throw new IllegalStateException("Lifecycle hooks must be registered before listen()");
        }
        if (start == null && draining == null && stop == null) {
            throw new NullPointerException("hook");
        }
    }

    synchronized void validateEvery(String name, Duration period, Runnable body) {
        requirePositive(period, "period");
        validateSchedule(name, body);
    }

    synchronized void validateAfter(String name, Duration delay, Runnable body) {
        Objects.requireNonNull(delay, "delay");
        if (delay.isNegative()) {
            throw new IllegalArgumentException("delay must not be negative");
        }
        validateSchedule(name, body);
    }

    private void validateSchedule(String name, Runnable body) {
        if (listening) {
            throw new IllegalStateException("Tasks must be registered before listen()");
        }
        tasks.validate(name, body);
    }

    private synchronized App schedule(String name, Duration delay, Duration period, Runnable body) {
        if (listening) {
            throw new IllegalStateException("Tasks must be registered before listen()");
        }
        Tasks.Task t = tasks.add(name, delay, period, body);
        return register(t::start, t::stop);
    }

    private synchronized App register(Runnable start, Runnable stop) {
        return register(start, null, stop);
    }

    private synchronized App register(Runnable start, Runnable draining, Runnable stop) {
        validateHook(start, draining, stop);
        hooks.add(new Server.Hook(start, draining, stop));
        return this;
    }

    /**
     * Starts registered {@code onStart}, {@code lifecycle}, and scheduled task hooks without
     * binding a socket, returning an idempotent {@link AutoCloseable} that stops them in reverse
     * order.
     */
    public synchronized AutoCloseable startLifecycle() {
        if (listening) {
            throw new IllegalStateException("Lifecycle already running via listen()");
        }
        List<Server.Hook> started = Server.startHooks(List.copyOf(hooks));
        listening = true;
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) {
                try {
                    Server.stopHooks(started);
                } finally {
                    synchronized (App.this) {
                        listening = false;
                    }
                }
            }
        };
    }

    /**
     * Starts serving on {@code port} (0 picks a free port) on {@link JoltConfig#bindAddress} and
     * returns immediately.
     */
    public synchronized Server listen(int port) {
        if (listening) {
            throw new IllegalStateException("Already listening");
        }
        listening = true;
        boolean started = false;
        try {
            Server server = Server.start(config, port, dispatcher, List.copyOf(hooks));
            started = true;
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot listen on port " + port, e);
        } finally {
            listening = started;
        }
    }
}
