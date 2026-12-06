package in.jolt.dev;

import in.jolt.HttpException;
import in.jolt.HttpStatus;
import in.jolt.db.DbSnapshots;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** The only class touching {@code jolt-db}; loaded only when a state database is configured. */
final class DevState {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final String jdbcUrl;
    private final Path dir;
    private DbSnapshots snapshots;
    private boolean closed;

    DevState(String jdbcUrl, Path dir) {
        try {
            Class.forName("in.jolt.db.DbSnapshots", false, DevState.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            throw new IllegalStateException("stateDatabase requires jolt-db on the classpath", e);
        }
        this.jdbcUrl = jdbcUrl;
        this.dir = dir;
    }

    synchronized Map<String, Object> list() {
        return Map.of("snapshots", open().names());
    }

    synchronized Map<String, Object> snapshot(String name) {
        requireName(name);
        DbSnapshots s = open();
        s.snapshot(name);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("snapshots", s.names());
        return out;
    }

    synchronized Map<String, Object> diff(String since) {
        return requireExisting(since).diff(since).toMap();
    }

    synchronized Map<String, Object> restore(String name) {
        requireExisting(name).restore(name);
        return Map.of("restored", name);
    }

    synchronized void close() {
        closed = true;
        if (snapshots != null) {
            snapshots.close();
            snapshots = null;
        }
    }

    private DbSnapshots requireExisting(String name) {
        requireName(name);
        DbSnapshots s = open();
        List<String> names = s.names();
        if (!names.contains(name)) {
            throw new HttpException(HttpStatus.NOT_FOUND, "Unknown snapshot: " + name);
        }
        return s;
    }

    private DbSnapshots open() {
        if (closed) {
            throw new HttpException(HttpStatus.SERVICE_UNAVAILABLE, "Dev server is closing");
        }
        if (snapshots == null) {
            snapshots = DbSnapshots.open(jdbcUrl, dir);
        }
        return snapshots;
    }

    private static void requireName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new HttpException(
                    HttpStatus.BAD_REQUEST, "Snapshot name must match [A-Za-z0-9_-]{1,64}");
        }
    }
}
