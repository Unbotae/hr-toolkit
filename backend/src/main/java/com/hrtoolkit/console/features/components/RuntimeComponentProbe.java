package com.hrtoolkit.console.features.components;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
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
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.Driver;
import java.util.Locale;
import java.util.Properties;

public final class RuntimeComponentProbe implements ComponentProbe {
    private static final int TIMEOUT_MILLIS = 5000;
    private final Path driverDirectory;

    public RuntimeComponentProbe(Path workDirectory) {
        this.driverDirectory = workDirectory.toAbsolutePath().normalize().resolve("runtime-drivers");
    }

    @Override
    public ComponentObservation database(ToolkitConfig.Database database) {
        if (database == null || blank(database.getUrl()) || blank(database.getUsername())) {
            throw new IllegalArgumentException("数据库连接配置不完整");
        }
        DriverSpec spec = DriverSpec.forType(database.getType());
        try {
            Path driverPath = extract(spec.resource, spec.fileName);
            URLClassLoader loader = new URLClassLoader(new URL[]{driverPath.toUri().toURL()},
                    RuntimeComponentProbe.class.getClassLoader());
            try {
                Driver driver = (Driver) Class.forName(spec.className, true, loader).newInstance();
                Properties properties = new Properties();
                properties.setProperty("user", database.getUsername());
                properties.setProperty("password", database.getPassword() == null ? "" : database.getPassword());
                properties.setProperty("connectTimeout", String.valueOf(TIMEOUT_MILLIS));
                Connection connection = driver.connect(database.getUrl(), properties);
                if (connection == null) throw new IOException("驱动未接受当前数据库地址");
                try {
                    String version = connection.getMetaData().getDatabaseProductVersion();
                    return ComponentObservation.available(blank(version) ? null : version.trim());
                } finally {
                    connection.close();
                }
            } finally {
                loader.close();
            }
        } catch (Exception exception) {
            throw new IllegalArgumentException("数据库不可达：" + message(exception), exception);
        }
    }

    @Override
    public ComponentObservation redis(ToolkitConfig.Redis redis) {
        if (redis == null || blank(redis.getHost()) || redis.getPort() <= 0) {
            throw new IllegalArgumentException("Redis 连接配置不完整");
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(redis.getHost(), redis.getPort()), TIMEOUT_MILLIS);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            RespClient client = new RespClient(socket.getInputStream(), socket.getOutputStream());
            if (!blank(redis.getPassword())) client.expectText("OK", "AUTH", redis.getPassword());
            client.expectText("OK", "SELECT", String.valueOf(redis.getDatabase()));
            client.expectText("PONG", "PING");
            String info = client.commandText("INFO", "server");
            return ComponentObservation.available(redisVersion(info));
        } catch (Exception exception) {
            throw new IllegalArgumentException("Redis 不可达：" + message(exception), exception);
        }
    }

    @Override
    public TomcatObservation tomcat(String home) {
        if (blank(home)) return new TomcatObservation(null, "UNAVAILABLE", "Tomcat 目录未配置");
        try {
            TomcatConnector connector = readTomcatConnector(Paths.get(home).toAbsolutePath().normalize());
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(connector.probeHost, connector.port), 1500);
                return new TomcatObservation(connector.port, "RUNNING", null);
            } catch (IOException exception) {
                return new TomcatObservation(connector.port, "STOPPED", null);
            }
        } catch (Exception exception) {
            return new TomcatObservation(null, "UNAVAILABLE", "Tomcat 状态读取失败：" + message(exception));
        }
    }

    static TomcatConnector readTomcatConnector(Path home) throws Exception {
        Path serverXml = home.resolve("conf").resolve("server.xml");
        if (!Files.isRegularFile(serverXml) || !Files.isReadable(serverXml)) {
            throw new IOException("未找到可读取的 conf/server.xml");
        }
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        try { factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, ""); } catch (IllegalArgumentException ignored) { }
        try { factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, ""); } catch (IllegalArgumentException ignored) { }
        Document document = factory.newDocumentBuilder().parse(serverXml.toFile());
        NodeList connectors = document.getElementsByTagName("Connector");
        for (int index = 0; index < connectors.getLength(); index++) {
            Node node = connectors.item(index);
            if (!(node instanceof Element)) continue;
            Element connector = (Element) node;
            String protocol = connector.getAttribute("protocol").toUpperCase(Locale.ROOT);
            if (protocol.contains("AJP")) continue;
            String rawPort = connector.getAttribute("port");
            if (!rawPort.matches("[0-9]+")) continue;
            int port = Integer.parseInt(rawPort);
            String address = connector.getAttribute("address").trim();
            String host = address.isEmpty() || "0.0.0.0".equals(address) || "::".equals(address)
                    ? "127.0.0.1" : address;
            return new TomcatConnector(port, host);
        }
        throw new IOException("server.xml 中未找到 HTTP Connector");
    }

    static String redisVersion(String info) {
        if (info == null) return null;
        String[] lines = info.split("\\r?\\n");
        for (String line : lines) {
            if (line.startsWith("redis_version:")) return line.substring("redis_version:".length()).trim();
        }
        return null;
    }

    private Path extract(String resource, String fileName) throws IOException {
        Files.createDirectories(driverDirectory);
        Path target = driverDirectory.resolve(fileName);
        Path temporary = driverDirectory.resolve(fileName + ".tmp");
        InputStream stream = RuntimeComponentProbe.class.getClassLoader().getResourceAsStream(resource);
        if (stream == null) throw new IOException("工作台未包含数据库驱动 " + fileName);
        try {
            Files.copy(stream, temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            return target;
        } finally {
            stream.close();
            Files.deleteIfExists(temporary);
        }
    }

    private static String message(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }

    static final class TomcatConnector {
        private final int port;
        private final String probeHost;
        private TomcatConnector(int port, String probeHost) { this.port = port; this.probeHost = probeHost; }
        int getPort() { return port; }
        String getProbeHost() { return probeHost; }
    }

    private static final class DriverSpec {
        private final String resource;
        private final String fileName;
        private final String className;
        private DriverSpec(String resource, String fileName, String className) {
            this.resource = resource; this.fileName = fileName; this.className = className;
        }
        private static DriverSpec forType(String rawType) {
            String type = rawType == null ? "" : rawType.toUpperCase(Locale.ROOT);
            if ("DM".equals(type)) return new DriverSpec("drivers/dmjdbc.jar", "dmjdbc.jar", "dm.jdbc.driver.DmDriver");
            if ("MYSQL".equals(type)) return new DriverSpec("drivers/mysql-connector.jar", "mysql-connector.jar", "com.mysql.cj.jdbc.Driver");
            throw new IllegalArgumentException("不支持的数据库类型");
        }
    }

    private static final class RespClient {
        private final InputStream input;
        private final OutputStream output;
        private RespClient(InputStream input, OutputStream output) {
            this.input = new BufferedInputStream(input);
            this.output = new BufferedOutputStream(output);
        }
        private void expectText(String expected, String... parts) throws IOException {
            String actual = commandText(parts);
            if (!expected.equalsIgnoreCase(actual)) throw new IOException("Redis 返回 " + actual);
        }
        private String commandText(String... parts) throws IOException {
            writeCommand(parts);
            Object response = readResponse();
            if (response == null) return null;
            return response instanceof byte[] ? new String((byte[]) response, StandardCharsets.UTF_8) : String.valueOf(response);
        }
        private void writeCommand(String[] parts) throws IOException {
            output.write(("*" + parts.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                output.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
                output.write(bytes); output.write('\r'); output.write('\n');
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
