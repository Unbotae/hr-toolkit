package com.hrtoolkit.console.features.middleware;

import com.hrtoolkit.console.features.components.RuntimeComponentProbe;
import com.hrtoolkit.console.features.components.TomcatObservation;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

public final class LinuxMiddlewareRuntime implements MiddlewareRuntime {
    private static final int CONNECT_TIMEOUT_MILLIS = 3000;
    // HR cold starts can spend several minutes deploying the WAR and opening the first datasource.
    private static final long APPLICATION_TIMEOUT_MILLIS = 900000L;
    private final RuntimeComponentProbe componentProbe;

    private final Path workDirectory;

    public LinuxMiddlewareRuntime(Path workDirectory) {
        this.workDirectory = workDirectory;
        this.componentProbe = new RuntimeComponentProbe(workDirectory);
    }

    @Override
    public com.fasterxml.jackson.databind.JsonNode lastCatalina(ToolkitConfig config) {
        return CatalinaExcerpt.latest(workDirectory, config.getInitialization().getPaths().getTomcatHome());
    }

    static long applicationTimeoutMillis(ToolkitConfig config) {
        int seconds = config.getInitialization().getPaths().getTomcatStartupTimeoutSeconds();
        if (seconds < 60 || seconds > 3600) throw new IllegalArgumentException("应用启动等待时间应为 60 至 3600 秒");
        return TimeUnit.SECONDS.toMillis(seconds);
    }

    @Override
    public TomcatStatus tomcatStatus(ToolkitConfig config) {
        String home = config.getInitialization().getPaths().getTomcatHome();
        TomcatObservation value = componentProbe.tomcat(home);
        String user = "UNAVAILABLE".equals(value.getStatus()) ? null
                : tomcatProcessUser(Paths.get("/proc"), Paths.get(home).toAbsolutePath().normalize());
        return new TomcatStatus(value.getStatus(), value.getPort(), user, value.getError());
    }

    static String tomcatProcessUser(Path proc, Path home) {
        String user = null;
        boolean matched = false;
        try (java.nio.file.DirectoryStream<Path> entries = Files.newDirectoryStream(proc, "[0-9]*")) {
            for (Path entry : entries) {
                Path cmdline = entry.resolve("cmdline");
                if (!matchesProcess(cmdline, home)) continue;
                if (matched) return null;
                matched = true;
                user = effectiveUser(entry);
                if (!matchesProcess(cmdline, home)) return null;
            }
        } catch (IOException | SecurityException unavailable) {
            return null;
        }
        return user;
    }

    private static boolean matchesProcess(Path cmdline, Path home) {
        try {
            return TomcatLifecycle.matches(new String(Files.readAllBytes(cmdline), StandardCharsets.UTF_8), home);
        } catch (IOException unavailable) {
            return false; // A process can exit or be hidden during enumeration.
        }
    }

    private static String effectiveUser(Path entry) throws IOException {
        for (String line : Files.readAllLines(entry.resolve("status"), StandardCharsets.ISO_8859_1)) {
            if (!line.startsWith("Uid:")) continue;
            String[] fields = line.trim().split("\\s+");
            if (fields.length < 3 || !fields[2].matches("[0-9]+")) return null;
            String uid = fields[2];
            // Non-dumpable processes can have root-owned proc entries despite a non-root effective UID.
            if (entry.getFileSystem().supportedFileAttributeViews().contains("unix")
                    && uid.equals(String.valueOf(Files.getAttribute(entry, "unix:uid")))) {
                return Files.getOwner(entry).getName();
            }
            return "UID " + uid;
        }
        return null;
    }

    @Override
    public RedisStatus redisStatus(ToolkitConfig.Redis config) {
        try {
            connectRedis(config, false);
            return new RedisStatus("RUNNING", null);
        } catch (Exception exception) {
            return new RedisStatus("UNREACHABLE", message(exception));
        }
    }

    @Override
    public void operateTomcat(ToolkitConfig config, String action, OperationListener listener) throws Exception {
        bindTomcat(config, "MIDDLEWARE").run(action, listener);
    }

    @Override
    public TomcatOperation bindTomcat(ToolkitConfig config) throws Exception {
        return bindTomcat(config, "WAR");
    }

    private TomcatOperation bindTomcat(ToolkitConfig config, String source) throws Exception {
        Path home = Paths.get(config.getInitialization().getPaths().getTomcatHome()).toAbsolutePath().normalize();
        TomcatLifecycle lifecycle = new TomcatLifecycle(home, new TomcatLifecycle.NativePlatform());
        return (action, listener) -> {
            CatalinaExcerpt excerpt = new CatalinaExcerpt(workDirectory, home, action, source,
                    lifecycle.managedUnit(), TomcatJournal::readEntries);
            String state = "FAILED";
            try {
                operateTomcat(config, home, lifecycle, action, new OperationListener() {
                    @Override public void onStage(String key, String status, String message) {
                        excerpt.refresh("RUNNING");
                        listener.onStage(key, status, message);
                    }
                    @Override public void onLog(String line) {
                        excerpt.refresh("RUNNING");
                        listener.onLog(line);
                    }
                });
                state = "SUCCEEDED";
            } finally {
                excerpt.refresh(state);
            }
        };
    }

    private void operateTomcat(ToolkitConfig config, Path home, TomcatLifecycle lifecycle, String action,
                               OperationListener listener) throws Exception {
        if (!"START".equals(action) && !"STOP".equals(action) && !"RESTART".equals(action)) {
            throw new IllegalArgumentException("不支持的 Tomcat 操作");
        }
        long applicationTimeout = "STOP".equals(action) ? APPLICATION_TIMEOUT_MILLIS : applicationTimeoutMillis(config);
        String applicationConfig = config.getInitialization().getApplicationConfigPath();
        if (lifecycle.managedUnit() == null && !blank(applicationConfig)) TomcatConfigPath.check(applicationConfig);
        TomcatLifecycle.RunnableScript scripts = start -> runScript(home.resolve("bin").resolve(start ? "startup.sh" : "shutdown.sh"), home, config, listener);
        if (lifecycle.managedUnit() != null) listener.onLog("Tomcat 由 systemd 服务管理：" + lifecycle.managedUnit());
        Path catalina = home.resolve("logs").resolve("catalina.out");
        if ("STOP".equals(action) || "RESTART".equals(action)) {
            listener.onStage("TOMCAT", "RUNNING", "正在停止 Tomcat");
            lifecycle.stop(scripts);
            listener.onStage("TOMCAT", "SUCCEEDED", "Tomcat 已停止");
            if ("STOP".equals(action)) return;
        }
        listener.onStage("TOMCAT", "RUNNING", "正在启动 Tomcat");
        listener.onStage("APPLICATION", "WAITING", "等待 HR 应用响应");
        listener.onLog("Tomcat 启动日志：" + catalina);
        long logOffset = logSize(catalina);
        try {
            lifecycle.start(scripts);
        } catch (Exception failure) {
            listener.onStage("TOMCAT", "FAILED", "Tomcat 启动异常，请查看 catalina.out");
            listener.onStage("APPLICATION", "SKIPPED", "Tomcat 启动未确认");
            throw failure;
        }
        listener.onStage("TOMCAT", "SUCCEEDED", "Tomcat 进程和端口已就绪");
        listener.onStage("APPLICATION", "RUNNING", "正在等待 HR 应用响应");
        try {
            awaitApplication(lifecycle, applicationTimeout, catalina, logOffset, listener);
        } catch (Exception failure) {
            listener.onStage("APPLICATION", "FAILED", "HR 后端启动异常，请查看 catalina.out");
            throw failure;
        }
        listener.onStage("APPLICATION", "SUCCEEDED", "HR 应用已响应");
    }

    private static long logSize(Path log) {
        try {
            return Files.size(log);
        } catch (IOException unavailable) {
            return 0L;
        }
    }

    @Override
    public void flushRedis(ToolkitConfig.Redis config) throws Exception { connectRedis(config, true); }

    private void connectRedis(ToolkitConfig.Redis config, boolean flush) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(config.getHost(), config.getPort()), CONNECT_TIMEOUT_MILLIS);
            socket.setSoTimeout(CONNECT_TIMEOUT_MILLIS);
            Resp client = new Resp(socket.getInputStream(), socket.getOutputStream());
            if (!blank(config.getPassword())) client.expect("OK", "AUTH", config.getPassword());
            client.expect("OK", "SELECT", String.valueOf(config.getDatabase()));
            if (flush) client.expect("OK", "FLUSHDB"); else client.expect("PONG", "PING");
        }
    }

    private static void runScript(Path script, Path home, ToolkitConfig config, OperationListener listener) throws Exception {
        if (!Files.isRegularFile(script)) throw new IllegalArgumentException("未找到脚本：" + script);
        if (!Files.isExecutable(script)) throw new IllegalArgumentException("脚本不可执行：" + script);
        ProcessBuilder builder = new ProcessBuilder(script.toString()).directory(home.toFile()).redirectErrorStream(true);
        applyExternalApplicationConfig(builder, config);
        String output = TomcatLifecycle.NativePlatform.execute(builder);
        if (!output.trim().isEmpty()) listener.onLog(output.trim());
    }

    static void applyExternalApplicationConfig(ProcessBuilder builder, ToolkitConfig config) {
        if (builder == null || config == null || config.getInitialization() == null) return;
        String applicationConfig = config.getInitialization().getApplicationConfigPath();
        if (blank(applicationConfig)) return;
        String option = "-Dspring.config.location=" + TomcatConfigPath.check(applicationConfig);
        String existing = builder.environment().get("CATALINA_OPTS");
        if (existing == null || existing.trim().isEmpty()) {
            builder.environment().put("CATALINA_OPTS", option);
        } else if (!existing.contains("-Dspring.config.location=")) {
            builder.environment().put("CATALINA_OPTS", existing + " " + option);
        }
    }

    private void awaitApplication(TomcatLifecycle lifecycle, long timeout, Path log, long offset,
                                  OperationListener listener) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        long cursor = offset;
        while (System.nanoTime() < deadline) {
            cursor = emitLog(log, cursor, listener);
            lifecycle.checkRunning();
            if (applicationReady(lifecycle.httpPort())) {
                lifecycle.verifyRunning();
                return;
            }
            Thread.sleep(1500L);
        }
        throw new IllegalStateException("HR 后端未在限定时间内响应，请查看 catalina.out");
    }

    static boolean applicationReady(int port) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + port + "/longshine/api/Com/GetCustTag").openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MILLIS);
            connection.setReadTimeout(CONNECT_TIMEOUT_MILLIS);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            String origin = "http://127.0.0.1:" + port;
            connection.setRequestProperty("Referer", origin + "/longshine/login.html");
            connection.setRequestProperty("Accept", "text/plain, */*");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(0);
            connection.getOutputStream().close();
            if (connection.getResponseCode() != 200) return false;
            String body = readLimited(connection.getInputStream(), 512).trim();
            if (body.isEmpty()) return false;
            // GetCustTag returns a customer tag or registration URL, never an error envelope/document.
            if (body.startsWith("{") || body.startsWith("[") || body.startsWith("<")) return false;
            String contentType = connection.getHeaderField("Content-Type");
            return contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).contains("text/html");
        } catch (Exception ignored) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static boolean isTomcatCommandLine(String commandLine, Path home) {
        return home != null && TomcatLifecycle.matches(commandLine, home);
    }

    private static long emitLog(Path file, long offset, OperationListener listener) {
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            if (!Files.isRegularFile(file)) return offset;
            long length = input.length();
            long start = Math.min(Math.max(0L, offset), length);
            long readable = Math.min(length - start, 128L * 1024L);
            if (readable <= 0L) return start;
            byte[] bytes = new byte[(int) readable];
            input.seek(start);
            input.readFully(bytes);
            listener.onLog(new String(bytes, StandardCharsets.UTF_8));
            return start + readable;
        } catch (Exception exception) {
            return offset;
        }
    }

    private static String readLimited(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = input.read(buffer)) >= 0 && output.size() < limit) {
            output.write(buffer, 0, Math.min(read, limit - output.size()));
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static String message(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    private static final class Resp {
        private final InputStream input;
        private final OutputStream output;
        private Resp(InputStream input, OutputStream output) {
            this.input = new BufferedInputStream(input); this.output = new BufferedOutputStream(output);
        }
        private void expect(String expected, String... parts) throws IOException {
            String actual = command(parts);
            if (!expected.equalsIgnoreCase(actual)) throw new IOException("Redis 返回 " + actual);
        }
        private String command(String[] parts) throws IOException {
            output.write(("*" + parts.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                output.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
                output.write(bytes); output.write('\r'); output.write('\n');
            }
            output.flush();
            int type = input.read();
            String line = line();
            if (type == '-') throw new IOException(line);
            if (type != '+' && type != ':') throw new IOException("Redis 响应格式不受支持");
            return line;
        }
        private String line() throws IOException {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            int previous = -1;
            while (true) {
                int current = input.read();
                if (current < 0) throw new IOException("Redis 响应不完整");
                if (previous == '\r' && current == '\n') break;
                if (previous >= 0) output.write(previous);
                previous = current;
            }
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
