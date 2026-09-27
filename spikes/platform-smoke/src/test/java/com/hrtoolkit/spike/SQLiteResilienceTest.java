package com.hrtoolkit.spike;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;

public final class SQLiteResilienceTest {
    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC");
        Path directory = Files.createTempDirectory("hr-toolkit-sqlite-resilience-");
        Path database = directory.resolve("state.db");
        Path backup = directory.resolve("state.db.backup");
        try {
            initialize(database);
            verifyAbnormalExitRecovery(database);
            verifyConcurrentWriteLock(database);
            verifyClosedDatabaseBackupAndRestore(database, backup);
            System.out.println("PASS SQLiteResilienceTest");
        } finally {
            deleteDatabaseFiles(database);
            deleteDatabaseFiles(backup);
            Files.deleteIfExists(directory);
        }
    }

    private static void initialize(Path database) throws Exception {
        try (Connection connection = connect(database);
             Statement statement = connection.createStatement()) {
            statement.execute("pragma journal_mode=WAL");
            statement.execute("pragma synchronous=FULL");
            statement.execute("create table operations ("
                    + "operation_id varchar(128) primary key, status varchar(32) not null)");
            statement.execute("insert into operations values ('initial', 'DONE')");
        }
    }

    private static void verifyAbnormalExitRecovery(Path database) throws Exception {
        String java = new File(System.getProperty("java.home"), "bin/java").getAbsolutePath();
        Process process = new ProcessBuilder(
                java,
                "-cp",
                System.getProperty("java.class.path"),
                SQLiteCrashWriter.class.getName(),
                database.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();
        if (!process.waitFor(15L, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("Crash writer did not terminate");
        }
        if (process.exitValue() != 17) {
            throw new AssertionError("Crash writer exit code was " + process.exitValue());
        }

        try (Connection connection = connect(database)) {
            assertCount(connection, "initial", 1);
            assertCount(connection, "committed-before-crash", 1);
            assertCount(connection, "uncommitted-at-crash", 0);
            assertIntegrity(connection);
        }
    }

    private static void verifyConcurrentWriteLock(Path database) throws Exception {
        try (Connection first = connect(database); Connection second = connect(database)) {
            try (Statement statement = first.createStatement()) {
                statement.execute("pragma busy_timeout=250");
            }
            try (Statement statement = second.createStatement()) {
                statement.execute("pragma busy_timeout=250");
            }
            first.setAutoCommit(false);
            insert(first, "lock-holder", "RUNNING");

            boolean locked = false;
            try {
                insert(second, "blocked-writer", "WAITING");
            } catch (SQLException error) {
                String message = String.valueOf(error.getMessage()).toLowerCase();
                locked = message.contains("busy") || message.contains("locked");
                if (!locked) {
                    throw error;
                }
            }
            if (!locked) {
                throw new AssertionError("Concurrent writer should observe a SQLite lock");
            }

            first.commit();
            insert(second, "writer-after-release", "DONE");
            assertCount(second, "writer-after-release", 1);
        }
    }

    private static void verifyClosedDatabaseBackupAndRestore(Path database, Path backup)
            throws Exception {
        try (Connection connection = connect(database); Statement statement = connection.createStatement()) {
            statement.execute("pragma wal_checkpoint(TRUNCATE)");
            assertIntegrity(connection);
        }
        Files.copy(database, backup, StandardCopyOption.REPLACE_EXISTING);

        try (Connection connection = connect(database)) {
            insert(connection, "after-backup", "SHOULD_DISAPPEAR");
        }
        deleteDatabaseFiles(database);
        Files.copy(backup, database, StandardCopyOption.REPLACE_EXISTING);

        try (Connection connection = connect(database)) {
            assertCount(connection, "initial", 1);
            assertCount(connection, "committed-before-crash", 1);
            assertCount(connection, "writer-after-release", 1);
            assertCount(connection, "after-backup", 0);
            assertIntegrity(connection);
        }
    }

    private static Connection connect(Path database) throws Exception {
        return DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
    }

    private static void insert(Connection connection, String id, String status) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "insert into operations(operation_id, status) values (?, ?)")) {
            statement.setString(1, id);
            statement.setString(2, status);
            statement.executeUpdate();
        }
    }

    private static void assertCount(Connection connection, String id, int expected) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "select count(*) from operations where operation_id = ?")) {
            statement.setString(1, id);
            try (ResultSet result = statement.executeQuery()) {
                int actual = result.next() ? result.getInt(1) : -1;
                if (actual != expected) {
                    throw new AssertionError(id + " count expected=" + expected + " actual=" + actual);
                }
            }
        }
    }

    private static void assertIntegrity(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("pragma integrity_check")) {
            String value = result.next() ? result.getString(1) : "missing";
            if (!"ok".equalsIgnoreCase(value)) {
                throw new AssertionError("SQLite integrity_check returned " + value);
            }
        }
    }

    private static void deleteDatabaseFiles(Path database) throws Exception {
        Files.deleteIfExists(database.resolveSibling(database.getFileName() + "-wal"));
        Files.deleteIfExists(database.resolveSibling(database.getFileName() + "-shm"));
        Files.deleteIfExists(database);
    }
}
