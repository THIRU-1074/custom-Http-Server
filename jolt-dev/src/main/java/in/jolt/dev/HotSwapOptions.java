package in.jolt.dev;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

/** Configuration for {@link HotSwapServer} and {@link Dev#hotSwap(HotSwapOptions)}. */
public final class HotSwapOptions {

    private static final Duration DEFAULT_DEBOUNCE = Duration.ofMillis(150);

    private final String factoryClass;
    private final Path sourceDir;
    private final int port;
    private final String classpath;
    private final Path discoveryFile;
    private final Path tsClientOut;
    private final Path llmsTxtOut;
    private final Duration debounce;
    private final Path resourceDir;
    private final boolean mcpEnabled;
    private final int traceCapacity;
    private final DevPlane plane;

    private HotSwapOptions(
            String factoryClass,
            Path sourceDir,
            int port,
            String classpath,
            Path discoveryFile,
            Path tsClientOut,
            Path llmsTxtOut,
            Duration debounce,
            Path resourceDir,
            boolean mcpEnabled,
            int traceCapacity,
            DevPlane plane) {
        this.factoryClass = factoryClass;
        this.sourceDir = sourceDir;
        this.port = port;
        this.classpath = classpath;
        this.discoveryFile = discoveryFile;
        this.tsClientOut = tsClientOut;
        this.llmsTxtOut = llmsTxtOut;
        this.debounce = debounce;
        this.resourceDir = resourceDir;
        this.mcpEnabled = mcpEnabled;
        this.traceCapacity = traceCapacity;
        this.plane = plane;
    }

    /** Creates options targeting {@code factoryClass} compiled from {@code sourceDir}. */
    public static HotSwapOptions of(String factoryClass, Path sourceDir) {
        if (factoryClass == null || factoryClass.isBlank()) {
            throw new IllegalArgumentException("factoryClass must not be blank");
        }
        Objects.requireNonNull(sourceDir, "sourceDir");
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                0,
                null,
                null,
                null,
                null,
                DEFAULT_DEBOUNCE,
                null,
                false,
                200,
                DevPlane.OFF);
    }

    /** Sets the loopback listen port (0..65535; default 0). */
    public HotSwapOptions port(int port) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be 0..65535, got " + port);
        }
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                port,
                classpath,
                discoveryFile,
                tsClientOut,
                llmsTxtOut,
                debounce,
                resourceDir,
                mcpEnabled,
                traceCapacity,
                plane);
    }

    /** Overrides the compiler classpath; {@code null} uses the current JVM classpath. */
    public HotSwapOptions classpath(String cp) {
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                port,
                cp,
                discoveryFile,
                tsClientOut,
                llmsTxtOut,
                debounce,
                resourceDir,
                mcpEnabled,
                traceCapacity,
                plane);
    }

    /** Sets an optional JSON file atomically updated with server port, pid, and status URLs. */
    public HotSwapOptions discoveryFile(Path file) {
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                port,
                classpath,
                file,
                tsClientOut,
                llmsTxtOut,
                debounce,
                resourceDir,
                mcpEnabled,
                traceCapacity,
                plane);
    }

    /** Sets optional output paths for TypeScript client and {@code llms.txt} contract files. */
    public HotSwapOptions emitContracts(Path tsClient, Path llmsTxt) {
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                port,
                classpath,
                discoveryFile,
                tsClient,
                llmsTxt,
                debounce,
                resourceDir,
                mcpEnabled,
                traceCapacity,
                plane);
    }

    /** Sets the file-watcher debounce window (must be positive; default 150ms). */
    public HotSwapOptions debounce(Duration debounce) {
        Objects.requireNonNull(debounce, "debounce");
        if (debounce.isZero() || debounce.isNegative()) {
            throw new IllegalArgumentException("debounce must be positive");
        }
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                port,
                classpath,
                discoveryFile,
                tsClientOut,
                llmsTxtOut,
                debounce,
                resourceDir,
                mcpEnabled,
                traceCapacity,
                plane);
    }

    public HotSwapOptions resourceDir(Path dir) {
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                port,
                classpath,
                discoveryFile,
                tsClientOut,
                llmsTxtOut,
                debounce,
                dir,
                mcpEnabled,
                traceCapacity,
                plane);
    }

    public HotSwapOptions enableMcp() {
        return enableMcp(true);
    }

    public HotSwapOptions enableMcp(boolean enabled) {
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                port,
                classpath,
                discoveryFile,
                tsClientOut,
                llmsTxtOut,
                debounce,
                resourceDir,
                enabled,
                traceCapacity,
                plane);
    }

    public HotSwapOptions traceCapacity(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("traceCapacity must be >= 1");
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                port,
                classpath,
                discoveryFile,
                tsClientOut,
                llmsTxtOut,
                debounce,
                resourceDir,
                mcpEnabled,
                capacity,
                plane);
    }

    /**
     * Enables {@code /_jolt/dev/state*} snapshot, diff and restore for a {@code jdbc:sqlite:}
     * database; needs {@code jolt-db} on the classpath.
     */
    public HotSwapOptions stateDatabase(String jdbcUrl) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:sqlite:")) {
            throw new IllegalArgumentException("stateDatabase must be a jdbc:sqlite: URL");
        }
        String target = jdbcUrl.substring("jdbc:sqlite:".length()).strip();
        if (target.isEmpty()
                || target.startsWith(":memory:")
                || target.toLowerCase(Locale.ROOT).contains("mode=memory")) {
            throw new IllegalArgumentException("stateDatabase must be a file database, not memory");
        }
        return withPlane(
                new DevPlane(
                        jdbcUrl, plane.clock, plane.tasks, plane.faults, plane.captureCapacity));
    }

    /** Enables {@code /_jolt/dev/clock} to read and shift {@link Dev#clock()}. */
    public HotSwapOptions enableClock() {
        return withPlane(
                new DevPlane(
                        plane.stateDatabase,
                        true,
                        plane.tasks,
                        plane.faults,
                        plane.captureCapacity));
    }

    /** Enables {@code /_jolt/dev/tasks*} to list and run the active app's scheduled tasks. */
    public HotSwapOptions enableTasks() {
        return withPlane(
                new DevPlane(
                        plane.stateDatabase,
                        plane.clock,
                        true,
                        plane.faults,
                        plane.captureCapacity));
    }

    /** Enables {@code /_jolt/dev/faults*} to inject statuses and latency into proxied requests. */
    public HotSwapOptions enableFaults() {
        return withPlane(
                new DevPlane(
                        plane.stateDatabase,
                        plane.clock,
                        plane.tasks,
                        true,
                        plane.captureCapacity));
    }

    /**
     * Keeps the newest {@code capacity} (1..1000) redacted exchanges and enables {@code GET
     * /_jolt/dev/traces/:id/test}; proxied requests then get an {@code X-Request-Id}.
     */
    public HotSwapOptions capture(int capacity) {
        if (capacity < 1 || capacity > 1000) {
            throw new IllegalArgumentException("capture capacity must be 1..1000, got " + capacity);
        }
        return withPlane(
                new DevPlane(
                        plane.stateDatabase, plane.clock, plane.tasks, plane.faults, capacity));
    }

    private HotSwapOptions withPlane(DevPlane next) {
        return new HotSwapOptions(
                factoryClass,
                sourceDir,
                port,
                classpath,
                discoveryFile,
                tsClientOut,
                llmsTxtOut,
                debounce,
                resourceDir,
                mcpEnabled,
                traceCapacity,
                next);
    }

    /** Returns the state database URL, or {@code null} when state endpoints are off. */
    public String stateDatabase() {
        return plane.stateDatabase;
    }

    /** Returns whether {@code /_jolt/dev/clock} is enabled. */
    public boolean clockEnabled() {
        return plane.clock;
    }

    /** Returns whether {@code /_jolt/dev/tasks*} is enabled. */
    public boolean tasksEnabled() {
        return plane.tasks;
    }

    /** Returns whether {@code /_jolt/dev/faults*} is enabled. */
    public boolean faultsEnabled() {
        return plane.faults;
    }

    /** Returns the exchange capture capacity, or 0 when capture is off. */
    public int captureCapacity() {
        return plane.captureCapacity;
    }

    public Path resourceDir() {
        return resourceDir;
    }

    public boolean mcpEnabled() {
        return mcpEnabled;
    }

    public int traceCapacity() {
        return traceCapacity;
    }

    public String factoryClass() {
        return factoryClass;
    }

    public Path sourceDir() {
        return sourceDir;
    }

    public int port() {
        return port;
    }

    public String classpath() {
        return classpath;
    }

    public Path discoveryFile() {
        return discoveryFile;
    }

    public Path tsClientOut() {
        return tsClientOut;
    }

    public Path llmsTxtOut() {
        return llmsTxtOut;
    }

    public Duration debounce() {
        return debounce;
    }

    private record DevPlane(
            String stateDatabase,
            boolean clock,
            boolean tasks,
            boolean faults,
            int captureCapacity) {
        static final DevPlane OFF = new DevPlane(null, false, false, false, 0);
    }
}
