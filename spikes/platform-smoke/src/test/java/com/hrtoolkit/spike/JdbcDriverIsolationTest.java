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
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

public final class JdbcDriverIsolationTest {
    public static void main(String[] args) throws Exception {
        if (args.length != 2 && args.length != 3) {
            throw new IllegalArgumentException("Expected dmDriverJar mysqlDriverJar [application.yml]");
        }
        Path dmJar = Paths.get(args[0]);
        Path mysqlJar = Paths.get(args[1]);
        verifyDriver(dmJar, "dm.jdbc.driver.DmDriver", "jdbc:dm://127.0.0.1:5236/TEST");
        verifyDriver(mysqlJar, "com.mysql.cj.jdbc.Driver", "jdbc:mysql://127.0.0.1:3306/test");
        if (args.length == 3) {
            verifyConfiguredDatabase(dmJar, mysqlJar, Paths.get(args[2]));
        }
        System.out.println("PASS JdbcDriverIsolationTest configured=" + (args.length == 3));
    }

    private static void verifyDriver(Path jar, String className, String acceptedUrl) throws Exception {
        if (!Files.isRegularFile(jar)) {
            throw new AssertionError("Driver JAR missing: " + jar);
        }
        try (URLClassLoader loader = isolatedLoader(jar)) {
            Class<?> type = Class.forName(className, true, loader);
            Driver driver = (Driver) type.newInstance();
            if (!driver.acceptsURL(acceptedUrl)) {
                throw new AssertionError(className + " rejected its JDBC URL prefix");
            }
            if (type.getClassLoader() != loader) {
                throw new AssertionError(className + " was not loaded from its isolated classloader");
            }
        }
    }

    private static void verifyConfiguredDatabase(Path dmJar, Path mysqlJar, Path config) throws Exception {
        DatabaseConfig database = readUniqueDatabase(config);
        boolean mysql = database.url.toLowerCase().startsWith("jdbc:mysql:");
        Path driverJar = mysql ? mysqlJar : dmJar;
        String driverClass = mysql ? "com.mysql.cj.jdbc.Driver" : "dm.jdbc.driver.DmDriver";
        try (URLClassLoader loader = isolatedLoader(driverJar)) {
            Driver driver = (Driver) Class.forName(driverClass, true, loader).newInstance();
            Properties properties = new Properties();
            properties.setProperty("user", database.username);
            properties.setProperty("password", database.password);
            try (Connection connection = driver.connect(database.url, properties)) {
                if (connection == null || !connection.isValid(5)) {
                    throw new AssertionError("Configured database connection is not valid");
                }
                try (Statement statement = connection.createStatement();
                     ResultSet result = statement.executeQuery("select 1")) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new AssertionError("Configured database probe returned an unexpected value");
                    }
                }
                DatabaseMetaData metadata = connection.getMetaData();
                System.out.println("DATABASE " + metadata.getDatabaseProductName()
                        + " " + metadata.getDatabaseProductVersion());
            }
        }
    }

    private static URLClassLoader isolatedLoader(Path jar) throws Exception {
        return new URLClassLoader(
                new URL[] {jar.toUri().toURL()},
                ClassLoader.getSystemClassLoader().getParent());
    }

    private static DatabaseConfig readUniqueDatabase(Path config) throws Exception {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(20);
        Iterable<Object> documents;
        try (InputStream input = Files.newInputStream(config)) {
            documents = new Yaml(new SafeConstructor(options)).loadAll(input);
            List<DatabaseConfig> candidates = new ArrayList<DatabaseConfig>();
            for (Object document : documents) {
                collectDatabaseConfigs(document, candidates);
            }
            LinkedHashMap<String, DatabaseConfig> unique = new LinkedHashMap<String, DatabaseConfig>();
            for (DatabaseConfig candidate : candidates) {
                unique.put(candidate.url + "\n" + candidate.username, candidate);
            }
            if (unique.size() != 1) {
                throw new AssertionError("Expected one effective JDBC configuration, found " + unique.size());
            }
            return unique.values().iterator().next();
        }
    }

    private static void collectDatabaseConfigs(Object value, List<DatabaseConfig> candidates) {
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            String url = stringValue(map, "url");
            String username = stringValue(map, "username");
            String password = stringValue(map, "password");
            if (url != null
                    && (url.toLowerCase().startsWith("jdbc:dm:")
                    || url.toLowerCase().startsWith("jdbc:mysql:"))
                    && username != null
                    && password != null) {
                candidates.add(new DatabaseConfig(url, username, password));
            }
            for (Object child : map.values()) {
                collectDatabaseConfigs(child, candidates);
            }
        } else if (value instanceof Iterable) {
            for (Object child : (Iterable<?>) value) {
                collectDatabaseConfigs(child, candidates);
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
