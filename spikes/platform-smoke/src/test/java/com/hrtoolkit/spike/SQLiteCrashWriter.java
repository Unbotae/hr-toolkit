package com.hrtoolkit.spike;

import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;

public final class SQLiteCrashWriter {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("Expected database path");
        }
        Class.forName("org.sqlite.JDBC");
        String url = "jdbc:sqlite:" + Paths.get(args[0]).toAbsolutePath();
        Connection connection = DriverManager.getConnection(url);
        try (Statement statement = connection.createStatement()) {
            statement.execute("pragma journal_mode=WAL");
            statement.execute("pragma synchronous=FULL");
        }
        insert(connection, "committed-before-crash", "COMMITTED");
        connection.setAutoCommit(false);
        insert(connection, "uncommitted-at-crash", "RUNNING");
        Runtime.getRuntime().halt(17);
    }

    private static void insert(Connection connection, String id, String status) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "insert into operations(operation_id, status) values (?, ?)")) {
            statement.setString(1, id);
            statement.setString(2, status);
            statement.executeUpdate();
        }
    }
}
