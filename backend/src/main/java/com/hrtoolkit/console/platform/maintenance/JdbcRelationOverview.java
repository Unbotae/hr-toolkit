package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.features.database.relations.RelationAnalysis;
import com.hrtoolkit.console.features.database.relations.MysqlRelationSource;
import com.hrtoolkit.console.platform.jdbc.JdbcTextReader;

import java.io.Closeable;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;

/** Fixed metadata read on a locally provisioned data source and exact schema. */
public final class JdbcRelationOverview {
    // The bundled DM driver reports EC_RN_STMT_TIMEOUT with a blank SQLState.
    private static final int DM_STATEMENT_TIMEOUT = -7049;
    private static final int DM_METADATA_PERMISSION_DENIED = -5504;
    static final int SOURCE_PAGE_CHARS = 7000;
    static final int MAX_SOURCE_ROW_CHARS = 262144;
    private static final int SOURCE_PAGE_ROWS = 128;
    private static final int SOURCE_SNAPSHOT_ROWS = 8192;
    private static final int MAX_SOURCE_SNAPSHOT_CHARS = 524288;
    private static final String READ_OBJECT_SOURCE =
            "SELECT COALESCE(S.LINE,0),S.OWNER,S.NAME,S.TEXT FROM ALL_SOURCE S WHERE S.OWNER=? AND S.NAME=? AND COALESCE(S.LINE,0)>=?"
            + " AND EXISTS (SELECT 1 FROM ALL_OBJECTS O WHERE O.OWNER=S.OWNER AND O.OBJECT_NAME=S.NAME AND O.OBJECT_TYPE=?)"
            + " AND S.TYPE IN (?,?)"
            + " AND (S.TYPE NOT IN ('PROC','TRIG') OR NOT EXISTS (SELECT 1 FROM ALL_SOURCE C"
            + " WHERE C.OWNER=S.OWNER AND C.NAME=S.NAME AND C.TYPE=?))"
            + " AND (S.TYPE<>'PROC' OR (SELECT COUNT(DISTINCT O.OBJECT_TYPE) FROM ALL_OBJECTS O"
            + " WHERE O.OWNER=S.OWNER AND O.OBJECT_NAME=S.NAME AND O.OBJECT_TYPE IN ('FUNCTION','PROCEDURE'))=1)"
            + " ORDER BY COALESCE(S.LINE,0)";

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
    private final MysqlRelationSource mysqlSource;

    public JdbcRelationOverview(DataSource source, String catalog, String schema) {
        this(fixtureSource(source), Scope.H2_SCHEMA, catalog, schema, null, null);
    }

    private static ConnectionFactory fixtureSource(DataSource source) {
        Objects.requireNonNull(source, "source");
        return eligible -> source.getConnection();
    }

    public static JdbcRelationOverview forDameng(ConnectionFactory source, String schema) {
        return new JdbcRelationOverview(source, Scope.DM_SCHEMA, null, schema, null, null);
    }

    public static JdbcRelationOverview forMysql(ConnectionFactory source, String catalog) {
        return forMysql(source, catalog, null);
    }

    public static JdbcRelationOverview forMysql(ConnectionFactory source, String catalog, String sourceCatalog) {
        return new JdbcRelationOverview(source, Scope.MYSQL_CATALOG, catalog, catalog, null,
                sourceCatalog == null ? null : new MysqlRelationSource(sourceCatalog, catalog));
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
        return new JdbcRelationOverview(source, scope, catalog, schema, Objects.requireNonNull(guard, "guard"), null);
    }

    private JdbcRelationOverview(ConnectionFactory source, Scope scope, String catalog, String schema,
                                 ReadGuard readGuard, MysqlRelationSource mysqlSource) {
        this.source = Objects.requireNonNull(source, "source");
        if (schema == null || schema.trim().isEmpty() || schema.length() > 128
                || (catalog != null && (catalog.trim().isEmpty() || catalog.length() > 128))) {
            throw new IllegalArgumentException("Invalid local database metadata scope");
        }
        this.scope = scope;
        this.catalog = catalog;
        this.schema = schema;
        this.readGuard = readGuard;
        this.mysqlSource = mysqlSource;
    }

    public int countTables(BooleanSupplier eligible) throws SQLException {
        return read(eligible, this::readTables);
    }

    public Map<String, Object> analyze(String query, String direction, int depth, boolean candidates, String analysis,
            BooleanSupplier eligible) throws SQLException {
        if (scope == Scope.H2_SCHEMA) throw new IllegalArgumentException("Detailed relations require a native database");
        return read(eligible, (connection, current) -> {
            boolean mysql = scope == Scope.MYSQL_CATALOG;
            if (mysql) {
                verifyMysqlCatalog(connection, current);
            } else {
                verifyDamengSchema(connection, current);
            }
            Map<String, Object> result = mysql
                    ? RelationAnalysis.inspectMysql(connection, schema, query, direction, depth, candidates, analysis, current, mysqlSource)
                    : RelationAnalysis.inspectDameng(connection, schema, query, direction, depth, candidates, analysis, current);
            requireEligible(current);
            return result;
        });
    }

    /** Reads source for one exact routine in the registered schema, with a bounded line and character cursor. */
    public Map<String, Object> objectSource(String name, String type, int firstLine, int offset,
                                            BooleanSupplier eligible) throws SQLException {
        return objectSource(name, type, firstLine, offset, null, eligible);
    }

    public Map<String, Object> objectSource(String name, String type, int firstLine, int offset,
                                            String sourceVersion, BooleanSupplier eligible) throws SQLException {
        if ((scope != Scope.DM_SCHEMA && mysqlSource == null) || !isSourceObject(name, type) || firstLine < 0
                || offset < 0 || offset > MAX_SOURCE_ROW_CHARS) {
            throw new IllegalArgumentException("Invalid source object or position");
        }
        return read(eligible, (connection, current) -> {
            SourceSnapshot snapshot;
            if (scope == Scope.MYSQL_CATALOG) {
                verifyMysqlCatalog(connection, current);
                snapshot = readMysqlSource(connection, name, type, current);
            } else {
                verifyDamengSchema(connection, current);
                snapshot = readSourceSnapshot(connection, name, type, current);
            }
            boolean changed = (firstLine != 0 || offset != 0) && !snapshot.version.equals(sourceVersion);
            Map<String, Object> page = changed ? sourcePage(name, type, new StringBuilder(), null, null, false)
                    : readSourcePage(snapshot, name, type, firstLine, offset);
            requireEligible(current);
            page.put("sourceVersion", snapshot.version);
            page.put("changed", changed);
            page.put("line", firstLine);
            page.put("offset", offset);
            return page;
        });
    }

    static boolean isSourceObject(String name, String type) {
        return name != null && !name.trim().isEmpty() && name.length() <= 128
                && !name.chars().anyMatch(Character::isISOControl)
                && ("TRIGGER".equals(type) || "PROCEDURE".equals(type) || "FUNCTION".equals(type));
    }

    private void verifyMysqlCatalog(Connection connection, BooleanSupplier eligible) throws SQLException {
        requireEligible(eligible);
        if (!schema.equals(connection.getCatalog())) throw new SQLException("MySQL catalog differs from registered target");
        requireEligible(eligible);
        connection.setReadOnly(true);
        if (mysqlSource != null) connection.setAutoCommit(false);
        requireEligible(eligible);
    }

    private SourceSnapshot readMysqlSource(Connection connection, String name, String type,
                                           BooleanSupplier eligible) throws SQLException {
        String definition = mysqlSource.read(connection, name, type, MAX_SOURCE_ROW_CHARS + 1, eligible);
        if (definition == null || definition.isEmpty()) {
            return new SourceSnapshot(java.util.Collections.emptyMap(), false);
        }
        boolean limited = definition.length() > MAX_SOURCE_ROW_CHARS;
        int end = limited ? MAX_SOURCE_ROW_CHARS : definition.length();
        if (limited && Character.isHighSurrogate(definition.charAt(end - 1))) end--;
        return new SourceSnapshot(java.util.Collections.singletonMap(1, definition.substring(0, end)), limited);
    }
    private void verifyDamengSchema(Connection connection, BooleanSupplier eligible) throws SQLException {
        verifyCatalog(connection, eligible);
        DatabaseMetaData metadata = connection.getMetaData();
        requireEligible(eligible);
        try {
            verifySchema(metadata, schemaPattern(metadata), eligible);
        } catch (SQLException denied) {
            // An ordinary Dameng account can read its dictionary but cannot enumerate JDBC schemas.
            if (denied.getErrorCode() != DM_METADATA_PERMISSION_DENIED || !"28000".equals(denied.getSQLState())) throw denied;
            verifyDamengDictionaryScope(connection, eligible);
        }
    }

    private void verifyDamengDictionaryScope(Connection connection, BooleanSupplier eligible) throws SQLException {
        requireEligible(eligible);
        try (PreparedStatement statement = connection.prepareStatement("SELECT USERNAME FROM ALL_USERS WHERE USERNAME=?")) {
            statement.setString(1, schema);
            statement.setQueryTimeout(5);
            statement.setMaxRows(2);
            requireEligible(eligible);
            try (ResultSet rows = statement.executeQuery()) {
                while (next(rows, eligible)) {
                    if (schema.equals(rows.getString(1))) return;
                }
            }
        }
        throw new SQLException("Configured Dameng schema is not visible");
    }

    private SourceSnapshot readSourceSnapshot(Connection connection, String name, String type,
                                               BooleanSupplier eligible) throws SQLException {
        requireEligible(eligible);
        Map<Integer, String> source = new LinkedHashMap<>();
        boolean limited = false;
        int remaining = MAX_SOURCE_SNAPSHOT_CHARS;
        try (PreparedStatement statement = connection.prepareStatement(READ_OBJECT_SOURCE)) {
            statement.setString(1, schema);
            statement.setString(2, name);
            statement.setInt(3, 0);
            statement.setString(4, type);
            statement.setString(5, type);
            statement.setString(6, "TRIGGER".equals(type) ? "TRIG" : "PROC");
            statement.setString(7, type);
            statement.setQueryTimeout(5);
            statement.setMaxRows(SOURCE_SNAPSHOT_ROWS + 1);
            requireEligible(eligible);
            try (ResultSet rows = statement.executeQuery()) {
                int count = 0;
                int previousLine = -1;
                while (next(rows, eligible)) {
                    int line = rows.getInt(1);
                    if (!schema.equals(rows.getString(2)) || !name.equals(rows.getString(3)) || line <= previousLine) {
                        throw new SQLException("Source dictionary row does not match the requested object");
                    }
                    if (++count > SOURCE_SNAPSHOT_ROWS || remaining == 0) {
                        limited = true;
                        break;
                    }
                    previousLine = line;
                    int limit = Math.min(remaining, MAX_SOURCE_ROW_CHARS);
                    String row = JdbcTextReader.read(rows, 4, limit + 1);
                    requireEligible(eligible);
                    if (row == null || row.isEmpty()) continue;
                    if (row.length() > limit) {
                        if (Character.isHighSurrogate(row.charAt(limit - 1))) limit--;
                        source.put(line, row.substring(0, limit));
                        limited = true;
                        break;
                    }
                    source.put(line, row);
                    remaining -= row.length();
                }
            }
        }
        return new SourceSnapshot(source, limited);
    }

    private Map<String, Object> readSourcePage(SourceSnapshot snapshot, String name, String type, int firstLine, int offset)
            throws SQLException {
        StringBuilder text = new StringBuilder(SOURCE_PAGE_CHARS);
        int count = 0;
        for (Map.Entry<Integer, String> entry : snapshot.source.entrySet()) {
            int line = entry.getKey();
            if (line < firstLine) continue;
            if (offset > 0 && line != firstLine) throw new SQLException("Invalid source dictionary position");
            if (++count > SOURCE_PAGE_ROWS || text.length() == SOURCE_PAGE_CHARS) {
                return sourcePage(name, type, text, line, 0, false);
            }
            String row = entry.getValue();
            if (offset > row.length() || (offset < row.length() && Character.isLowSurrogate(row.charAt(offset)))) {
                throw new SQLException("Invalid source dictionary position");
            }
            int end = Math.min(offset + SOURCE_PAGE_CHARS - text.length(), row.length());
            if (end < row.length() && end > offset && Character.isHighSurrogate(row.charAt(end - 1))) end--;
            text.append(row, offset, end);
            if (end < row.length() || (!row.endsWith("\n") && text.length() == SOURCE_PAGE_CHARS)) {
                return sourcePage(name, type, text, line, end, false);
            }
            if (!row.endsWith("\n")) text.append('\n');
            offset = 0;
        }
        if (offset > 0) throw new SQLException("Invalid source dictionary position");
        return sourcePage(name, type, text, null, null, snapshot.limited);
    }

    private static final class SourceSnapshot {
        final Map<Integer, String> source;
        final boolean limited;
        final String version;

        SourceSnapshot(Map<Integer, String> source, boolean limited) {
            this.source = source;
            this.limited = limited;
            StringBuilder canonical = new StringBuilder(limited ? "limited\n" : "complete\n");
            source.forEach((line, text) -> canonical.append(line).append(':').append(text.length()).append(':').append(text));
            try {
                version = org.bouncycastle.util.encoders.Hex.toHexString(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(canonical.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 unavailable", impossible);
            }
        }
    }

    private Map<String, Object> sourcePage(String name, String type, StringBuilder text,
                                           Integer nextLine, Integer nextOffset, boolean limited) {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("schema", schema);
        page.put("name", name);
        page.put("type", type);
        page.put("text", text.toString());
        page.put("nextLine", nextLine);
        page.put("nextOffset", nextOffset);
        page.put("limited", limited);
        return page;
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
