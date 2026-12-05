package in.jolt.db;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Applies {@code V<number>__<name>.sql} files in numeric order, each in its own transaction, and
 * records them in {@code jolt_schema_history}. A file may hold several statements separated by
 * semicolons outside quotes, {@code $$} or {@code $tag$} bodies and comments; a line {@code --
 * jolt:delimiter //} changes the separator, which triggers and procedures need. Backslash escapes
 * and {@code #} comments are not interpreted: double the quote instead. Migration files are trusted
 * static SQL, so each statement runs as a plain {@code Statement} and a literal {@code ?} is not a
 * parameter; this is the one place jolt-db does not bind parameters.
 */
public final class Migrations {

    /** A migration applied by this run. */
    public record Applied(long version, String name) {}

    /** A migration recorded in history as successfully applied. */
    public record AppliedMigration(long version, String name, String checksum, String appliedAt) {}

    /** A migration script present in sources that has not been recorded in history. */
    public record PendingMigration(long version, String name, String file) {}

    /**
     * A checksum mismatch or incomplete migration in history. {@code expectedChecksum} is the
     * recorded DB checksum; {@code actualChecksum} is the current script checksum or {@code
     * "FAILED"} for an incomplete history row.
     */
    public record ChecksumMismatch(
            long version, String name, String expectedChecksum, String actualChecksum) {}

    /** Read-only snapshot of applied, pending, and mismatched migrations. */
    public record MigrationStatus(
            List<AppliedMigration> applied,
            List<PendingMigration> pending,
            List<ChecksumMismatch> mismatches) {

        public MigrationStatus {
            applied = List.copyOf(applied);
            pending = List.copyOf(pending);
            mismatches = List.copyOf(mismatches);
        }

        /** Returns {@code true} when no migrations are pending and no mismatches exist. */
        public boolean isUpToDate() {
            return pending.isEmpty() && mismatches.isEmpty();
        }

        /** Returns {@code true} when no checksum mismatches or failed history rows exist. */
        public boolean isValid() {
            return mismatches.isEmpty();
        }
    }

    private record Source(String file, byte[] bytes) {}

    private record Script(long version, String name, String file, String sql, String checksum) {}

    private static final String CORE_TABLE = "jolt_schema_history";
    private static final String FEATURE_TABLE = "jolt_feature_schema_history";
    private static final Pattern FILE = Pattern.compile("V(\\d{1,18})__(.+)\\.sql");
    private static final Pattern NAMESPACE = Pattern.compile("[a-z][a-z0-9_-]{0,63}");
    private static final String DELIMITER = "-- jolt:delimiter";
    private static final Pattern DOLLAR = Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]*)?\\$");
    private static final Object[] NO_ARGS = new Object[0];

    /** How long a run waits for another runner's lock, 30 seconds. */
    public static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofSeconds(30);

    private Migrations() {}

    /** Applies the pending migrations found in {@code dir} and returns them in order. */
    public static List<Applied> run(Db db, Path dir) {
        return run(db, dir, DEFAULT_LOCK_TIMEOUT);
    }

    /** Like {@link #run(Db, Path)}, waiting up to {@code lockTimeout} for another runner. */
    public static List<Applied> run(Db db, Path dir, Duration lockTimeout) {
        return apply(db, null, readDirectory(dir), lockTimeout);
    }

    /** Applies the pending migrations found in {@code dir} for {@code namespace}. */
    public static List<Applied> runNamespace(Db db, String namespace, Path dir) {
        return runNamespace(db, namespace, dir, DEFAULT_LOCK_TIMEOUT);
    }

    /**
     * Like {@link #runNamespace(Db, String, Path)}, waiting up to {@code lockTimeout} for another
     * runner.
     */
    public static List<Applied> runNamespace(
            Db db, String namespace, Path dir, Duration lockTimeout) {
        validateNamespace(namespace);
        return apply(db, namespace, readDirectory(dir), lockTimeout);
    }

    /** Applies the pending migrations in a classpath folder, directory or jar. */
    public static List<Applied> runClasspath(Db db, String folder) {
        return runClasspath(db, folder, DEFAULT_LOCK_TIMEOUT);
    }

    /** Like {@link #runClasspath(Db, String)}, waiting up to {@code lockTimeout}. */
    public static List<Applied> runClasspath(Db db, String folder, Duration lockTimeout) {
        return apply(db, null, readClasspath(folder), lockTimeout);
    }

    /** Applies the pending migrations in a classpath folder for {@code namespace}. */
    public static List<Applied> runClasspathNamespace(Db db, String namespace, String folder) {
        return runClasspathNamespace(db, namespace, folder, DEFAULT_LOCK_TIMEOUT);
    }

    /**
     * Like {@link #runClasspathNamespace(Db, String, String)}, waiting up to {@code lockTimeout}.
     */
    public static List<Applied> runClasspathNamespace(
            Db db, String namespace, String folder, Duration lockTimeout) {
        validateNamespace(namespace);
        return apply(db, namespace, readClasspath(folder), lockTimeout);
    }

    /** Records directory migrations up to {@code maxVersion} as applied without running SQL. */
    public static List<Applied> baseline(Db db, Path dir, long maxVersion) {
        return baseline(db, dir, maxVersion, DEFAULT_LOCK_TIMEOUT);
    }

    /** Like {@link #baseline(Db, Path, long)}, waiting up to {@code lockTimeout}. */
    public static List<Applied> baseline(Db db, Path dir, long maxVersion, Duration lockTimeout) {
        validateMaxVersion(maxVersion);
        return baseline(db, null, readDirectory(dir), maxVersion, lockTimeout);
    }

    /** Records classpath migrations up to {@code maxVersion} as applied without running SQL. */
    public static List<Applied> baselineClasspath(Db db, String folder, long maxVersion) {
        return baselineClasspath(db, folder, maxVersion, DEFAULT_LOCK_TIMEOUT);
    }

    /** Like {@link #baselineClasspath(Db, String, long)}, waiting up to {@code lockTimeout}. */
    public static List<Applied> baselineClasspath(
            Db db, String folder, long maxVersion, Duration lockTimeout) {
        validateMaxVersion(maxVersion);
        return baseline(db, null, readClasspath(folder), maxVersion, lockTimeout);
    }

    /** Records namespaced directory migrations up to {@code maxVersion} without running SQL. */
    public static List<Applied> baselineNamespace(
            Db db, String namespace, Path dir, long maxVersion) {
        return baselineNamespace(db, namespace, dir, maxVersion, DEFAULT_LOCK_TIMEOUT);
    }

    /**
     * Like {@link #baselineNamespace(Db, String, Path, long)}, waiting up to {@code lockTimeout}.
     */
    public static List<Applied> baselineNamespace(
            Db db, String namespace, Path dir, long maxVersion, Duration lockTimeout) {
        validateNamespace(namespace);
        validateMaxVersion(maxVersion);
        return baseline(db, namespace, readDirectory(dir), maxVersion, lockTimeout);
    }

    /** Records namespaced classpath migrations up to {@code maxVersion} without running SQL. */
    public static List<Applied> baselineClasspathNamespace(
            Db db, String namespace, String folder, long maxVersion) {
        return baselineClasspathNamespace(db, namespace, folder, maxVersion, DEFAULT_LOCK_TIMEOUT);
    }

    /**
     * Like {@link #baselineClasspathNamespace(Db, String, String, long)}, waiting up to {@code
     * lockTimeout}.
     */
    public static List<Applied> baselineClasspathNamespace(
            Db db, String namespace, String folder, long maxVersion, Duration lockTimeout) {
        validateNamespace(namespace);
        validateMaxVersion(maxVersion);
        return baseline(db, namespace, readClasspath(folder), maxVersion, lockTimeout);
    }

    /** Returns a read-only migration status snapshot for {@code dir}. */
    public static MigrationStatus status(Db db, Path dir) {
        return statusOf(db, null, parse(readDirectory(dir)));
    }

    /** Returns a read-only migration status snapshot for a classpath folder. */
    public static MigrationStatus statusClasspath(Db db, String folder) {
        return statusOf(db, null, parse(readClasspath(folder)));
    }

    /** Returns a read-only migration status snapshot for {@code dir} under {@code namespace}. */
    public static MigrationStatus statusNamespace(Db db, String namespace, Path dir) {
        validateNamespace(namespace);
        return statusOf(db, namespace, parse(readDirectory(dir)));
    }

    /**
     * Returns a read-only migration status snapshot for a classpath folder under {@code namespace}.
     */
    public static MigrationStatus statusClasspathNamespace(Db db, String namespace, String folder) {
        validateNamespace(namespace);
        return statusOf(db, namespace, parse(readClasspath(folder)));
    }

    /** Validates script names, SQL block/quote syntax, and DB history in {@code dir}. */
    public static MigrationStatus validate(Db db, Path dir) {
        return validate(db, null, readDirectory(dir));
    }

    /** Validates script names, SQL block/quote syntax, and DB history on the classpath. */
    public static MigrationStatus validateClasspath(Db db, String folder) {
        return validate(db, null, readClasspath(folder));
    }

    /**
     * Validates script names, SQL block/quote syntax, and DB history in {@code dir} for {@code
     * namespace}.
     */
    public static MigrationStatus validateNamespace(Db db, String namespace, Path dir) {
        validateNamespace(namespace);
        return validate(db, namespace, readDirectory(dir));
    }

    /**
     * Validates script names, SQL block/quote syntax, and DB history on the classpath for {@code
     * namespace}.
     */
    public static MigrationStatus validateClasspathNamespace(
            Db db, String namespace, String folder) {
        validateNamespace(namespace);
        return validate(db, namespace, readClasspath(folder));
    }

    private static void validateMaxVersion(long maxVersion) {
        if (maxVersion < 0) {
            throw new IllegalArgumentException("maxVersion must not be negative: " + maxVersion);
        }
    }

    private static void validateNamespace(String namespace) {
        if (namespace == null || !NAMESPACE.matcher(namespace).matches()) {
            throw new IllegalArgumentException(
                    "Invalid migration namespace (must match ^[a-z][a-z0-9_-]{0,63}$): "
                            + namespace);
        }
    }

    private static List<Source> readDirectory(Path dir) {
        List<Source> sources = new ArrayList<>();
        try (var files = Files.list(dir)) {
            for (Path p : files.toList()) {
                if (Files.isRegularFile(p)) {
                    sources.add(new Source(p.getFileName().toString(), Files.readAllBytes(p)));
                }
            }
        } catch (IOException e) {
            throw new DbException("cannot read migrations in " + dir + ": " + e.getMessage(), e);
        }
        return sources;
    }

    private static List<Source> readClasspath(String folder) {
        String base = folder.replaceAll("^/+|/+$", "");
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) loader = Migrations.class.getClassLoader();
        List<Source> sources = new ArrayList<>();
        Set<Path> jars = new HashSet<>();
        try {
            var urls = loader.getResources(base);
            while (urls.hasMoreElements()) readUrl(urls.nextElement(), base, sources, jars);
            for (Path jar : jarRoots(loader)) {
                if (jars.add(jar)) readJar(jar, base, sources);
            }
        } catch (IOException | URISyntaxException e) {
            throw new DbException("cannot read migrations in " + folder + ": " + e.getMessage(), e);
        }
        if (sources.isEmpty()) {
            throw new DbException("no migrations on the classpath in " + folder);
        }
        return sources;
    }

    private static void readUrl(URL url, String base, List<Source> out, Set<Path> jars)
            throws IOException, URISyntaxException {
        switch (url.getProtocol()) {
            case "jar" -> {
                JarURLConnection conn = (JarURLConnection) url.openConnection();
                URL file = conn.getJarFileURL();
                if (!file.getProtocol().equals("file")) {
                    throw new IllegalArgumentException(
                            "unsupported classpath scheme: " + file.getProtocol());
                }
                Path jar = Path.of(file.toURI());
                if (jars.add(jar)) readJar(jar, base, out);
            }
            case "file" -> {
                try (var files = Files.list(Path.of(url.toURI()))) {
                    for (Path p : files.toList()) {
                        if (Files.isRegularFile(p)) {
                            out.add(new Source(p.getFileName().toString(), Files.readAllBytes(p)));
                        }
                    }
                }
            }
            default ->
                    throw new IllegalArgumentException(
                            "unsupported classpath scheme: " + url.getProtocol());
        }
    }

    private static void readJar(Path path, String base, List<Source> out) throws IOException {
        try (JarFile jar = new JarFile(path.toFile())) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                String n = e.getName();
                if (e.isDirectory() || !n.startsWith(base + "/")) continue;
                String rest = n.substring(base.length() + 1);
                if (rest.indexOf('/') >= 0) continue;
                try (InputStream in = jar.getInputStream(e)) {
                    out.add(new Source(rest, in.readAllBytes()));
                }
            }
        }
    }

    private static Set<Path> jarRoots(ClassLoader loader) throws URISyntaxException {
        Set<Path> roots = new LinkedHashSet<>();
        for (ClassLoader cl = loader; cl != null; cl = cl.getParent()) {
            if (cl instanceof URLClassLoader u) {
                for (URL url : u.getURLs()) {
                    if (url.getProtocol().equals("file")) roots.add(Path.of(url.toURI()));
                }
            }
            if (cl == ClassLoader.getSystemClassLoader()) {
                for (String entry :
                        System.getProperty("java.class.path", "").split(File.pathSeparator)) {
                    if (!entry.isEmpty()) roots.add(Path.of(entry).toAbsolutePath());
                }
            }
        }
        roots.removeIf(p -> !p.toString().endsWith(".jar") || !Files.isRegularFile(p));
        return roots;
    }

    private record HistoryRow(
            long version, String name, String checksum, boolean success, String appliedAt) {}

    private static final RowMapper<HistoryRow> HISTORY_ROW =
            rs ->
                    new HistoryRow(
                            rs.getLong(1),
                            rs.getString(2),
                            rs.getString(3),
                            rs.getBoolean(4),
                            rs.getString(5));

    private static String historyTable(String namespace) {
        return namespace == null ? CORE_TABLE : FEATURE_TABLE;
    }

    private static void ensureHistoryTable(Db db, String namespace) {
        if (namespace == null) {
            db.update(
                    "create table if not exists jolt_schema_history(version bigint primary key,"
                            + " name varchar(255) not null, checksum varchar(64) not null,"
                            + " success boolean not null, applied_at varchar(40) not null)");
        } else {
            db.update(
                    "create table if not exists jolt_feature_schema_history(namespace"
                            + " varchar(128) not null, version bigint not null, name varchar(255)"
                            + " not null, checksum varchar(64) not null, success boolean not"
                            + " null, applied_at varchar(40) not null, primary key (namespace,"
                            + " version))");
        }
    }

    private static List<HistoryRow> loadHistory(Db db, String namespace) {
        return namespace == null
                ? db.query(
                        "select version, name, checksum, success, applied_at from"
                                + " jolt_schema_history order by version",
                        HISTORY_ROW)
                : db.query(
                        "select version, name, checksum, success, applied_at from"
                                + " jolt_feature_schema_history where namespace = ? order by"
                                + " version",
                        HISTORY_ROW,
                        namespace);
    }

    private static List<HistoryRow> loadHistory(Connection c, String namespace)
            throws SQLException {
        return namespace == null
                ? Jdbc.query(
                        c,
                        0,
                        "select version, name, checksum, success, applied_at from"
                                + " jolt_schema_history order by version",
                        HISTORY_ROW,
                        NO_ARGS)
                : Jdbc.query(
                        c,
                        0,
                        "select version, name, checksum, success, applied_at from"
                                + " jolt_feature_schema_history where namespace = ? order by"
                                + " version",
                        HISTORY_ROW,
                        new Object[] {namespace});
    }

    private static Optional<HistoryRow> findHistoryRow(Connection c, String namespace, long version)
            throws SQLException {
        return namespace == null
                ? Jdbc.queryOne(
                        c,
                        0,
                        "select version, name, checksum, success, applied_at from"
                                + " jolt_schema_history where version = ?",
                        HISTORY_ROW,
                        new Object[] {version})
                : Jdbc.queryOne(
                        c,
                        0,
                        "select version, name, checksum, success, applied_at from"
                                + " jolt_feature_schema_history where namespace = ? and version"
                                + " = ?",
                        HISTORY_ROW,
                        new Object[] {namespace, version});
    }

    private static void insertHistoryRow(Connection c, String namespace, Script s, boolean success)
            throws SQLException {
        String appliedAt = Instant.now().toString();
        if (namespace == null) {
            Jdbc.update(
                    c,
                    0,
                    "insert into jolt_schema_history(version, name, checksum, success, applied_at)"
                            + " values (?, ?, ?, ?, ?)",
                    new Object[] {s.version(), s.name(), s.checksum(), success, appliedAt});
        } else {
            Jdbc.update(
                    c,
                    0,
                    "insert into jolt_feature_schema_history(namespace, version, name, checksum,"
                            + " success, applied_at) values (?, ?, ?, ?, ?, ?)",
                    new Object[] {
                        namespace, s.version(), s.name(), s.checksum(), success, appliedAt
                    });
        }
    }

    private static void markHistorySuccess(Connection c, String namespace, long version)
            throws SQLException {
        if (namespace == null) {
            Jdbc.update(
                    c,
                    0,
                    "update jolt_schema_history set success = ? where version = ?",
                    new Object[] {true, version});
        } else {
            Jdbc.update(
                    c,
                    0,
                    "update jolt_feature_schema_history set success = ? where namespace = ? and"
                            + " version = ?",
                    new Object[] {true, namespace, version});
        }
    }

    private static List<Applied> apply(
            Db db, String namespace, List<Source> sources, Duration lockTimeout) {
        List<Script> scripts = parse(sources);
        ensureHistoryTable(db, namespace);
        TreeMap<Long, HistoryRow> applied = new TreeMap<>();
        for (HistoryRow row : loadHistory(db, namespace)) {
            if (!row.success()) throw partial(row.version());
            applied.put(row.version(), row);
        }
        long latest = applied.isEmpty() ? -1 : applied.lastKey();
        List<Applied> done = new ArrayList<>();
        for (Script s : scripts) {
            HistoryRow known = applied.get(s.version());
            if (known != null) {
                if (!known.checksum().equals(s.checksum())) throw changed(s);
                continue;
            }
            if (s.version() < latest) {
                throw new DbException(
                        "migration "
                                + s.file()
                                + " is out of order: version "
                                + latest
                                + " is already applied");
            }
            if (applyOne(db, namespace, s, lockTimeout)) {
                done.add(new Applied(s.version(), s.name()));
            }
        }
        return done;
    }

    private static List<Applied> baseline(
            Db db, String namespace, List<Source> sources, long maxVersion, Duration lockTimeout) {
        List<Script> scripts = parse(sources);
        ensureHistoryTable(db, namespace);
        return db.transact(
                TxMode.IMMEDIATE,
                lockTimeout,
                c -> {
                    TreeMap<Long, HistoryRow> existing = new TreeMap<>();
                    for (HistoryRow row : loadHistory(c, namespace)) {
                        if (!row.success()) throw partial(row.version());
                        existing.put(row.version(), row);
                    }
                    List<Applied> done = new ArrayList<>();
                    for (Script s : scripts) {
                        if (s.version() > maxVersion) continue;
                        HistoryRow known = existing.get(s.version());
                        if (known != null) {
                            if (!known.checksum().equals(s.checksum())) throw changed(s);
                            continue;
                        }
                        insertHistoryRow(c, namespace, s, true);
                        done.add(new Applied(s.version(), s.name()));
                    }
                    return done;
                });
    }

    private static MigrationStatus statusOf(Db db, String namespace, List<Script> scripts) {
        if (!db.tableExists(historyTable(namespace))) {
            List<PendingMigration> pending = new ArrayList<>(scripts.size());
            for (Script s : scripts) {
                pending.add(new PendingMigration(s.version(), s.name(), s.file()));
            }
            return new MigrationStatus(List.of(), pending, List.of());
        }
        List<AppliedMigration> applied = new ArrayList<>();
        List<PendingMigration> pending = new ArrayList<>();
        List<ChecksumMismatch> mismatches = new ArrayList<>();
        TreeMap<Long, HistoryRow> byVersion = new TreeMap<>();
        for (HistoryRow row : loadHistory(db, namespace)) {
            byVersion.put(row.version(), row);
            if (row.success()) {
                applied.add(
                        new AppliedMigration(
                                row.version(), row.name(), row.checksum(), row.appliedAt()));
            } else {
                mismatches.add(
                        new ChecksumMismatch(row.version(), row.name(), row.checksum(), "FAILED"));
            }
        }
        for (Script s : scripts) {
            HistoryRow row = byVersion.get(s.version());
            if (row == null) {
                pending.add(new PendingMigration(s.version(), s.name(), s.file()));
            } else if (row.success() && !row.checksum().equals(s.checksum())) {
                mismatches.add(
                        new ChecksumMismatch(s.version(), s.name(), row.checksum(), s.checksum()));
            }
        }
        return new MigrationStatus(applied, pending, mismatches);
    }

    private static MigrationStatus validate(Db db, String namespace, List<Source> sources) {
        List<Script> scripts = parse(sources);
        for (Script s : scripts) validateSqlSyntax(s);
        MigrationStatus status = statusOf(db, namespace, scripts);
        for (ChecksumMismatch m : status.mismatches()) {
            if ("FAILED".equals(m.actualChecksum())) throw partial(m.version());
        }
        if (!status.mismatches().isEmpty()) {
            ChecksumMismatch m = status.mismatches().getFirst();
            throw new DbException(
                    "migration V"
                            + m.version()
                            + "__"
                            + m.name()
                            + ".sql checksum mismatch: expected "
                            + m.expectedChecksum()
                            + " but got "
                            + m.actualChecksum());
        }
        long latest =
                status.applied().stream().mapToLong(AppliedMigration::version).max().orElse(-1L);
        for (PendingMigration p : status.pending()) {
            if (p.version() < latest) {
                throw new DbException(
                        "migration "
                                + p.file()
                                + " is out of order: version "
                                + latest
                                + " is already applied");
            }
        }
        return status;
    }

    private static boolean applyOne(Db db, String namespace, Script s, Duration lockTimeout) {
        return db.transact(
                TxMode.IMMEDIATE,
                lockTimeout,
                c -> {
                    Optional<HistoryRow> other = findHistoryRow(c, namespace, s.version());
                    if (other.isPresent()) {
                        if (!other.get().success()) throw partial(s.version());
                        if (!other.get().checksum().equals(s.checksum())) throw changed(s);
                        return false;
                    }
                    insertHistoryRow(c, namespace, s, false);
                    try {
                        for (String statement : split(s.sql())) Jdbc.execute(c, statement);
                    } catch (SQLException e) {
                        throw new DbException(
                                "migration " + s.file() + " failed: " + e.getMessage(), e);
                    }
                    markHistorySuccess(c, namespace, s.version());
                    return true;
                });
    }

    private static DbException partial(long version) {
        return new DbException(
                "migration V"
                        + version
                        + " failed earlier and left a partial state; repair manually, then delete"
                        + " the history row");
    }

    private static DbException changed(Script s) {
        return new DbException(
                "migration "
                        + s.file()
                        + " changed after it was applied; add a new version instead");
    }

    private static List<Script> parse(List<Source> sources) {
        TreeMap<Long, Script> byVersion = new TreeMap<>();
        for (Source src : sources) {
            if (!src.file().endsWith(".sql")) continue;
            Matcher m = FILE.matcher(src.file());
            if (!m.matches()) {
                throw new DbException(
                        "bad migration name " + src.file() + ", expected V<number>__<name>.sql");
            }
            long version = Long.parseLong(m.group(1));
            String text = normalize(new String(src.bytes(), StandardCharsets.UTF_8));
            Script script = new Script(version, m.group(2), src.file(), text, checksum(text));
            Script clash = byVersion.putIfAbsent(version, script);
            if (clash != null
                    && !(clash.name().equals(script.name())
                            && clash.checksum().equals(script.checksum()))) {
                throw new DbException(
                        "duplicate version "
                                + version
                                + ": "
                                + clash.file()
                                + " and "
                                + src.file());
            }
        }
        return new ArrayList<>(byVersion.values());
    }

    static String normalize(String text) {
        String s = text.startsWith("﻿") ? text.substring(1) : text;
        return s.replace("\r\n", "\n").replace('\r', '\n').stripTrailing();
    }

    static String checksum(String text) {
        try {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static List<String> split(String sql) {
        List<String> out = new ArrayList<>();
        scan(sql, null, out);
        return out;
    }

    private static void validateSqlSyntax(Script s) {
        scan(s.sql(), s.file(), null);
    }

    private static void scan(String sql, String validateFile, List<String> out) {
        StringBuilder cur = out == null ? null : new StringBuilder();
        String delimiter = ";";
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char ch = sql.charAt(i);
            if ((i == 0 || sql.charAt(i - 1) == '\n') && sql.startsWith(DELIMITER, i)) {
                int eol = sql.indexOf('\n', i);
                if (eol < 0) eol = n;
                String d = sql.substring(i + DELIMITER.length(), eol).strip();
                delimiter = d.isEmpty() ? ";" : d;
                i = eol;
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                int end = sql.indexOf(ch, i + 1);
                if (end < 0) {
                    if (validateFile != null) {
                        throw syntaxError(validateFile, "unclosed " + ch + " quote");
                    }
                    end = n;
                } else {
                    end += 1;
                }
                if (cur != null) cur.append(sql, i, end);
                i = end;
            } else if (ch == '$') {
                Matcher m = DOLLAR.matcher(sql).region(i, n);
                if (m.lookingAt()) {
                    String tag = m.group();
                    int close = sql.indexOf(tag, m.end());
                    if (close >= 0) {
                        int end = close + tag.length();
                        if (cur != null) cur.append(sql, i, end);
                        i = end;
                        continue;
                    }
                    if (validateFile != null) {
                        throw syntaxError(validateFile, "unclosed " + tag + " dollar-quoted block");
                    }
                }
                if (cur != null) cur.append(ch);
                i++;
            } else if (sql.startsWith("--", i)) {
                int eol = sql.indexOf('\n', i);
                i = eol < 0 ? n : eol;
            } else if (sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) {
                    if (validateFile != null) {
                        throw syntaxError(validateFile, "unclosed /* block comment");
                    }
                    i = n;
                } else {
                    i = end + 2;
                }
                if (cur != null) cur.append(' ');
            } else if (sql.startsWith(delimiter, i)) {
                if (out != null) flush(cur, out);
                i += delimiter.length();
            } else {
                if (cur != null) cur.append(ch);
                i++;
            }
        }
        if (out != null) flush(cur, out);
    }

    private static DbException syntaxError(String file, String detail) {
        return new DbException("invalid SQL syntax in migration " + file + ": " + detail);
    }

    private static void flush(StringBuilder cur, List<String> out) {
        String statement = cur.toString().strip();
        if (!statement.isEmpty()) out.add(statement);
        cur.setLength(0);
    }
}
