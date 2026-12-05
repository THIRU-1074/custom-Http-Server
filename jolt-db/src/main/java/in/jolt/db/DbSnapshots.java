package in.jolt.db;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Fast SQLite snapshot, row-level diff and restore for local dev databases. */
public final class DbSnapshots implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(DbSnapshots.class.getName());
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Set<String> EXCLUDED =
            Set.of("jolt_schema_history", "jolt_feature_schema_history");
    private static final int MAX_SAMPLES = 3;
    private static final int MAX_STRING = 200;

    private final Connection conn;
    private final Path dir;

    private DbSnapshots(Connection conn, Path dir) {
        this.conn = conn;
        this.dir = dir;
    }

    /**
     * Opens a dedicated connection to a {@code jdbc:sqlite:} database; snapshots live in {@code
     * snapshotDir}.
     */
    public static DbSnapshots open(String jdbcUrl, Path snapshotDir) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:sqlite:")) {
            throw new IllegalArgumentException("DbSnapshots supports jdbc:sqlite: URLs only");
        }
        if (jdbcUrl.startsWith("jdbc:sqlite::memory:") || jdbcUrl.contains("mode=memory")) {
            throw new IllegalArgumentException("DbSnapshots needs a file database, not in-memory");
        }
        if (snapshotDir == null) {
            throw new IllegalArgumentException("snapshotDir is required");
        }
        try {
            return new DbSnapshots(DriverManager.getConnection(jdbcUrl), snapshotDir);
        } catch (SQLException e) {
            throw new IllegalStateException("cannot open " + jdbcUrl, e);
        }
    }

    /**
     * Copies the current database to {@code <snapshotDir>/<name>.db}, replacing any snapshot of
     * that name.
     */
    public void snapshot(String name) {
        Path file = file(name);
        Path tmp = dir.resolve(name + ".db.tmp-" + Long.toHexString(System.nanoTime()));
        try {
            Files.createDirectories(dir);
            try (PreparedStatement ps = conn.prepareStatement("VACUUM INTO ?")) {
                ps.setString(1, tmp.toAbsolutePath().toString());
                ps.execute();
            }
            try {
                Files.move(
                        tmp,
                        file,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            deleteQuietly(tmp);
            throw new UncheckedIOException(e);
        } catch (SQLException e) {
            deleteQuietly(tmp);
            throw new IllegalStateException("snapshot failed: " + name, e);
        }
        LOG.log(System.Logger.Level.INFO, "snapshot created name={0}", name);
    }

    /** Compares the current database against snapshot {@code since}, row by row. */
    public Diff diff(String since) {
        Path file = existing(since);
        try {
            attach(file);
            try {
                List<TableDiff> out = new ArrayList<>();
                for (String t : union(tables("main"), tables("snap"))) {
                    TableDiff d = diffTable(t);
                    if (d != null) {
                        out.add(d);
                    }
                }
                return new Diff(since, List.copyOf(out));
            } finally {
                detach();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("diff failed: " + since, e);
        }
    }

    /**
     * Makes every user table present in both the database and snapshot {@code name} equal the
     * snapshot's rows.
     */
    public void restore(String name) {
        Path file = existing(name);
        try {
            attach(file);
            try {
                int fk = pragmaInt("foreign_keys");
                exec("PRAGMA foreign_keys = OFF");
                try {
                    conn.setAutoCommit(false);
                    try {
                        Map<String, String> triggers = triggers();
                        for (String trigger : triggers.keySet()) {
                            exec("DROP TRIGGER main." + q(trigger));
                        }
                        Set<String> snap = tables("snap");
                        for (String t : tables("main")) {
                            if (snap.contains(t)) {
                                restoreTable(t);
                            }
                        }
                        for (String ddl : triggers.values()) {
                            exec(ddl);
                        }
                        conn.commit();
                    } catch (SQLException | RuntimeException e) {
                        conn.rollback();
                        throw e;
                    } finally {
                        conn.setAutoCommit(true);
                    }
                } finally {
                    exec("PRAGMA foreign_keys = " + (fk == 0 ? "OFF" : "ON"));
                }
            } finally {
                detach();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("restore failed: " + name, e);
        }
        LOG.log(System.Logger.Level.INFO, "snapshot restored name={0}", name);
    }

    /** Returns the sorted names of existing snapshots. */
    public List<String> names() {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString())
                    .filter(f -> f.endsWith(".db"))
                    .map(f -> f.substring(0, f.length() - 3))
                    .filter(n -> NAME.matcher(n).matches())
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Closes the dedicated connection; snapshot files are kept. */
    @Override
    public void close() {
        try {
            conn.close();
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "close failed: {0}", e.getMessage());
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            LOG.log(
                    System.Logger.Level.WARNING,
                    "could not delete temp snapshot {0}",
                    p.getFileName());
        }
    }

    private Path file(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("snapshot name must match [A-Za-z0-9_-]{1,64}");
        }
        return dir.resolve(name + ".db");
    }

    private Path existing(String name) {
        Path file = file(name);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("unknown snapshot: " + name);
        }
        return file;
    }

    private void attach(Path file) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("ATTACH DATABASE ? AS snap")) {
            ps.setString(1, file.toAbsolutePath().toString());
            ps.execute();
        }
    }

    private void detach() throws SQLException {
        exec("DETACH DATABASE snap");
    }

    private void exec(String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private int pragmaInt(String pragma) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA " + pragma)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static String q(String ident) {
        return '"' + ident.replace("\"", "\"\"") + '"';
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> all = new TreeSet<>(a);
        all.addAll(b);
        return all;
    }

    private Set<String> tables(String schema) throws SQLException {
        Set<String> out = new TreeSet<>();
        try (Statement st = conn.createStatement();
                ResultSet rs =
                        st.executeQuery(
                                "SELECT name FROM "
                                        + schema
                                        + ".sqlite_master WHERE type = 'table'")) {
            while (rs.next()) {
                String n = rs.getString(1);
                if (!n.startsWith("sqlite_") && !EXCLUDED.contains(n)) {
                    out.add(n);
                }
            }
        }
        return out;
    }

    private record Columns(List<String> all, List<String> pk) {}

    private Columns columns(String schema, String table) throws SQLException {
        List<String> all = new ArrayList<>();
        Map<Integer, String> pk = new java.util.TreeMap<>();
        try (Statement st = conn.createStatement();
                ResultSet rs =
                        st.executeQuery("PRAGMA " + schema + ".table_info(" + q(table) + ")")) {
            while (rs.next()) {
                String col = rs.getString("name");
                all.add(col);
                int pos = rs.getInt("pk");
                if (pos > 0) {
                    pk.put(pos, col);
                }
            }
        }
        return new Columns(all, List.copyOf(pk.values()));
    }

    private static List<String> common(Columns current, Columns snap) {
        Set<String> s = new LinkedHashSet<>(snap.all());
        return current.all().stream().filter(s::contains).toList();
    }

    private Map<String, String> triggers() throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Statement st = conn.createStatement();
                ResultSet rs =
                        st.executeQuery(
                                "SELECT name, sql FROM main.sqlite_master WHERE type = 'trigger' AND sql IS NOT NULL")) {
            while (rs.next()) {
                out.put(rs.getString(1), rs.getString(2));
            }
        }
        return out;
    }

    private boolean hasRowid(String schema, String table) {
        try (Statement st = conn.createStatement();
                ResultSet rs =
                        st.executeQuery(
                                "SELECT rowid FROM " + schema + "." + q(table) + " LIMIT 0")) {
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    private void restoreTable(String t) throws SQLException {
        Columns cur = columns("main", t);
        List<String> cols = common(cur, columns("snap", t));
        exec("DELETE FROM main." + q(t));
        if (cols.isEmpty()) {
            return;
        }
        String list = String.join(", ", cols.stream().map(DbSnapshots::q).toList());
        if (cur.pk().isEmpty() && hasRowid("main", t) && hasRowid("snap", t)) {
            exec(
                    "INSERT INTO main."
                            + q(t)
                            + " (rowid, "
                            + list
                            + ") SELECT rowid, "
                            + list
                            + " FROM snap."
                            + q(t));
            return;
        }
        exec("INSERT INTO main." + q(t) + " (" + list + ") SELECT " + list + " FROM snap." + q(t));
    }

    private TableDiff diffTable(String t) throws SQLException {
        Columns cur = columns("main", t);
        Columns old = columns("snap", t);
        boolean inCur = !cur.all().isEmpty();
        boolean inOld = !old.all().isEmpty();
        List<Map<String, Object>> samples = new ArrayList<>();
        if (!inOld || !inCur) {
            String schema = inCur ? "main" : "snap";
            Columns c = inCur ? cur : old;
            String op = inCur ? "added" : "removed";
            int count = count("SELECT count(*) FROM " + schema + "." + q(t));
            if (count == 0) {
                return null;
            }
            sample(
                    samples,
                    op,
                    "SELECT "
                            + select(c.all(), "x")
                            + " FROM "
                            + schema
                            + "."
                            + q(t)
                            + " x LIMIT "
                            + MAX_SAMPLES);
            return inCur
                    ? new TableDiff(t, count, 0, 0, List.copyOf(samples))
                    : new TableDiff(t, 0, count, 0, List.copyOf(samples));
        }
        List<String> cols = common(cur, old);
        List<String> keys =
                !cur.pk().isEmpty() && old.all().containsAll(cur.pk())
                        ? cur.pk()
                        : List.of("rowid");
        String on =
                String.join(
                        " AND ", keys.stream().map(k -> "s." + qk(k) + " IS m." + qk(k)).toList());
        String onRev =
                String.join(
                        " AND ", keys.stream().map(k -> "m." + qk(k) + " IS s." + qk(k)).toList());
        String order = String.join(", ", keys.stream().map(k -> "m." + qk(k)).toList());
        String orderRev = String.join(", ", keys.stream().map(k -> "s." + qk(k)).toList());
        String differs =
                String.join(
                        " OR ", cols.stream().map(c -> "m." + q(c) + " IS NOT s." + q(c)).toList());
        String tm = "main." + q(t);
        String ts = "snap." + q(t);
        int added =
                count(
                        "SELECT count(*) FROM "
                                + tm
                                + " m WHERE NOT EXISTS (SELECT 1 FROM "
                                + ts
                                + " s WHERE "
                                + on
                                + ")");
        int removed =
                count(
                        "SELECT count(*) FROM "
                                + ts
                                + " s WHERE NOT EXISTS (SELECT 1 FROM "
                                + tm
                                + " m WHERE "
                                + onRev
                                + ")");
        int updated =
                differs.isEmpty()
                        ? 0
                        : count(
                                "SELECT count(*) FROM "
                                        + tm
                                        + " m JOIN "
                                        + ts
                                        + " s ON "
                                        + on
                                        + " WHERE "
                                        + differs);
        if (added + removed + updated == 0) {
            return null;
        }
        String mCols = select(cur.all(), "m");
        String sCols = select(old.all(), "s");
        if (added > 0) {
            sample(
                    samples,
                    "added",
                    "SELECT "
                            + mCols
                            + " FROM "
                            + tm
                            + " m WHERE NOT EXISTS (SELECT 1 FROM "
                            + ts
                            + " s WHERE "
                            + on
                            + ") ORDER BY "
                            + order
                            + " LIMIT "
                            + (MAX_SAMPLES - samples.size()));
        }
        if (removed > 0 && samples.size() < MAX_SAMPLES) {
            sample(
                    samples,
                    "removed",
                    "SELECT "
                            + sCols
                            + " FROM "
                            + ts
                            + " s WHERE NOT EXISTS (SELECT 1 FROM "
                            + tm
                            + " m WHERE "
                            + onRev
                            + ") ORDER BY "
                            + orderRev
                            + " LIMIT "
                            + (MAX_SAMPLES - samples.size()));
        }
        if (updated > 0 && samples.size() < MAX_SAMPLES) {
            sample(
                    samples,
                    "updated",
                    "SELECT "
                            + mCols
                            + " FROM "
                            + tm
                            + " m JOIN "
                            + ts
                            + " s ON "
                            + on
                            + " WHERE "
                            + differs
                            + " ORDER BY "
                            + order
                            + " LIMIT "
                            + (MAX_SAMPLES - samples.size()));
        }
        return new TableDiff(t, added, removed, updated, List.copyOf(samples));
    }

    private static String qk(String key) {
        return "rowid".equals(key) ? key : q(key);
    }

    private static String select(List<String> cols, String alias) {
        return String.join(", ", cols.stream().map(c -> alias + "." + q(c)).toList());
    }

    private int count(String sql) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private void sample(List<Map<String, Object>> out, String op, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    row.put(md.getColumnLabel(i), value(rs.getObject(i)));
                }
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("op", op);
                s.put("row", row);
                out.add(s);
            }
        }
    }

    private static Object value(Object v) {
        if (v instanceof String s && s.length() > MAX_STRING) {
            return s.substring(0, MAX_STRING) + "...";
        }
        if (v instanceof byte[] b) {
            return "<blob " + b.length + " bytes>";
        }
        return v;
    }

    /** Row-level differences between the current database and snapshot {@code since}. */
    public record Diff(String since, List<TableDiff> tables) {

        /** Returns true when no table differs. */
        public boolean isEmpty() {
            return tables.isEmpty();
        }

        /** Returns a JSON-ready map with tables sorted by name. */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("since", since);
            m.put("empty", isEmpty());
            m.put("tables", tables.stream().map(TableDiff::toMap).toList());
            return m;
        }
    }

    /** Added, removed and updated row counts for one table, with up to three sample rows. */
    public record TableDiff(
            String table, int added, int removed, int updated, List<Map<String, Object>> samples) {

        /** Returns a JSON-ready map of this table's diff. */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("table", table);
            m.put("added", added);
            m.put("removed", removed);
            m.put("updated", updated);
            m.put("samples", samples);
            return m;
        }
    }
}
