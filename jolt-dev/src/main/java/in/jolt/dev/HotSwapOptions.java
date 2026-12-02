package in.jolt.dev;

import java.nio.file.Path;
import java.time.Duration;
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

    private HotSwapOptions(
            String factoryClass,
            Path sourceDir,
            int port,
            String classpath,
            Path discoveryFile,
            Path tsClientOut,
            Path llmsTxtOut,
            Duration debounce) {
        this.factoryClass = factoryClass;
        this.sourceDir = sourceDir;
        this.port = port;
        this.classpath = classpath;
        this.discoveryFile = discoveryFile;
        this.tsClientOut = tsClientOut;
        this.llmsTxtOut = llmsTxtOut;
        this.debounce = debounce;
    }

    /** Creates options targeting {@code factoryClass} compiled from {@code sourceDir}. */
    public static HotSwapOptions of(String factoryClass, Path sourceDir) {
        if (factoryClass == null || factoryClass.isBlank()) {
            throw new IllegalArgumentException("factoryClass must not be blank");
        }
        Objects.requireNonNull(sourceDir, "sourceDir");
        return new HotSwapOptions(
                factoryClass, sourceDir, 0, null, null, null, null, DEFAULT_DEBOUNCE);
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
                debounce);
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
                debounce);
    }

    /** Sets an optional JSON file atomically updated with server port, pid, and status URLs. */
    public HotSwapOptions discoveryFile(Path file) {
        return new HotSwapOptions(
                factoryClass, sourceDir, port, classpath, file, tsClientOut, llmsTxtOut, debounce);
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
                debounce);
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
                debounce);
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
}
