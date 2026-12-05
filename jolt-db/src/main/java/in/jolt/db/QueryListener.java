package in.jolt.db;

/** Callback notified after a parameterized SQL statement completes or fails. */
@FunctionalInterface
public interface QueryListener {
    void onQuery(QueryEvent event);
}
