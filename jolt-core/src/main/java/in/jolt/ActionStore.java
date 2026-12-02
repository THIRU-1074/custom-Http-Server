package in.jolt;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Persistence SPI for {@link AsyncAction} state and step checkpoints. */
public interface ActionStore {

    /** Persisted snapshot of one async action execution. */
    record StoredAction(
            String id,
            String actionName,
            String status,
            int percent,
            String stage,
            String owner,
            String idempotencyKey,
            String inputJson,
            String resultJson,
            String error,
            long updatedAtEpochMs) {}

    /** Persisted checkpoint output for one named step of an action. */
    record StoredStep(String actionId, String stepName, String valueJson) {}

    void save(StoredAction action);

    Optional<StoredAction> find(String id);

    Optional<StoredAction> findByIdempotencyKey(String actionName, String owner, String key);

    void saveStep(StoredStep step);

    Optional<String> findStep(String actionId, String stepName);

    List<String> completedSteps(String actionId);

    List<StoredAction> findRunning(String actionName);

    void prune(long olderThanEpochMs, int maxRetained);

    /** Returns a thread-safe in-memory {@link ActionStore}. */
    static ActionStore inMemory() {
        return new InMemory();
    }

    final class InMemory implements ActionStore {

        private record Entry(StoredAction action, long seq) {}

        private final Map<String, Entry> actions = new HashMap<>();
        private final Map<String, Map<String, String>> steps = new HashMap<>();
        private long nextSeq;

        @Override
        public synchronized void save(StoredAction action) {
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(action.id(), "id");
            Entry existing = actions.get(action.id());
            long seq = existing != null ? existing.seq() : nextSeq++;
            actions.put(action.id(), new Entry(action, seq));
        }

        @Override
        public synchronized Optional<StoredAction> find(String id) {
            if (id == null) {
                return Optional.empty();
            }
            Entry e = actions.get(id);
            return e == null ? Optional.empty() : Optional.of(e.action());
        }

        @Override
        public synchronized Optional<StoredAction> findByIdempotencyKey(
                String actionName, String owner, String key) {
            if (actionName == null || key == null) {
                return Optional.empty();
            }
            for (Entry e : actions.values()) {
                StoredAction a = e.action();
                if (Objects.equals(a.actionName(), actionName)
                        && Objects.equals(a.owner(), owner)
                        && Objects.equals(a.idempotencyKey(), key)) {
                    return Optional.of(a);
                }
            }
            return Optional.empty();
        }

        @Override
        public synchronized void saveStep(StoredStep step) {
            Objects.requireNonNull(step, "step");
            Objects.requireNonNull(step.actionId(), "actionId");
            Objects.requireNonNull(step.stepName(), "stepName");
            steps.computeIfAbsent(step.actionId(), k -> new LinkedHashMap<>())
                    .put(step.stepName(), step.valueJson());
        }

        @Override
        public synchronized Optional<String> findStep(String actionId, String stepName) {
            if (actionId == null || stepName == null) {
                return Optional.empty();
            }
            Map<String, String> byStep = steps.get(actionId);
            return byStep == null ? Optional.empty() : Optional.ofNullable(byStep.get(stepName));
        }

        @Override
        public synchronized List<String> completedSteps(String actionId) {
            if (actionId == null) {
                return List.of();
            }
            Map<String, String> byStep = steps.get(actionId);
            return byStep == null ? List.of() : List.copyOf(byStep.keySet());
        }

        @Override
        public synchronized List<StoredAction> findRunning(String actionName) {
            if (actionName == null) {
                return List.of();
            }
            List<StoredAction> running = new ArrayList<>();
            for (Entry e : actions.values()) {
                StoredAction a = e.action();
                if (Objects.equals(a.actionName(), actionName) && "running".equals(a.status())) {
                    running.add(a);
                }
            }
            return List.copyOf(running);
        }

        @Override
        public synchronized void prune(long olderThanEpochMs, int maxRetained) {
            List<String> expired = new ArrayList<>();
            List<Entry> finished = new ArrayList<>();
            for (Entry e : actions.values()) {
                StoredAction a = e.action();
                if (!"running".equals(a.status())) {
                    if (a.updatedAtEpochMs() < olderThanEpochMs) {
                        expired.add(a.id());
                    } else {
                        finished.add(e);
                    }
                }
            }
            for (String id : expired) {
                actions.remove(id);
                steps.remove(id);
            }
            int keep = Math.max(0, maxRetained);
            if (finished.size() > keep) {
                finished.sort(
                        Comparator.comparingLong((Entry e) -> e.action().updatedAtEpochMs())
                                .thenComparingLong(Entry::seq));
                int excess = finished.size() - keep;
                for (int i = 0; i < excess; i++) {
                    String id = finished.get(i).action().id();
                    actions.remove(id);
                    steps.remove(id);
                }
            }
        }
    }
}
