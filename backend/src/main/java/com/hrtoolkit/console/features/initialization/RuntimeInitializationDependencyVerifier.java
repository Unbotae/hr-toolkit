package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;
import java.util.UUID;

public final class RuntimeInitializationDependencyVerifier implements InitializationDependencyVerifier {
    private static final int TIMEOUT_MILLIS = 5000;
    private final Path driverDirectory;

    public RuntimeInitializationDependencyVerifier(Path workDirectory) {
        this.driverDirectory = workDirectory.toAbsolutePath().normalize().resolve("runtime-drivers");
    }

    @Override
    public void verifyDatabase(ToolkitConfig.Database database) {
        if (database == null || blank(database.getUrl()) || blank(database.getUsername())) {
            throw new IllegalArgumentException("数据库连接配置不完整");
        }
        String type = database.getType() == null ? "" : database.getType().toUpperCase(java.util.Locale.ROOT);
        String resource;
        String fileName;
        String className;
        if ("DM".equals(type)) {
            resource = "drivers/dmjdbc.jar";
            fileName = "dmjdbc.jar";
            className = "dm.jdbc.driver.DmDriver";
        } else if ("MYSQL".equals(type)) {
            resource = "drivers/mysql-connector.jar";
            fileName = "mysql-connector.jar";
            className = "com.mysql.cj.jdbc.Driver";
        } else {
            throw new IllegalArgumentException("不支持的数据库类型");
        }

        try {
            Path driverPath = extract(resource, fileName);
            URLClassLoader loader = new URLClassLoader(new URL[]{driverPath.toUri().toURL()},
                    RuntimeInitializationDependencyVerifier.class.getClassLoader());
            try {
                Driver driver = (Driver) Class.forName(className, true, loader).newInstance();
                Properties properties = new Properties();
                properties.setProperty("user", database.getUsername());
                properties.setProperty("password", database.getPassword() == null ? "" : database.getPassword());
                properties.setProperty("connectTimeout", String.valueOf(TIMEOUT_MILLIS));
                Connection connection = driver.connect(database.getUrl(), properties);
                if (connection == null) {
                    throw new IOException("驱动未接受当前数据库地址");
                }
                try {
                    Statement statement = connection.createStatement();
                    try {
                        statement.setQueryTimeout(5);
                        ResultSet result = statement.executeQuery("SELECT 1");
                        try {
                            if (!result.next()) {
                                throw new IOException("数据库验证查询未返回结果");
                            }
                        } finally {
                            result.close();
                        }
                    } finally {
                        statement.close();
                    }
                } finally {
                    connection.close();
                }
            } finally {
                loader.close();
            }
        } catch (Exception exception) {
            throw InitializationConnectionDiagnostics.database(exception, database.getPassword());
        }
    }

    @Override
    public void verifyRedis(ToolkitConfig.Redis redis) {
        if (redis == null || blank(redis.getHost()) || redis.getPort() <= 0) {
            throw new IllegalArgumentException("Redis 连接配置不完整");
        }
        String key = "hr-toolkit:init:" + UUID.randomUUID().toString();
        String value = UUID.randomUUID().toString();
        boolean created = false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(redis.getHost(), redis.getPort()), TIMEOUT_MILLIS);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            RespClient client = new RespClient(socket.getInputStream(), socket.getOutputStream());
            if (!blank(redis.getPassword())) {
                client.expectText("OK", "AUTH", redis.getPassword());
            }
            client.expectText("OK", "SELECT", String.valueOf(redis.getDatabase()));
            client.expectText("PONG", "PING");
            client.expectText("OK", "SET", key, value, "EX", "30");
            created = true;
            String actual = client.commandText("GET", key);
            if (!value.equals(actual)) {
                throw new IOException("Redis 临时键读取结果不一致");
            }
            client.commandText("DEL", key);
            created = false;
        } catch (Exception exception) {
            throw new IllegalArgumentException("Redis 连接验证失败：" + message(exception), exception);
        } finally {
            if (created) {
                deleteRedisKeyQuietly(redis, key);
            }
        }
    }

    private Path extract(String resource, String fileName) throws IOException {
        Files.createDirectories(driverDirectory);
        Path target = driverDirectory.resolve(fileName);
        Path temporary = driverDirectory.resolve(fileName + ".tmp");
        InputStream stream = RuntimeInitializationDependencyVerifier.class.getClassLoader().getResourceAsStream(resource);
        if (stream == null) {
            throw new IOException("工作台未包含数据库驱动 " + fileName);
        }
        try {
            Files.copy(stream, temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            return target;
        } finally {
            stream.close();
            Files.deleteIfExists(temporary);
        }
    }

    private static void deleteRedisKeyQuietly(ToolkitConfig.Redis redis, String key) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(redis.getHost(), redis.getPort()), TIMEOUT_MILLIS);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            RespClient client = new RespClient(socket.getInputStream(), socket.getOutputStream());
            if (!blank(redis.getPassword())) client.commandText("AUTH", redis.getPassword());
            client.commandText("SELECT", String.valueOf(redis.getDatabase()));
            client.commandText("DEL", key);
        } catch (Exception ignored) {
            // The key also has a short expiry, so a failed cleanup cannot leave permanent data.
        }
    }

    private static String message(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }

    private static final class RespClient {
        private final InputStream input;
        private final OutputStream output;

        private RespClient(InputStream input, OutputStream output) {
            this.input = new BufferedInputStream(input);
            this.output = new BufferedOutputStream(output);
        }

        private void expectText(String expected, String... parts) throws IOException {
            String actual = commandText(parts);
            if (!expected.equalsIgnoreCase(actual)) {
                throw new IOException("Redis 返回 " + actual);
            }
        }

        private String commandText(String... parts) throws IOException {
            writeCommand(parts);
            Object response = readResponse();
            if (response == null) return null;
            if (response instanceof byte[]) return new String((byte[]) response, StandardCharsets.UTF_8);
            return String.valueOf(response);
        }

        private void writeCommand(String[] parts) throws IOException {
            output.write(("*" + parts.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                output.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
                output.write(bytes);
                output.write('\r'); output.write('\n');
            }
            output.flush();
        }

        private Object readResponse() throws IOException {
            int prefix = input.read();
            if (prefix < 0) throw new IOException("Redis 连接已关闭");
            String line = readLine();
            if (prefix == '+') return line;
            if (prefix == '-') throw new IOException(line);
            if (prefix == ':') return Long.valueOf(line);
            if (prefix == '$') {
                int length = Integer.parseInt(line);
                if (length < 0) return null;
                byte[] data = new byte[length];
                int offset = 0;
                while (offset < length) {
                    int read = input.read(data, offset, length - offset);
                    if (read < 0) throw new IOException("Redis 响应不完整");
                    offset += read;
                }
                if (input.read() != '\r' || input.read() != '\n') throw new IOException("Redis 响应格式错误");
                return data;
            }
            throw new IOException("Redis 响应类型不受支持");
        }

        private String readLine() throws IOException {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            int previous = -1;
            while (true) {
                int value = input.read();
                if (value < 0) throw new IOException("Redis 响应不完整");
                if (previous == '\r' && value == '\n') break;
                if (previous >= 0) buffer.write(previous);
                previous = value;
            }
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
