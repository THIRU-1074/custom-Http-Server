package in.jolt;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Isolated registration context passed to {@link Feature#register(FeatureContext)}. */
public final class FeatureContext {

    private final App app;
    private final String name;
    private final String basePath;
    private final Router router;
    private final Map<Class<?>, ErrorMapper.WithRequest<?>> stagedErrorMappers =
            new LinkedHashMap<>();
    private final List<Runnable> stagedCommits = new ArrayList<>();
    private final Set<String> stagedHealthNames = new HashSet<>();
    private final Set<String> stagedTaskNames = new HashSet<>();
    private final Map<String, Boolean> stagedMetricKinds = new HashMap<>();
    private final Set<String> stagedMetricSeries = new HashSet<>();

    FeatureContext(App app, String name, String basePath, Router router) {
        this.app = app;
        this.name = name;
        this.basePath = basePath;
        this.router = router;
    }

    public String name() {
        return name;
    }

    public String basePath() {
        return basePath;
    }

    /** Dedicated router mounted under {@link #basePath()} once registration succeeds. */
    public Router routes() {
        return router;
    }

    /** Registers a feature-owned exception mapper; throws if another feature owns {@code type}. */
    public <E> FeatureContext onError(Class<E> type, ErrorMapper<E> mapper) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(mapper, "mapper");
        return onError(type, (ErrorMapper.WithRequest<E>) (e, req) -> mapper.map(e));
    }

    /** Registers a request-aware feature-owned exception mapper. */
    public <E> FeatureContext onError(Class<E> type, ErrorMapper.WithRequest<E> mapper) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(mapper, "mapper");
        app.checkFeatureErrorMapper(name, type);
        stagedErrorMappers.put(type, mapper);
        return this;
    }

    /** Registers a health check under {@code <feature>.<checkName>}. */
    public FeatureContext health(String checkName, Supplier<Boolean> check) {
        return health(checkName, check, Duration.ofSeconds(2));
    }

    /** Registers a health check under {@code <feature>.<checkName>} with a custom timeout. */
    public FeatureContext health(String checkName, Supplier<Boolean> check, Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        String fullName = name + "." + requireNonBlank(checkName, "checkName");
        app.validateHealth(fullName, check, timeout);
        if (!stagedHealthNames.add(fullName)) {
            throw new IllegalStateException("Health check already registered: " + fullName);
        }
        stagedCommits.add(() -> app.health(fullName, check, timeout));
        return this;
    }

    /**
     * Registers a counter metric prefixed with {@code <feature>_} ({@code -} replaced by {@code
     * _}).
     */
    public AppMetrics.Counter counter(String metricName, String help) {
        return counter(metricName, help, Map.of());
    }

    /** Registers a labelled counter metric prefixed with {@code <feature>_}. */
    public AppMetrics.Counter counter(String metricName, String help, Map<String, String> labels) {
        String fullName = stageMetric(metricName, help, labels, true);
        Map<String, String> labelsCopy = Map.copyOf(labels);
        AppMetrics.Counter counter = new AppMetrics.Counter();
        stagedCommits.add(() -> app.metrics().counter(fullName, help, labelsCopy, counter));
        return counter;
    }

    /**
     * Registers a gauge metric prefixed with {@code <feature>_} ({@code -} replaced by {@code _}).
     */
    public FeatureContext gauge(String metricName, String help, LongSupplier supplier) {
        return gauge(metricName, help, Map.of(), supplier);
    }

    /** Registers a labelled gauge metric prefixed with {@code <feature>_}. */
    public FeatureContext gauge(
            String metricName, String help, Map<String, String> labels, LongSupplier supplier) {
        Objects.requireNonNull(supplier, "value");
        String fullName = stageMetric(metricName, help, labels, false);
        Map<String, String> labelsCopy = Map.copyOf(labels);
        stagedCommits.add(() -> app.metrics().gauge(fullName, help, labelsCopy, supplier));
        return this;
    }

    public FeatureContext onStart(Runnable hook) {
        app.validateHook(hook, null);
        stagedCommits.add(() -> app.onStart(hook));
        return this;
    }

    /** Registers a pre-drain shutdown hook run before in-flight requests drain. */
    public FeatureContext onDraining(Runnable hook) {
        app.validateDrainingHook(hook);
        stagedCommits.add(() -> app.onDraining(hook));
        return this;
    }

    public FeatureContext onStop(Runnable hook) {
        app.validateHook(null, hook);
        stagedCommits.add(() -> app.onStop(hook));
        return this;
    }

    public FeatureContext lifecycle(Runnable start, Runnable stop) {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(stop, "stop");
        app.validateHook(start, stop);
        stagedCommits.add(() -> app.lifecycle(start, stop));
        return this;
    }

    /** Schedules a repeating task namespaced as {@code <feature>.<taskName>}. */
    public FeatureContext every(String taskName, Duration period, Runnable task) {
        String fullName = name + "." + requireNonBlank(taskName, "taskName");
        app.validateEvery(fullName, period, task);
        if (!stagedTaskNames.add(fullName)) {
            throw new IllegalArgumentException("Duplicate task name " + fullName);
        }
        stagedCommits.add(() -> app.every(fullName, period, task));
        return this;
    }

    /** Schedules a one-shot task namespaced as {@code <feature>.<taskName>}. */
    public FeatureContext after(String taskName, Duration delay, Runnable task) {
        String fullName = name + "." + requireNonBlank(taskName, "taskName");
        app.validateAfter(fullName, delay, task);
        if (!stagedTaskNames.add(fullName)) {
            throw new IllegalArgumentException("Duplicate task name " + fullName);
        }
        stagedCommits.add(() -> app.after(fullName, delay, task));
        return this;
    }

    void commit() {
        for (Runnable r : stagedCommits) {
            r.run();
        }
        for (Map.Entry<Class<?>, ErrorMapper.WithRequest<?>> entry :
                stagedErrorMappers.entrySet()) {
            app.registerFeatureErrorMapper(name, entry.getKey(), entry.getValue());
        }
    }

    private String stageMetric(
            String metricName, String help, Map<String, String> labels, boolean counter) {
        Objects.requireNonNull(labels, "labels");
        String fullName = metricPrefix() + requireNonBlank(metricName, "metricName");
        String formattedLabels = app.metrics().validate(fullName, help, labels, counter);
        Boolean priorKind = stagedMetricKinds.get(fullName);
        if (priorKind != null && priorKind != counter) {
            throw new IllegalStateException(
                    "Metric "
                            + fullName
                            + " is already registered as a "
                            + (priorKind ? "counter" : "gauge"));
        }
        String key = fullName + "\0" + formattedLabels;
        if (!stagedMetricSeries.add(key)) {
            throw new IllegalStateException(
                    "Metric already registered: " + fullName + formattedLabels);
        }
        stagedMetricKinds.put(fullName, counter);
        return fullName;
    }

    private String metricPrefix() {
        return name.replace('-', '_') + "_";
    }

    private static String requireNonBlank(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        return value;
    }
}
