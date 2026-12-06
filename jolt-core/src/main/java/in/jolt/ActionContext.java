package in.jolt;

import in.jolt.ActionStore.StoredStep;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Execution context for an {@link AsyncAction}, providing progress updates and step checkpoints.
 */
public final class ActionContext {

    /** Work unit executed inside {@link #step(String, Class, CheckedSupplier)}. */
    @FunctionalInterface
    public interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    @FunctionalInterface
    interface ProgressSink {
        boolean update(String stage, int percent);
    }

    private final String id;
    private final String owner;
    private final ActionStore store;
    private final Hub<Map<String, Object>> hub;
    private final JsonMapper mapper;
    private final AtomicBoolean cancelled;
    private final ProgressSink progressSink;

    ActionContext(
            String id,
            String owner,
            ActionStore store,
            Hub<Map<String, Object>> hub,
            JsonMapper mapper,
            AtomicBoolean cancelled,
            ProgressSink progressSink) {
        this.id = Objects.requireNonNull(id, "id");
        this.owner = owner;
        this.store = Objects.requireNonNull(store, "store");
        this.hub = Objects.requireNonNull(hub, "hub");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.cancelled = Objects.requireNonNull(cancelled, "cancelled");
        this.progressSink = Objects.requireNonNull(progressSink, "progressSink");
    }

    public String id() {
        return id;
    }

    /** Resolved owner for this action, or {@code null} when owner scoping is not configured. */
    public String owner() {
        return owner;
    }

    public boolean isCancelled() {
        return cancelled.get() || Thread.currentThread().isInterrupted();
    }

    /**
     * Clamps {@code percent} to {@code 0..100}, persists progress while running, and emits an SSE
     * event.
     */
    public void progress(String stage, int percent) {
        int clamped = Math.max(0, Math.min(100, percent));
        if (progressSink.update(stage, clamped)) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("type", "progress");
            event.put("stage", stage);
            event.put("percent", clamped);
            hub.publish(id, Collections.unmodifiableMap(event));
        }
    }

    /**
     * Runs {@code work} once per {@code name} and persists its JSON result; subsequent runs replay
     * the cached value without re-executing {@code work}.
     */
    public <T> T step(String name, Class<T> type, CheckedSupplier<T> work) throws Exception {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Step name must not be blank");
        }
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(work, "work");
        if (isCancelled()) {
            throw new InterruptedException("Action cancelled");
        }
        Optional<String> existing = store.findStep(id, name);
        if (existing.isPresent()) {
            String valueJson = existing.get();
            T cached =
                    (valueJson == null || ("null".equals(valueJson) && !type.isPrimitive()))
                            ? null
                            : mapper.read(valueJson.getBytes(StandardCharsets.UTF_8), type);
            hub.publish(id, Map.of("type", "step_cached", "step", name));
            return cached;
        }
        T value = work.get();
        if (isCancelled()) {
            throw new InterruptedException("Action cancelled");
        }
        String json =
                value == null ? "null" : new String(mapper.write(value), StandardCharsets.UTF_8);
        store.saveStep(new StoredStep(id, name, json));
        hub.publish(id, Map.of("type", "step_done", "step", name));
        return value;
    }
}
