package in.jolt;

import in.jolt.internal.contract.AgentMapEmitter;
import in.jolt.internal.contract.TypeScriptEmitter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Generates zero-drift TypeScript clients and agent route maps from a Jolt {@link App}. */
public final class Contracts {

    private static final String DEFAULT_TITLE = "Jolt App";

    private Contracts() {}

    /** Emits a strict, zero-dependency TypeScript fetch client for {@code app}. */
    public static String typescript(App app) {
        Objects.requireNonNull(app, "app");
        return TypeScriptEmitter.emit(app.routeSpecs());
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
}
