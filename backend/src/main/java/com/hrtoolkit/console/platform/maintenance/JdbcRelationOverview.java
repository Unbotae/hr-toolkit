package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.features.database.relations.RelationAnalysis;

import java.io.Closeable;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;

/** Fixed metadata read on a locally provisioned data source and exact schema. */
public final class JdbcRelationOverview {
    // The bundled DM driver reports EC_RN_STMT_TIMEOUT with a blank SQLState.
    private static final int DM_STATEMENT_TIMEOUT = -7049;

    @FunctionalInterface
    private interface MetadataRead<T> {
        T execute(Connection connection, BooleanSupplier eligible) throws SQLException;
    }

    private enum Scope { H2_SCHEMA, DM_SCHEMA, MYSQL_CATALOG }

    @FunctionalInterface
    public interface ConnectionFactory {
        Connection open(BooleanSupplier eligible) throws SQLException;
    }

    @FunctionalInterface
    interface ReadGuard {
        Closeable acquire() throws IOException;
    }

    /** The connection never opened, or JDBC confirmed the operation failed and the connection closed. */
    public static final class ConfirmedReadFailure extends SQLException {
        private static final long serialVersionUID = 1L;

        private ConfirmedReadFailure() {
            super("Local database metadata read failed");
        }
    }

    private static final class EligibilityChanged extends SQLException {
        private static final long serialVersionUID = 1L;

        private EligibilityChanged() {
            super("Maintenance execution eligibility changed");
        }
    }

    private final ConnectionFactory source;
    private final Scope scope;
    private final String catalog;
    private final String schema;
    private final ReadGuard readGuard;

    public JdbcRelationOverview(DataSource source, String catalog, String schema) {
        this(fixtureSource(source), Scope.H2_SCHEMA, catalog, schema, null);
    }

    private static ConnectionFactory fixtureSource(DataSource source) {
        Objects.requireNonNull(source, "source");
        return eligible -> source.getConnection();
    }

    public static JdbcRelationOverview forDameng(ConnectionFactory source, String schema) {
        return new JdbcRelationOverview(source, Scope.DM_SCHEMA, null, schema, null);
    }

    public static JdbcRelationOverview forMysql(ConnectionFactory source, String catalog) {
        return new JdbcRelationOverview(source, Scope.MYSQL_CATALOG, catalog, catalog, null);
    }

    public JdbcRelationOverview withDatabaseLock(LocalDatabaseLock lock, int port) {
        Objects.requireNonNull(lock, "lock");
        return withReadGuard(() -> {
            LocalDatabaseLock.Lease lease = lock.tryAcquire(port, schema)
                    .orElseThrow(() -> new IOException("Local Dameng maintenance lock is busy"));
            boolean ready = false;
            try {
                if (lease.hasPending()) throw new IOException("Local Dameng operation has a pending result");
                ready = true;
                return lease::close;
            } finally {
                if (!ready) lease.close();
            }
        });
    }

    JdbcRelationOverview withReadGuard(ReadGuard guard) {
        if (scope != Scope.DM_SCHEMA || readGuard != null) {
            throw new IllegalStateException("A lock can only be attached to an unguarded Dameng reader");
        }
        return new JdbcRelationOverview(source, scope, catalog, schema, Objects.requireNonNull(guard, "guard"));
    }

    private JdbcRelationOverview(ConnectionFactory source, Scope scope, String catalog, String schema, ReadGuard readGuard) {
        this.source = Objects.requireNonNull(source, "source");
        if (schema == null || schema.trim().isEmpty() || schema.length() > 128
                || (catalog != null && (catalog.trim().isEmpty() || catalog.length() > 128))) {
            throw new IllegalArgumentException("Invalid local database metadata scope");
        }
        this.scope = scope;
        this.catalog = catalog;
        this.schema = schema;
        this.readGuard = readGuard;
    }

    public int countTables(BooleanSupplier eligible) throws SQLException {
        return read(eligible, this::readTables);
    }

    public Map<String, Object> analyze(String query, String direction, int depth, boolean candidates, String analysis,
            BooleanSupplier eligible) throws SQLException {
        if (scope != Scope.DM_SCHEMA) throw new IllegalArgumentException("Detailed relations require a Dameng schema");
        return read(eligible, (connection, current) -> {
            verifyCatalog(connection, current);
            DatabaseMetaData metadata = connection.getMetaData();
            requireEligible(current);
            verifySchema(metadata, schemaPattern(metadata), current);
            requireEligible(current);
            Map<String, Object> result = RelationAnalysis.inspectDameng(connection, schema, query, direction,
                    depth, candidates, analysis, current);
            requireEligible(current);
            return result;
        });
    }

    private <T> T read(BooleanSupplier eligible, MetadataRead<T> operation) throws SQLException {
        requireEligible(eligible);
        // This method runs on the JDBC worker. The caller can time out before the driver returns.
        Closeable held = acquireReadGuard();
        try (Closeable lease = held) {
            if (lease != null) requireEligible(eligible);
            try (Connection connection = open(eligible)) {
                try {
                    return operation.execute(connection, eligible);
                } catch (SQLException failure) {
                    throw mayStillBeExecuting(failure) ? failure : classify(failure);
                }
            }
        } catch (ConfirmedReadFailure failure) {
            // try-with-resources suppresses connection-close and lock-release failures under a read failure.
            if (failure.getSuppressed().length != 0) {
                throw new SQLException(held == null ? "Local database connection close was not confirmed"
                        : "Local database connection close or lock release was not confirmed");
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new SQLException("Local database metadata read was interrupted");
            }
            throw failure;
        } catch (IOException failure) {
            throw new SQLException("Local database lock release was not confirmed");
        } catch (SQLException | RuntimeException | LinkageError failure) {
            if (scope == Scope.H2_SCHEMA) throw failure;
            // Driver exceptions can contain connection details, SQL parameters and server-supplied text.
            throw new SQLException("Local database metadata read failed");
        }
    }

    private Closeable acquireReadGuard() throws ConfirmedReadFailure {
        if (readGuard == null) return null;
        try {
            return Objects.requireNonNull(readGuard.acquire(), "lease");
        } catch (IOException | RuntimeException unavailable) {
            throw new ConfirmedReadFailure();
        }
    }

    private Connection open(BooleanSupplier eligible) throws SQLException {
        try {
            return source.open(eligible);
        } catch (SQLException failure) {
            throw classify(failure);
        }
    }

    private static SQLException classify(SQLException failure) {
        return failure instanceof EligibilityChanged || Thread.currentThread().isInterrupted()
                ? failure : new ConfirmedReadFailure();
    }

    private boolean mayStillBeExecuting(SQLException failure) {
        String sqlState = failure.getSQLState();
        return failure instanceof SQLTimeoutException || failure instanceof SQLRecoverableException
                || (sqlState != null && sqlState.startsWith("08"))
                || (scope == Scope.DM_SCHEMA && failure.getErrorCode() == DM_STATEMENT_TIMEOUT);
    }

    private void verifyCatalog(Connection connection, BooleanSupplier eligible) throws SQLException {
        requireEligible(eligible);
        connection.setReadOnly(true);
        requireEligible(eligible);
        if (!Objects.equals(catalog, connection.getCatalog())) {
            throw new SQLException("Configured database catalog does not match the connection");
        }
        requireEligible(eligible);
    }

    private int readTables(Connection connection, BooleanSupplier eligible) throws SQLException {
        verifyCatalog(connection, eligible);
        if (scope == Scope.MYSQL_CATALOG) return countMysqlTables(connection, eligible);
        DatabaseMetaData metadata = connection.getMetaData();
        requireEligible(eligible);
        String schemaPattern = schemaPattern(metadata);
        verifySchema(metadata, schemaPattern, eligible);
        requireEligible(eligible);
        String[] types = scope == Scope.DM_SCHEMA ? new String[] { "TABLE" } : null;
        try (ResultSet tables = metadata.getTables(catalog, schemaPattern, null, types)) {
            int scanned = 0;
            int count = 0;
            while (next(tables, eligible)) {
                if (++scanned > MaintenanceResult.MAX_TABLES) throw new SQLException("Metadata budget exceeded");
                String type = tables.getString("TABLE_TYPE");
                if (schema.equals(tables.getString("TABLE_SCHEM"))
                        && Objects.equals(catalog, tables.getString("TABLE_CAT"))
                        && ("TABLE".equals(type) || "BASE TABLE".equals(type))) {
                    count++;
                }
            }
            return count;
        }
    }

    private int countMysqlTables(Connection connection, BooleanSupplier eligible) throws SQLException {
        // MySQL INFORMATION_SCHEMA comparisons can use a case-insensitive collation.
        // Verify that the real catalog is visible and compare returned names exactly.
        try (PreparedStatement schemas = connection.prepareStatement(
                "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
            schemas.setString(1, catalog);
            schemas.setMaxRows(MaintenanceResult.MAX_TABLES + 1);
            requireEligible(eligible);
            boolean visible = false;
            try (ResultSet rows = schemas.executeQuery()) {
                int scanned = 0;
                while (next(rows, eligible)) {
                    if (++scanned > MaintenanceResult.MAX_TABLES) throw new SQLException("Metadata budget exceeded");
                    if (catalog.equals(rows.getString(1))) {
                        visible = true;
                        break;
                    }
                }
            }
            if (!visible) throw new SQLException("Configured database catalog is not visible");
        }
        requireEligible(eligible);
        try (PreparedStatement tables = connection.prepareStatement(
                "SELECT TABLE_SCHEMA FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE'")) {
            tables.setString(1, catalog);
            tables.setMaxRows(MaintenanceResult.MAX_TABLES + 1);
            requireEligible(eligible);
            try (ResultSet rows = tables.executeQuery()) {
                int scanned = 0;
                int count = 0;
                while (next(rows, eligible)) {
                    if (++scanned > MaintenanceResult.MAX_TABLES) throw new SQLException("Metadata budget exceeded");
                    if (catalog.equals(rows.getString(1))) count++;
                }
                return count;
            }
        }
    }

    private void verifySchema(DatabaseMetaData metadata, String pattern, BooleanSupplier eligible) throws SQLException {
        requireEligible(eligible);
        try (ResultSet schemas = metadata.getSchemas(catalog, pattern)) {
            int scanned = 0;
            while (true) {
                requireEligible(eligible);
                if (!schemas.next()) break;
                requireEligible(eligible);
                if (++scanned > MaintenanceResult.MAX_TABLES) throw new SQLException("Metadata budget exceeded");
                if (schema.equals(schemas.getString("TABLE_SCHEM"))
                        && Objects.equals(catalog, schemas.getString("TABLE_CATALOG"))) return;
            }
        }
        throw new SQLException("Configured database schema is not visible");
    }

    private String schemaPattern(DatabaseMetaData metadata) throws SQLException {
        String escape = metadata.getSearchStringEscape();
        if (escape == null || escape.isEmpty()) {
            if (schema.indexOf('_') >= 0 || schema.indexOf('%') >= 0) {
                throw new SQLException("Database does not provide an exact metadata search pattern");
            }
            return schema;
        }
        return schema.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }

    private static void requireEligible(BooleanSupplier eligible) throws SQLException {
        if (!eligible.getAsBoolean()) throw new EligibilityChanged();
    }

    private static boolean next(ResultSet rows, BooleanSupplier eligible) throws SQLException {
        requireEligible(eligible);
        boolean present = rows.next();
        requireEligible(eligible);
        return present;
    }
}
