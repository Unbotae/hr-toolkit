package com.hrtoolkit.console.features.database.terminal;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.Driver;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class EmbeddedDatabaseTerminalRuntime implements DatabaseTerminalRuntime, AutoCloseable {
    private final Path driverDirectory;
    private final ConcurrentMap<String, LoadedDriver> drivers = new ConcurrentHashMap<String, LoadedDriver>();

    public EmbeddedDatabaseTerminalRuntime(Path workDirectory) {
        this.driverDirectory = workDirectory.resolve("database-terminal").resolve("drivers");
    }

    @Override public Connection connect(ToolkitConfig.Database database, String username, String password) throws Exception {
        String type = normalized(database.getType()); LoadedDriver loaded = driver(type);
        Properties properties = new Properties(); properties.setProperty("user", username); properties.setProperty("password", password);
        Connection connection = loaded.driver.connect(url(database, type), properties);
        if (connection == null) throw new IOException("数据库驱动未接受当前连接地址");
        return connection;
    }

    private LoadedDriver driver(String type) throws Exception {
        LoadedDriver existing = drivers.get(type); if (existing != null) return existing;
        synchronized (drivers) {
            existing = drivers.get(type); if (existing != null) return existing;
            Files.createDirectories(driverDirectory);
            String resource = driverResource(type); Path file = driverDirectory.resolve(resource.substring(resource.lastIndexOf('/') + 1));
            if (!Files.isRegularFile(file) || Files.size(file) == 0L) {
                InputStream source = EmbeddedDatabaseTerminalRuntime.class.getResourceAsStream(resource);
                if (source == null) throw new IOException("未找到内置数据库驱动：" + resource);
                Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
                try (InputStream input = source) { Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING); }
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            URLClassLoader loader = new URLClassLoader(new URL[] { file.toUri().toURL() }, EmbeddedDatabaseTerminalRuntime.class.getClassLoader());
            String className = "mysql".equals(type) ? "com.mysql.cj.jdbc.Driver" : "dm.jdbc.driver.DmDriver";
            Driver instance = (Driver) Class.forName(className, true, loader).newInstance();
            existing = new LoadedDriver(instance, loader); drivers.put(type, existing); return existing;
        }
    }

    static String driverResource(String rawType) {
        String type = normalized(rawType);
        if ("dm".equals(type)) return "/drivers/dmjdbc.jar";
        if ("mysql".equals(type)) return "/drivers/mysql-connector.jar";
        throw new IllegalArgumentException("数据库终端仅支持 DM 和 MySQL");
    }

    private static String normalized(String value) {
        String type = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (type.contains("mysql")) return "mysql"; if (type.contains("dm") || type.contains("达梦")) return "dm";
        return type;
    }
    private static String url(ToolkitConfig.Database database, String type) {
        if (database.getUrl() != null && !database.getUrl().trim().isEmpty()) return database.getUrl().trim();
        if ("mysql".equals(type)) return "jdbc:mysql://" + database.getHost() + ':' + database.getPort() + '/' + database.getDatabase();
        return "jdbc:dm://" + database.getHost() + ':' + database.getPort() + '/' + database.getDatabase();
    }
    @Override public void close() {
        for (LoadedDriver loaded : drivers.values()) try { loaded.loader.close(); } catch (IOException ignored) { }
        drivers.clear();
    }
    private static final class LoadedDriver {
        private final Driver driver; private final URLClassLoader loader;
        private LoadedDriver(Driver driver, URLClassLoader loader) { this.driver = driver; this.loader = loader; }
    }
}
