package com.hrtoolkit.console.features.database.relations;

import com.hrtoolkit.console.platform.jdbc.JdbcTextReader;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Optional DBA-owned interface for the MySQL catalog already registered on this node. */
public final class MysqlRelationSource {
    private final String call;
    private final String schema;

    public MysqlRelationSource(String sourceCatalog, String schema) {
        if (sourceCatalog == null || !sourceCatalog.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("Invalid MySQL source interface catalog");
        }
        this.call = "CALL `" + sourceCatalog + "`.hr_toolkit_read_object(?,?)";
        this.schema = schema;
    }

    public String read(Connection connection, String name, String type, int limit,
                       BooleanSupplier eligible) throws SQLException {
        try (PreparedStatement statement = prepare(connection, name, type, 2, 5)) {
            requireEligible(eligible);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                requireEligible(eligible);
                verifyScope(rows);
                if (!name.equals(rows.getString(2)) || !type.equals(rows.getString(3))) {
                    throw new SQLException("Source interface returned a different object");
                }
                String definition = JdbcTextReader.read(rows, 7, limit);
                if (rows.next()) throw new SQLException("Source interface returned duplicate objects");
                requireEligible(eligible);
                return definition;
            }
        }
    }

    boolean list(Connection connection, int limit, long deadline, BooleanSupplier eligible, ObjectReader reader)
            throws SQLException {
        long secondsLeft = TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime());
        if (secondsLeft < 1) return false;
        try (PreparedStatement statement = prepare(connection, null, null, limit + 1, (int) Math.min(5, secondsLeft))) {
            requireEligible(eligible);
            try (ResultSet rows = statement.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    requireEligible(eligible);
                    if (++count > limit || System.nanoTime() >= deadline) return false;
                    verifyScope(rows);
                    String name = rows.getString(2);
                    String type = rows.getString(3);
                    if (name == null || name.isEmpty() || name.length() > 128
                            || name.chars().anyMatch(Character::isISOControl)
                            || !("TRIGGER".equals(type) || "FUNCTION".equals(type) || "PROCEDURE".equals(type))) {
                        throw new SQLException("Source interface returned an invalid object");
                    }
                    reader.accept(name, type, rows.getString(4), rows.getString(5), rows.getString(6));
                }
                return true;
            }
        }
    }

    private PreparedStatement prepare(Connection connection, String name, String type, int limit,
                                      int queryTimeout) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(call);
        try {
            statement.setString(1, name);
            statement.setString(2, type);
            statement.setQueryTimeout(queryTimeout);
            statement.setMaxRows(limit);
            return statement;
        } catch (SQLException failure) {
            try { statement.close(); }
            catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    private void verifyScope(ResultSet rows) throws SQLException {
        if (!schema.equals(rows.getString(1))) throw new SQLException("Source interface returned a different database");
    }

    private static void requireEligible(BooleanSupplier eligible) throws SQLException {
        if (Thread.currentThread().isInterrupted() || !eligible.getAsBoolean()) {
            throw new java.sql.SQLRecoverableException("Source interface read interrupted");
        }
    }

    @FunctionalInterface
    interface ObjectReader {
        void accept(String name, String type, String table, String event, String timing);
    }
}
