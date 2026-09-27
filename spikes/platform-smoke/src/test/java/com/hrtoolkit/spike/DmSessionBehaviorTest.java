package com.hrtoolkit.spike;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class DmSessionBehaviorTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.out.println("SKIP DmSessionBehaviorTest (no configured DM target)");
            return;
        }
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected dmDriverJar application.yml");
        }
        DatabaseConfig config = readUniqueDmDatabase(Paths.get(args[1]));
        Path driverJar = Paths.get(args[0]);
        try (URLClassLoader loader = new URLClassLoader(
                new URL[] {driverJar.toUri().toURL()},
                ClassLoader.getSystemClassLoader().getParent())) {
            Driver driver = (Driver) Class.forName("dm.jdbc.driver.DmDriver", true, loader).newInstance();
            verifyTransactions(driver, config);
            verifyCancelBehavior(driver, config);
            verifyQueryTimeoutBehavior(driver, config);
            verifyServerCancelBehavior(driver, config);
        }
        System.out.println("PASS DmSessionBehaviorTest");
    }

    private static void verifyTransactions(Driver driver, DatabaseConfig config) throws Exception {
        String table = "HR_TOOLKIT_TX_" + Long.toString(System.currentTimeMillis(), 36).toUpperCase();
        try (Connection connection = connect(driver, config);
             Statement statement = connection.createStatement()) {
            try {
                statement.executeUpdate("CREATE TABLE " + table + " (ID INT)");
                connection.setAutoCommit(false);
                statement.executeUpdate("INSERT INTO " + table + " (ID) VALUES (1)");
                connection.rollback();
                assertCount(statement, table, 0);

                statement.executeUpdate("INSERT INTO " + table + " (ID) VALUES (2)");
                connection.commit();
                assertCount(statement, table, 1);
                System.out.println("TRANSACTION rollback=true commit=true");
            } finally {
                connection.setAutoCommit(true);
                try {
                    statement.executeUpdate("DROP TABLE " + table);
                } catch (SQLException cleanupFailure) {
                    System.err.println("TRANSACTION cleanup failed: " + cleanupFailure.getMessage());
                    throw cleanupFailure;
                }
            }
        }
    }

    private static void verifyCancelBehavior(Driver driver, DatabaseConfig config) throws Exception {
        final Connection connection = connect(driver, config);
        final Statement statement = connection.createStatement();
        final CountDownLatch started = new CountDownLatch(1);
        final Throwable[] failure = new Throwable[1];
        final long[] elapsed = new long[1];
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                long began = System.nanoTime();
                started.countDown();
                try {
                    statement.execute("SLEEP(20)");
                } catch (Throwable throwable) {
                    failure[0] = throwable;
                } finally {
                    elapsed[0] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
                }
            }
        }, "dm-cancel-probe");
        worker.start();
        if (!started.await(2, TimeUnit.SECONDS)) {
            throw new AssertionError("DM cancel worker did not start");
        }
        Thread.sleep(1000);
        long cancelBegan = System.nanoTime();
        Throwable cancelFailure = null;
        try {
            statement.cancel();
        } catch (Throwable throwable) {
            cancelFailure = throwable;
        }
        worker.join(8000);
        boolean stoppedPromptly = !worker.isAlive();
        long cancelWaitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelBegan);
        if (worker.isAlive()) {
            worker.join(15000);
        }
        if (worker.isAlive()) {
            try {
                connection.close();
            } finally {
                throw new AssertionError("DM SLEEP did not finish within the safety window");
            }
        }
        statement.close();
        connection.close();
        System.out.println(
                "CANCEL stoppedPromptly=" + stoppedPromptly
                        + " cancelWaitMs=" + cancelWaitMs
                        + " executionMs=" + elapsed[0]
                        + " cancelError=" + summary(cancelFailure)
                        + " executionError=" + summary(failure[0]));
    }

    private static void verifyQueryTimeoutBehavior(Driver driver, DatabaseConfig config) throws Exception {
        long began = System.nanoTime();
        Throwable failure = null;
        try (Connection connection = connect(driver, config);
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(3);
            try {
                statement.execute("SLEEP(12)");
            } catch (Throwable throwable) {
                failure = throwable;
            }
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
        boolean stoppedPromptly = elapsedMs < 8000;
        System.out.println(
                "QUERY_TIMEOUT stoppedPromptly=" + stoppedPromptly
                        + " executionMs=" + elapsedMs
                        + " executionError=" + summary(failure));
    }

    private static void verifyServerCancelBehavior(Driver driver, DatabaseConfig config) throws Exception {
        final Connection workerConnection = connect(driver, config);
        final Statement workerStatement = workerConnection.createStatement();
        final long sessionId;
        try (Statement identity = workerConnection.createStatement();
             ResultSet result = identity.executeQuery("SELECT SESSID")) {
            if (!result.next()) {
                throw new AssertionError("DM did not return the current session id");
            }
            sessionId = result.getLong(1);
        }
        final Throwable[] workerFailure = new Throwable[1];
        final long[] elapsed = new long[1];
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                long began = System.nanoTime();
                try {
                    workerStatement.execute("SLEEP(20)");
                } catch (Throwable throwable) {
                    workerFailure[0] = throwable;
                } finally {
                    elapsed[0] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
                }
            }
        }, "dm-server-cancel-probe");
        worker.start();
        Thread.sleep(1000);

        Throwable cancelFailure = null;
        try (Connection control = connect(driver, config);
             Statement cancel = control.createStatement()) {
            try {
                cancel.execute("CALL SP_CANCEL_SESSION_OPERATION(" + sessionId + ")");
            } catch (Throwable first) {
                try {
                    cancel.execute("SP_CANCEL_SESSION_OPERATION(" + sessionId + ")");
                } catch (Throwable second) {
                    second.addSuppressed(first);
                    cancelFailure = second;
                }
            }
        }
        worker.join(8000);
        boolean stoppedPromptly = !worker.isAlive();
        if (worker.isAlive()) {
            worker.join(15000);
        }
        workerStatement.close();
        workerConnection.close();
        System.out.println(
                "SERVER_CANCEL stoppedPromptly=" + stoppedPromptly
                        + " executionMs=" + elapsed[0]
                        + " cancelError=" + summary(cancelFailure)
                        + " executionError=" + summary(workerFailure[0]));
    }

    private static Connection connect(Driver driver, DatabaseConfig config) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", config.username);
        properties.setProperty("password", config.password);
        Connection connection = driver.connect(config.url, properties);
        if (connection == null) {
            throw new SQLException("DM driver returned no connection");
        }
        return connection;
    }

    private static void assertCount(Statement statement, String table, int expected) throws SQLException {
        try (ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            if (!result.next() || result.getInt(1) != expected) {
                throw new AssertionError("expected " + expected + " rows in transaction test table");
            }
        }
    }

    private static String summary(Throwable throwable) {
        if (throwable == null) {
            return "none";
        }
        return throwable.getClass().getSimpleName() + ":" + String.valueOf(throwable.getMessage());
    }

    private static DatabaseConfig readUniqueDmDatabase(Path config) throws Exception {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(20);
        List<DatabaseConfig> candidates = new ArrayList<DatabaseConfig>();
        try (InputStream input = Files.newInputStream(config)) {
            Iterable<Object> documents = new Yaml(new SafeConstructor(options)).loadAll(input);
            for (Object document : documents) {
                collect(document, candidates);
            }
        }
        LinkedHashMap<String, DatabaseConfig> unique = new LinkedHashMap<String, DatabaseConfig>();
        for (DatabaseConfig candidate : candidates) {
            unique.put(candidate.url + "\n" + candidate.username, candidate);
        }
        if (unique.size() != 1) {
            throw new AssertionError("Expected one effective DM configuration, found " + unique.size());
        }
        return unique.values().iterator().next();
    }

    private static void collect(Object value, List<DatabaseConfig> candidates) {
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            String url = stringValue(map, "url");
            String username = stringValue(map, "username");
            String password = stringValue(map, "password");
            if (url != null && url.toLowerCase().startsWith("jdbc:dm:")
                    && username != null && password != null) {
                candidates.add(new DatabaseConfig(url, username, password));
            }
            for (Object child : map.values()) {
                collect(child, candidates);
            }
        } else if (value instanceof Iterable) {
            for (Object child : (Iterable<?>) value) {
                collect(child, candidates);
            }
        }
    }

    private static String stringValue(Map<?, ?> map, String key) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (key.equalsIgnoreCase(String.valueOf(entry.getKey())) && entry.getValue() != null) {
                return String.valueOf(entry.getValue());
            }
        }
        return null;
    }

    private static final class DatabaseConfig {
        private final String url;
        private final String username;
        private final String password;

        private DatabaseConfig(String url, String username, String password) {
            this.url = url;
            this.username = username;
            this.password = password;
        }
    }
}
