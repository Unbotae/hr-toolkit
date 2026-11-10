package com.hrtoolkit.console.platform.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;

final class SchemaMigrator {
    private SchemaMigrator() { }

    static void validate(List<SchemaMigration> migrations) {
        Objects.requireNonNull(migrations, "migrations");
        for (int i = 0; i < migrations.size(); i++) {
            if (migrations.get(i).version != i + 1) throw new IllegalArgumentException("Migrations must be contiguous from version 1");
        }
    }

    static void migrate(Connection c, List<SchemaMigration> migrations, boolean recover) throws SQLException {
        execute(c, "CREATE TABLE IF NOT EXISTS schema_migrations(version INT PRIMARY KEY CHECK(version > 0), name VARCHAR(200) NOT NULL, fingerprint VARCHAR(64) NOT NULL, applied_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)");
        execute(c, "CREATE TABLE IF NOT EXISTS migration_journal(version INT PRIMARY KEY, name VARCHAR(200) NOT NULL, fingerprint VARCHAR(64) NOT NULL, migration_state VARCHAR(16) NOT NULL CHECK(migration_state IN ('STARTED','FAILED','APPLIED')), started_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)");
        int current = 0;
        try (PreparedStatement s = c.prepareStatement("SELECT version, name, fingerprint FROM schema_migrations ORDER BY version"); ResultSet r = s.executeQuery()) {
            while (r.next()) {
                int version = r.getInt(1);
                if (version > migrations.size()) throw new SQLException("Database schema is newer than this application");
                if (version != ++current) throw new SQLException("Non-contiguous schema history");
                verify(r.getString(2), r.getString(3), migrations.get(version - 1));
            }
        }
        int journalApplied = 0;
        try (PreparedStatement s = c.prepareStatement("SELECT version, name, fingerprint, migration_state FROM migration_journal ORDER BY version"); ResultSet r = s.executeQuery()) {
            while (r.next()) {
                int version = r.getInt(1);
                if (version < 1 || version > migrations.size()) throw new SQLException("Unknown migration journal version; manual recovery required");
                verify(r.getString(2), r.getString(3), migrations.get(version - 1));
                boolean applied = "APPLIED".equals(r.getString(4));
                if (applied) journalApplied++;
                if (applied != (version <= current)) throw new SQLException("Inconsistent migration journal");
                if (!applied && (!recover || version != current + 1)) {
                    throw new SQLException("Incomplete migration " + version + "; explicit recovery required");
                }
            }
        }
        if (journalApplied != current) throw new SQLException("Missing applied migration journal entries");
        for (int i = current; i < migrations.size(); i++) apply(c, migrations.get(i));
    }

    private static void verify(String name, String fingerprint, SchemaMigration migration) throws SQLException {
        if (!migration.name.equals(name) || !migration.fingerprint().equals(fingerprint)) {
            throw new SQLException("Migration definition changed at version " + migration.version);
        }
    }

    private static void apply(Connection c, SchemaMigration migration) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("MERGE INTO migration_journal(version, name, fingerprint, migration_state) KEY(version) VALUES (?, ?, ?, ?)")) {
            bind(s, migration, "STARTED");
            s.executeUpdate();
        }
        try {
            // H2 persistent DDL commits. A partial schema is retained, journaled and never auto-repaired.
            for (String sql : migration.schemaStatements) execute(c, sql);
            ToolkitDatabase.inTransaction(c, connection -> {
                migration.dataStep.execute(connection);
                try (PreparedStatement s = connection.prepareStatement("INSERT INTO schema_migrations(version, name, fingerprint) VALUES (?, ?, ?)")) {
                    s.setInt(1, migration.version);
                    s.setString(2, migration.name);
                    s.setString(3, migration.fingerprint());
                    s.executeUpdate();
                }
                try (PreparedStatement s = connection.prepareStatement("UPDATE migration_journal SET migration_state = ? WHERE version = ?")) {
                    s.setString(1, "APPLIED");
                    s.setInt(2, migration.version);
                    s.executeUpdate();
                }
                return null;
            });
            c.setAutoCommit(true);
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                if (!c.getAutoCommit()) c.rollback();
                c.setAutoCommit(true);
                try (PreparedStatement s = c.prepareStatement("UPDATE migration_journal SET migration_state = ? WHERE version = ?")) {
                    s.setString(1, "FAILED");
                    s.setInt(2, migration.version);
                    s.executeUpdate();
                }
            } catch (SQLException journalFailure) { failure.addSuppressed(journalFailure); }
            throw failure;
        }
    }

    private static void bind(PreparedStatement s, SchemaMigration migration, String state) throws SQLException {
        s.setInt(1, migration.version);
        s.setString(2, migration.name);
        s.setString(3, migration.fingerprint());
        s.setString(4, state);
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) { s.execute(sql); }
    }
}
