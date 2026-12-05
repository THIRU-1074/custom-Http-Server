package in.jolt;

import in.jolt.internal.contract.AgentMapEmitter;
import in.jolt.internal.contract.TypeScriptEmitter;
import in.jolt.internal.openapi.OpenApi;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Generates zero-drift TypeScript clients, OpenAPI specs, and agent route maps from a Jolt {@link
 * App}.
 */
public final class Contracts {

    private static final String DEFAULT_TITLE = "Jolt App";
    private static final int MAX_DIFF_LINES = 40;

    private Contracts() {}

    /** Emits a strict, zero-dependency TypeScript fetch client for {@code app}. */
    public static String typescript(App app) {
        Objects.requireNonNull(app, "app");
        return TypeScriptEmitter.emit(app.routeSpecs());
    }

    /** Emits an OpenAPI 3.1 JSON specification for {@code app}. */
    public static String openApi(App app) {
        return openApi(app, DEFAULT_TITLE);
    }

    /** Emits an OpenAPI 3.1 JSON specification for {@code app} under {@code title}. */
    public static String openApi(App app, String title) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(title, "title");
        return OpenApi.generateSpecs(app.routeSpecs(), title);
    }

    /** Emits a compact {@code llms.txt} Markdown map of {@code app}'s routes and types. */
    public static String llmsTxt(App app) {
        return llmsTxt(app, DEFAULT_TITLE);
    }

    /** Emits a compact {@code llms.txt} Markdown map of {@code app} under {@code title}. */
    public static String llmsTxt(App app, String title) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(title, "title");
        return AgentMapEmitter.emit(app.routeSpecs(), title);
    }

    /**
     * Writes generated TypeScript and/or {@code llms.txt} contracts to non-null paths if changed;
     * returns {@code true} if any file was created or updated.
     */
    public static boolean write(App app, Path tsOut, Path llmsOut) {
        Objects.requireNonNull(app, "app");
        boolean written = false;
        try {
            if (tsOut != null) {
                written |= writeIfChanged(tsOut, typescript(app));
            }
            if (llmsOut != null) {
                written |= writeIfChanged(llmsOut, llmsTxt(app));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write contract file", e);
        }
        return written;
    }

    /**
     * Verifies that generated TypeScript and/or {@code llms.txt} files on disk match {@code app},
     * throwing {@link AssertionError} with a compact diff on missing files or drift.
     */
    public static void verify(App app, Path tsOut, Path llmsOut) {
        verify(app, tsOut, llmsOut, DEFAULT_TITLE);
    }

    /**
     * Verifies that generated TypeScript and/or {@code llms.txt} files on disk match {@code app}
     * using {@code title}, throwing {@link AssertionError} on missing files or drift.
     */
    public static void verify(App app, Path tsOut, Path llmsOut, String title) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(title, "title");
        try {
            if (tsOut != null) {
                verifyOne(tsOut, typescript(app));
            }
            if (llmsOut != null) {
                verifyOne(llmsOut, llmsTxt(app, title));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read contract file", e);
        }
    }

    /**
     * Verifies that the OpenAPI JSON file at {@code openApiOut} matches {@code app}, throwing
     * {@link AssertionError} on missing file or drift.
     */
    public static void verifyOpenApi(App app, Path openApiOut) {
        verifyOpenApi(app, openApiOut, DEFAULT_TITLE);
    }

    /**
     * Verifies that the OpenAPI JSON file at {@code openApiOut} matches {@code app} under {@code
     * title}, throwing {@link AssertionError} on missing file or drift.
     */
    public static void verifyOpenApi(App app, Path openApiOut, String title) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(openApiOut, "openApiOut");
        Objects.requireNonNull(title, "title");
        try {
            verifyOne(openApiOut, openApi(app, title));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read contract file", e);
        }
    }

    private static boolean writeIfChanged(Path path, String content) throws IOException {
        if (Files.exists(path) && Files.readString(path, StandardCharsets.UTF_8).equals(content)) {
            return false;
        }
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
        return true;
    }

    private static void verifyOne(Path path, String actual) throws IOException {
        String normActual = normalizeNewlines(actual);
        List<String> actualLines = splitLines(normActual);
        if (!Files.exists(path)) {
            throw new AssertionError(
                    "Contract file missing: "
                            + path
                            + " (expected "
                            + actualLines.size()
                            + " lines)");
        }
        String normExpected = normalizeNewlines(Files.readString(path, StandardCharsets.UTF_8));
        if (normExpected.equals(normActual)) {
            return;
        }
        List<String> expectedLines = splitLines(normExpected);
        throw new AssertionError(
                "Contract drift detected in "
                        + path
                        + ":\n"
                        + formatDiff(expectedLines, actualLines));
    }

    private static String normalizeNewlines(String value) {
        return value.replace("\r\n", "\n");
    }

    private static List<String> splitLines(String normalized) {
        return Arrays.asList(normalized.split("\n", -1));
    }

    private static String formatDiff(List<String> diskLines, List<String> liveLines) {
        StringBuilder sb = new StringBuilder();
        int max = Math.max(diskLines.size(), liveLines.size());
        int[] counts = new int[2];
        for (int i = 0; i < max; i++) {
            String disk = i < diskLines.size() ? diskLines.get(i) : null;
            String live = i < liveLines.size() ? liveLines.get(i) : null;
            if (Objects.equals(disk, live)) {
                continue;
            }
            int lineNo = i + 1;
            appendDiffLine(sb, '-', lineNo, disk, counts);
            appendDiffLine(sb, '+', lineNo, live, counts);
        }
        if (counts[1] > 0) {
            sb.append("\n... (").append(counts[1]).append(" more lines differ)");
        }
        return sb.toString();
    }

    private static void appendDiffLine(
            StringBuilder sb, char sign, int lineNo, String text, int[] counts) {
        if (text == null) {
            return;
        }
        if (counts[0] < MAX_DIFF_LINES) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(sign).append(' ').append(lineNo).append(": ").append(text);
            counts[0]++;
        } else {
            counts[1]++;
        }
    }
}
