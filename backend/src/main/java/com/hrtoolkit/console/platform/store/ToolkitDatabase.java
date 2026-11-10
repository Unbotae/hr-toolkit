package com.hrtoolkit.console.platform.store;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.PreparedStatement;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/** Embedded, single-process file store. JDBC callers own and close returned connections. */
public final class ToolkitDatabase implements AutoCloseable {
    private final String url;
    private final Connection anchor;
    private boolean closed;

    public ToolkitDatabase(Path directory) throws IOException, SQLException {
        this(directory, StoreSchema.migrations(), false);
    }

    /** Explicit operator recovery only: replay the same known, idempotent migration after backup/inspection. */
    public static ToolkitDatabase recover(Path directory) throws IOException, SQLException {
        return new ToolkitDatabase(directory, StoreSchema.migrations(), true);
    }

    ToolkitDatabase(Path directory, List<SchemaMigration> migrations) throws IOException, SQLException {
        this(directory, migrations, false);
    }

    ToolkitDatabase(Path directory, List<SchemaMigration> migrations, boolean recover) throws IOException, SQLException {
        Objects.requireNonNull(directory, "directory");
        SchemaMigrator.validate(migrations);
        Path absolute = directory.toAbsolutePath().normalize();
        validatePath(absolute);
        Files.createDirectories(absolute);
        Path canonical = absolute.toRealPath();
        validatePath(canonical);
        Path database = canonical.resolve("toolkit.mv.db");
        if (Files.isSymbolicLink(database)) throw new IOException("Database file must not be a symbolic link");
        url = "jdbc:h2:file:" + canonical.resolve("toolkit").toString().replace('\\', '/')
                + ";DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0;LOCK_TIMEOUT=10000";
        Connection opened = null;
        try (InitializationLock ignored = InitializationLock.acquire(canonical.resolve("toolkit.init.lock"))) {
            opened = connect();
            SchemaMigrator.migrate(opened, migrations, recover);
        } catch (IOException | SQLException | RuntimeException | Error failure) {
            if (opened != null) {
                try { opened.close(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
        anchor = opened;
    }

    private static void validatePath(Path path) throws IOException {
        String value = path.toString();
        if (value.indexOf(';') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IOException("Database directory contains JDBC option delimiters");
        }
    }

    private Connection connect() throws SQLException { return DriverManager.getConnection(url, "sa", ""); }

    public synchronized Connection openConnection() throws SQLException {
        if (closed) throw new SQLException("Toolkit database is closed", "08003");
        return connect();
    }

    public int schemaVersion() throws SQLException {
        try (Connection c = openConnection(); PreparedStatement s = c.prepareStatement("SELECT COALESCE(MAX(version), 0) FROM schema_migrations");
             ResultSet r = s.executeQuery()) {
            r.next();
            return r.getInt(1);
        }
    }

    /** DML only. The callback must not close, commit, change auto-commit, or execute DDL. Bind all values. */
    public <T> T transaction(SqlWork<T> work) throws SQLException {
        Objects.requireNonNull(work, "work");
        try (Connection c = openConnection()) { return inTransaction(c, work); }
    }

    static <T> T inTransaction(Connection c, SqlWork<T> work) throws SQLException {
        c.setAutoCommit(false);
        try {
            T result = work.execute(c);
            c.commit();
            return result;
        } catch (SQLException | RuntimeException | Error failure) {
            try { c.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
    }

    /** Does not issue SHUTDOWN or invalidate caller-owned connections or peer handles. */
    @Override public synchronized void close() throws SQLException {
        if (!closed) {
            anchor.close();
            closed = true;
        }
    }

    @FunctionalInterface
    public interface SqlWork<T> { T execute(Connection connection) throws SQLException; }
}
