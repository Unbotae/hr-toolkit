package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.maintenance.JdbcRelationOverview;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;

/** Loads the two reviewed driver JARs from the maintenance application's own resources. */
final class MaintenanceRelationDrivers {
    private enum BundledDriver {
        DM("dmjdbc.jar", "dm.jdbc.driver.DmDriver",
                "bfae3318a1136c79ce9026ce78ff96a9c8aa6d4259fe4eb299e010370200c378"),
        MYSQL("mysql-connector.jar", "com.mysql.cj.jdbc.Driver",
                "e2a3b2fc726a1ac64e998585db86b30fa8bf3f706195b78bb77c5f99bf877bd9");

        final String resource;
        final String className;
        final String sha256;
        Driver driver;

        BundledDriver(String jar, String className, String sha256) {
            this.resource = "drivers/" + jar;
            this.className = className;
            this.sha256 = sha256;
        }

        synchronized Driver load() throws Exception {
            if (driver == null) {
                DriverLoader loader = new DriverLoader(bundledEntries(this));
                if (this == DM) disableDmServiceConfiguration(loader);
                Class<?> driverType = Class.forName(className, true, loader);
                if (driverType.getClassLoader() != loader) throw new IOException("Unexpected driver class loader");
                driver = driverType.asSubclass(Driver.class).getDeclaredConstructor().newInstance();
            }
            return driver;
        }
    }

    private MaintenanceRelationDrivers() {}

    static JdbcRelationOverview reader(String name, String endpoint, String schema, String username, String password,
                                       String mysqlSourceCatalog) {
        BundledDriver driver = BundledDriver.valueOf(name);
        if (driver == BundledDriver.DM) {
            String url = "jdbc:dm://" + endpoint;
            return JdbcRelationOverview.forDameng(eligible -> connect(driver, url, username, password, false, eligible),
                    schema);
        }
        String url = "jdbc:mysql://" + endpoint + "/" + schema;
        boolean loopback = endpoint.startsWith("127.0.0.1:");
        return JdbcRelationOverview.forMysql(eligible -> connect(driver, url, username, password, loopback, eligible),
                schema, mysqlSourceCatalog);
    }

    static Connection openDamengObservation(String endpoint, String username, String password,
                                             BooleanSupplier eligible) throws SQLException {
        Connection connection = connect(BundledDriver.DM, "jdbc:dm://" + endpoint, username, password, false, eligible);
        boolean ready = false;
        try {
            if (!eligible.getAsBoolean()) throw new SQLException("SQL observation eligibility changed");
            connection.setReadOnly(true);
            if (!eligible.getAsBoolean()) throw new SQLException("SQL observation eligibility changed");
            ready = true;
            return connection;
        } finally {
            if (!ready) connection.close();
        }
    }

    private static Connection connect(BundledDriver driver, String url, String username, String password, boolean loopback,
                                      BooleanSupplier eligible) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "5000");
        if (driver == BundledDriver.DM) {
            properties.setProperty("logLevel", "0");
            properties.setProperty("statEnable", "false");
            properties.setProperty("dbmdChkPrv", "true");
        } else {
            properties.setProperty("sslMode", loopback ? "PREFERRED" : "VERIFY_IDENTITY");
            properties.setProperty("allowPublicKeyRetrieval", "false");
            properties.setProperty("allowLoadLocalInfile", "false");
            properties.setProperty("allowUrlInLocalInfile", "false");
            properties.setProperty("allowMultiQueries", "false");
            properties.setProperty("autoReconnect", "false");
            properties.setProperty("useServerPrepStmts", "true");
        }
        try {
            Driver loaded = driver.load();
            if (Thread.currentThread().isInterrupted() || !eligible.getAsBoolean()) {
                throw new SQLException("Maintenance execution eligibility changed");
            }
            Connection connection = loaded.connect(url, properties);
            if (connection == null) throw new SQLException("Database connection was not established");
            return connection;
        } catch (Exception | LinkageError failure) {
            throw new SQLException("Database connection was not established");
        } finally {
            properties.clear();
        }
    }

    private static void disableDmServiceConfiguration(ClassLoader loader) throws ReflectiveOperationException {
        // DmSvcConf in this pinned 8.1.1.49 JAR reads an OS-level dm_svc.conf at class initialization.
        // Clear its service groups, URL/user rewrites and defaults before this isolated driver is used.
        Class<?> serviceConfig = Class.forName("dm.jdbc.b.i", true, loader);
        if (serviceConfig.getClassLoader() != loader) throw new ClassNotFoundException("Unexpected DM service configuration class");
        for (String map : new String[] { "ez", "eA", "eB" }) {
            ((Map<?, ?>) serviceConfig.getField(map).get(null)).clear();
        }
        serviceConfig.getField("eC").set(null, null);
        serviceConfig.getField("eo").setInt(null, 0); // logging
        serviceConfig.getField("es").setBoolean(null, false); // statistics
        serviceConfig.getField("en").setInt(null, 0); // background database-alive checks
    }

    private static Map<String, byte[]> bundledEntries(BundledDriver driver) throws Exception {
        URL location = MaintenanceRelationDrivers.class.getProtectionDomain().getCodeSource().getLocation();
        Path source = Paths.get(location.toURI());
        byte[] bytes;
        if (Files.isDirectory(source)) {
            try (InputStream input = Files.newInputStream(source.resolve(driver.resource))) {
                bytes = readBytes(input, 4 * 1024 * 1024);
            }
        } else {
            try (JarFile application = new JarFile(source.toFile())) {
                JarEntry resource = application.getJarEntry(driver.resource);
                if (resource == null) throw new IOException("Bundled driver is missing");
                try (InputStream input = application.getInputStream(resource)) {
                    bytes = readBytes(input, 4 * 1024 * 1024);
                }
            }
        }
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        StringBuilder identity = new StringBuilder(64);
        for (byte part : sha256.digest(bytes)) identity.append(String.format(Locale.ROOT, "%02x", part & 0xff));
        if (!driver.sha256.contentEquals(identity)) throw new IOException("Bundled driver identity mismatch");

        Map<String, byte[]> entries = new HashMap<>();
        try (JarInputStream jar = new JarInputStream(new ByteArrayInputStream(bytes))) {
            JarEntry entry;
            while ((entry = jar.getNextJarEntry()) != null) {
                if (!entry.isDirectory()) entries.put(entry.getName(), readBytes(jar, 4 * 1024 * 1024));
            }
        }
        return entries;
    }

    private static byte[] readBytes(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (bytes.size() + count > limit) throw new IOException("Bundled driver exceeds its size limit");
            bytes.write(buffer, 0, count);
        }
        return bytes.toByteArray();
    }

    /** Defines classes and resources without extracting an executable JAR to the host filesystem. */
    private static final class DriverLoader extends ClassLoader {
        private final Map<String, byte[]> entries;

        DriverLoader(Map<String, byte[]> entries) {
            super(ClassLoader.getSystemClassLoader().getParent());
            this.entries = entries;
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = entries.get(name.replace('.', '/') + ".class");
            if (bytes == null) throw new ClassNotFoundException(name);
            int packageEnd = name.lastIndexOf('.');
            if (packageEnd > 0) {
                String packageName = name.substring(0, packageEnd);
                if (getPackage(packageName) == null) {
                    definePackage(packageName, null, null, null, null, null, null, null);
                }
            }
            return defineClass(name, bytes, 0, bytes.length);
        }

        @Override protected URL findResource(String name) {
            byte[] bytes = entries.get(name);
            if (bytes == null) return null;
            try {
                return new URL(null, "maintenance-driver:/" + name, new URLStreamHandler() {
                    @Override protected URLConnection openConnection(URL resource) {
                        return new URLConnection(resource) {
                            @Override public void connect() { connected = true; }
                            @Override public InputStream getInputStream() {
                                connect();
                                return new ByteArrayInputStream(bytes);
                            }
                        };
                    }
                });
            } catch (IOException invalid) {
                return null;
            }
        }

        @Override protected Enumeration<URL> findResources(String name) {
            URL resource = findResource(name);
            return resource == null ? Collections.emptyEnumeration()
                    : Collections.enumeration(Collections.singletonList(resource));
        }
    }
}
