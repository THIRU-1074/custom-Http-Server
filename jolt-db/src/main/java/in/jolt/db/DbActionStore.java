package in.jolt.db;

import in.jolt.ActionStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** JDBC-backed {@link ActionStore} storing async actions and step checkpoints in SQL tables. */
public final class DbActionStore implements ActionStore {

    private static final String SELECT_COLS =
            "id, action_name, status, percent, stage, owner, idempotency_key,"
                    + " input_json, result_json, error, updated_at";

    private static final RowMapper<StoredAction> ACTION_MAPPER =
            rs ->
                    new StoredAction(
                            rs.getString(1),
                            rs.getString(2),
                            rs.getString(3),
                            rs.getInt(4),
                            rs.getString(5),
                            rs.getString(6),
                            rs.getString(7),
                            rs.getString(8),
                            rs.getString(9),
                            rs.getString(10),
                            rs.getLong(11));

    private final Db db;

    private DbActionStore(Db db) {
        this.db = Objects.requireNonNull(db, "db");
    }

    /** Creates the {@code jolt_actions} and {@code jolt_action_steps} tables if absent. */
    public static DbActionStore open(Db db) {
        Objects.requireNonNull(db, "db");
        db.inTransaction(
                TxMode.IMMEDIATE,
                tx -> {
                    tx.update(
                            "create table if not exists jolt_actions ("
                                    + "id varchar(128) primary key,"
                                    + "action_name varchar(255) not null,"
                                    + "status varchar(32) not null,"
                                    + "percent integer not null,"
                                    + "stage varchar(255),"
                                    + "owner varchar(255),"
                                    + "idempotency_key varchar(255),"
                                    + "input_json text,"
                                    + "result_json text,"
                                    + "error text,"
                                    + "updated_at bigint not null)");
                    tx.update(
                            "create table if not exists jolt_action_steps ("
                                    + "action_id varchar(128) not null,"
                                    + "step_name varchar(255) not null,"
                                    + "value_json text,"
                                    + "seq integer not null,"
                                    + "primary key (action_id, step_name))");
                    tx.update(
                            "create index if not exists idx_jolt_actions_idem"
                                    + " on jolt_actions (action_name, owner, idempotency_key)");
                    tx.update(
                            "create index if not exists idx_jolt_actions_running"
                                    + " on jolt_actions (action_name, status)");
                    return null;
                });
        return new DbActionStore(db);
    }

    @Override
    public void save(StoredAction action) {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(action.id(), "id");
        db.inTransaction(
                TxMode.IMMEDIATE,
                tx -> {
                    int updated =
                            tx.update(
                                    "update jolt_actions set action_name = ?, status = ?,"
                                            + " percent = ?, stage = ?, owner = ?,"
                                            + " idempotency_key = ?, input_json = ?,"
                                            + " result_json = ?, error = ?, updated_at = ?"
                                            + " where id = ?",
                                    action.actionName(),
                                    action.status(),
                                    action.percent(),
                                    action.stage(),
                                    action.owner(),
                                    action.idempotencyKey(),
                                    action.inputJson(),
                                    action.resultJson(),
                                    action.error(),
                                    action.updatedAtEpochMs(),
                                    action.id());
                    if (updated == 0) {
                        tx.update(
                                "insert into jolt_actions (id, action_name, status, percent,"
                                        + " stage, owner, idempotency_key, input_json,"
                                        + " result_json, error, updated_at)"
                                        + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                action.id(),
                                action.actionName(),
                                action.status(),
                                action.percent(),
                                action.stage(),
                                action.owner(),
                                action.idempotencyKey(),
                                action.inputJson(),
                                action.resultJson(),
                                action.error(),
                                action.updatedAtEpochMs());
                    }
                    return null;
                });
    }

    @Override
    public Optional<StoredAction> find(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return db.queryOne(
                "select " + SELECT_COLS + " from jolt_actions where id = ?", ACTION_MAPPER, id);
    }

    @Override
    public Optional<StoredAction> findByIdempotencyKey(
            String actionName, String owner, String key) {
        if (actionName == null || key == null) {
            return Optional.empty();
        }
        if (owner == null) {
            return db.queryOne(
                    "select "
                            + SELECT_COLS
                            + " from jolt_actions where action_name = ?"
                            + " and owner is null and idempotency_key = ?",
                    ACTION_MAPPER,
                    actionName,
                    key);
        }
        return db.queryOne(
                "select "
                        + SELECT_COLS
                        + " from jolt_actions where action_name = ?"
                        + " and owner = ? and idempotency_key = ?",
                ACTION_MAPPER,
                actionName,
                owner,
                key);
    }

    @Override
    public void saveStep(StoredStep step) {
        Objects.requireNonNull(step, "step");
        Objects.requireNonNull(step.actionId(), "actionId");
        Objects.requireNonNull(step.stepName(), "stepName");
        db.inTransaction(
                TxMode.IMMEDIATE,
                tx -> {
                    int updated =
                            tx.update(
                                    "update jolt_action_steps set value_json = ?"
                                            + " where action_id = ? and step_name = ?",
                                    step.valueJson(),
                                    step.actionId(),
                                    step.stepName());
                    if (updated == 0) {
                        int nextSeq =
                                tx.queryOne(
                                                "select coalesce(max(seq), 0) + 1"
                                                        + " from jolt_action_steps"
                                                        + " where action_id = ?",
                                                rs -> rs.getInt(1),
                                                step.actionId())
                                        .orElse(1);
                        tx.update(
                                "insert into jolt_action_steps"
                                        + " (action_id, step_name, value_json, seq)"
                                        + " values (?, ?, ?, ?)",
                                step.actionId(),
                                step.stepName(),
                                step.valueJson(),
                                nextSeq);
                    }
                    return null;
                });
    }

    @Override
    public Optional<String> findStep(String actionId, String stepName) {
        if (actionId == null || stepName == null) {
            return Optional.empty();
        }
        return db.queryOne(
                "select value_json from jolt_action_steps where action_id = ? and step_name = ?",
                rs -> rs.getString(1),
                actionId,
                stepName);
    }

    @Override
    public List<String> completedSteps(String actionId) {
        if (actionId == null) {
            return List.of();
        }
        return db.query(
                "select step_name from jolt_action_steps where action_id = ? order by seq asc",
                rs -> rs.getString(1),
                actionId);
    }

    @Override
    public List<StoredAction> findRunning(String actionName) {
        if (actionName == null) {
            return List.of();
        }
        return db.query(
                "select "
                        + SELECT_COLS
                        + " from jolt_actions where action_name = ? and status = 'running'",
                ACTION_MAPPER,
                actionName);
    }

    @Override
    public void prune(long olderThanEpochMs, int maxRetained) {
        db.inTransaction(
                TxMode.IMMEDIATE,
                tx -> {
                    tx.update(
                            "delete from jolt_action_steps where action_id in"
                                    + " (select id from jolt_actions"
                                    + " where status != 'running' and updated_at < ?)",
                            olderThanEpochMs);
                    tx.update(
                            "delete from jolt_actions"
                                    + " where status != 'running' and updated_at < ?",
                            olderThanEpochMs);
                    List<String> finished =
                            tx.query(
                                    "select id from jolt_actions"
                                            + " where status != 'running'"
                                            + " order by updated_at desc",
                                    rs -> rs.getString(1));
                    int keep = Math.max(0, maxRetained);
                    if (finished.size() > keep) {
                        List<Object[]> dropIds = new ArrayList<>(finished.size() - keep);
                        for (int i = keep; i < finished.size(); i++) {
                            dropIds.add(new Object[] {finished.get(i)});
                        }
                        tx.batch("delete from jolt_action_steps where action_id = ?", dropIds);
                        tx.batch("delete from jolt_actions where id = ?", dropIds);
                    }
                    return null;
                });
    }
}
