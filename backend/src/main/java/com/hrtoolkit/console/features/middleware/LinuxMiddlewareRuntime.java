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
import java.nio.file.DirectoryStream;
import java.util.concurrent.TimeUnit;

public final class LinuxMiddlewareRuntime implements MiddlewareRuntime {
    private static final int CONNECT_TIMEOUT_MILLIS = 3000;
    private static final long TOMCAT_TIMEOUT_MILLIS = 120000L;
    // HR cold starts can spend several minutes deploying the WAR and opening the first datasource.
    private static final long APPLICATION_TIMEOUT_MILLIS = 900000L;
    private static final long STOP_TIMEOUT_MILLIS = 60000L;
    private final RuntimeComponentProbe componentProbe;

    public LinuxMiddlewareRuntime(Path workDirectory) { this.componentProbe = new RuntimeComponentProbe(workDirectory); }

    static long applicationTimeoutMillis(ToolkitConfig config) {
        int seconds = config.getInitialization().getPaths().getTomcatStartupTimeoutSeconds();
        if (seconds < 60 || seconds > 3600) throw new IllegalArgumentException("应用启动等待时间应为 60 至 3600 秒");
        return TimeUnit.SECONDS.toMillis(seconds);
    }

    @Override
    public TomcatStatus tomcatStatus(ToolkitConfig config) {
        TomcatObservation value = componentProbe.tomcat(config.getInitialization().getPaths().getTomcatHome());
        return new TomcatStatus(value.getStatus(), value.getPort(), System.getProperty("user.name"), value.getError());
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
        operateTomcat(config, action, listener, true);
    }

    @Override
    public void startTomcatForWar(ToolkitConfig config, OperationListener listener) throws Exception {
        operateTomcat(config, "START", listener, false);
    }

    private void operateTomcat(ToolkitConfig config, String action, OperationListener listener,
                               boolean checkFrontend) throws Exception {
        long applicationTimeout = "STOP".equals(action) ? APPLICATION_TIMEOUT_MILLIS : applicationTimeoutMillis(config);
        Path home = Paths.get(config.getInitialization().getPaths().getTomcatHome()).toAbsolutePath().normalize();
        Path catalina = home.resolve("logs").resolve("catalina.out");
        long logOffset = Files.isRegularFile(catalina) ? Files.size(catalina) : 0L;
        if ("STOP".equals(action) || "RESTART".equals(action)) {
            listener.onStage("TOMCAT", "RUNNING", "正在停止 Tomcat");
            runScript(home.resolve("bin").resolve("shutdown.sh"), home, config, listener);
            awaitTomcat(config, false, STOP_TIMEOUT_MILLIS, catalina, logOffset, listener);
            listener.onStage("TOMCAT", "SUCCEEDED", "Tomcat 已停止");
            if ("STOP".equals(action)) return;
        }
        listener.onStage("TOMCAT", "RUNNING", "正在启动 Tomcat");
        listener.onStage("APPLICATION", "WAITING", "等待 HR 应用响应");
        if (checkFrontend) listener.onStage("FRONTEND", "WAITING", "等待前端资源就绪");
        logOffset = Files.isRegularFile(catalina) ? Files.size(catalina) : 0L;
        long startupStartedAt = System.currentTimeMillis();
        runScript(home.resolve("bin").resolve("startup.sh"), home, config, listener);
        awaitTomcat(config, true, TOMCAT_TIMEOUT_MILLIS, catalina, logOffset, listener);
        listener.onStage("TOMCAT", "SUCCEEDED", "Tomcat 进程和端口已就绪");
        listener.onStage("APPLICATION", "RUNNING", "正在等待 HR 应用响应");
        awaitApplication(config, applicationTimeout, home, catalina, logOffset, startupStartedAt, listener);
        listener.onStage("APPLICATION", "SUCCEEDED", "HR 应用已响应");
        if (checkFrontend) verifyFrontend(config, listener);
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
        Process process = builder.start();
        String output = readLimited(process.getInputStream(), 128 * 1024);
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroy();
            throw new IllegalStateException("Tomcat 脚本执行超时");
        }
        if (!output.trim().isEmpty()) listener.onLog(output.trim());
        if (process.exitValue() != 0) throw new IllegalStateException("Tomcat 脚本退出码 " + process.exitValue());
    }

    static void applyExternalApplicationConfig(ProcessBuilder builder, ToolkitConfig config) {
        if (builder == null || config == null || config.getInitialization() == null) return;
        String applicationConfig = config.getInitialization().getApplicationConfigPath();
        if (blank(applicationConfig)) return;
        String option = "-Dspring.config.location=" + applicationConfig.trim();
        String existing = builder.environment().get("CATALINA_OPTS");
        if (existing == null || existing.trim().isEmpty()) {
            builder.environment().put("CATALINA_OPTS", option);
        } else if (!existing.contains("-Dspring.config.location=")) {
            builder.environment().put("CATALINA_OPTS", existing + " " + option);
        }
    }

    private void awaitTomcat(ToolkitConfig config, boolean running, long timeout, Path log, long offset,
                             OperationListener listener) throws Exception {
        long deadline = System.currentTimeMillis() + timeout;
        long cursor = offset;
        while (System.currentTimeMillis() < deadline) {
            cursor = emitLog(log, cursor, listener);
            boolean current = "RUNNING".equals(tomcatStatus(config).getStatus());
            if (current == running) return;
            Thread.sleep(1000L);
        }
        throw new IllegalStateException(running ? "Tomcat 启动超时" : "Tomcat 停止超时");
    }

    private void awaitApplication(ToolkitConfig config, long timeout, Path home, Path log, long offset,
                                   long startupStartedAt, OperationListener listener) throws Exception {
        Integer port = tomcatStatus(config).getPort();
        if (port == null) throw new IllegalStateException("无法识别 Tomcat HTTP 端口");
        long deadline = System.currentTimeMillis() + timeout;
        long cursor = offset;
        while (System.currentTimeMillis() < deadline) {
            cursor = emitLog(log, cursor, listener);
            if (!tomcatProcessAlive(home)) {
                Path crashLog = latestJvmCrashLog(home, startupStartedAt);
                if (crashLog != null) {
                    listener.onLog("Tomcat JVM 崩溃日志：" + crashLog + "\n" + readTail(crashLog, 32 * 1024));
                    throw new IllegalStateException("Tomcat JVM 进程已退出，检测到崩溃日志：" + crashLog.getFileName());
                }
                throw new IllegalStateException("Tomcat 进程已退出，HR 应用未启动");
            }
            if (applicationReady(port)) return;
            Thread.sleep(1500L);
        }
        listener.onStage("APPLICATION", "FAILED", "HR 应用未在限定时间内响应");
        throw new IllegalStateException("HR 应用启动超时");
    }

    static void verifyFrontend(ToolkitConfig config, OperationListener listener) {
        String directory = config.getInitialization().getPaths().getFrontendDirectory();
        if (blank(directory)) {
            listener.onStage("FRONTEND", "SKIPPED", "未配置前端目录");
            return;
        }
        listener.onStage("FRONTEND", "RUNNING", "正在校验前端入口文件");
        Path root = Paths.get(directory).toAbsolutePath().normalize();
        boolean entryFound = false;
        try (java.nio.file.DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                if (("index.html".equals(name) || "login.html".equals(name) || "home.html".equals(name))
                        && Files.isRegularFile(entry) && Files.isReadable(entry)) {
                    entryFound = true;
                    break;
                }
            }
        } catch (IOException exception) {
            throw new IllegalStateException("前端目录读取失败：" + message(exception), exception);
        }
        if (entryFound) {
            listener.onStage("FRONTEND", "SUCCEEDED", "前端入口文件已就绪");
        } else {
            listener.onStage("FRONTEND", "FAILED", "前端目录中未找到可读取的入口文件");
            throw new IllegalStateException("前端资源校验失败");
        }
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
        if (commandLine == null || home == null) return false;
        String normalized = commandLine.replace('\0', ' ');
        String root = home.toAbsolutePath().normalize().toString();
        return normalized.contains("org.apache.catalina.startup.Bootstrap")
                && (normalized.contains("-Dcatalina.base=" + root)
                || normalized.contains("-Dcatalina.home=" + root));
    }

    private static boolean tomcatProcessAlive(Path home) {
        Path proc = Paths.get("/proc");
        if (!Files.isDirectory(proc)) return true;
        boolean sawProcessEntry = false;
        boolean readProcessEntry = false;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(proc)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!isNumeric(name)) continue;
                sawProcessEntry = true;
                try {
                    String commandLine = new String(Files.readAllBytes(entry.resolve("cmdline")), StandardCharsets.UTF_8);
                    readProcessEntry = true;
                    if (isTomcatCommandLine(commandLine, home)) return true;
                } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
        // hidepid and per-user proc policies can hide another account's cmdline. In that case
        // let the HTTP probe decide instead of reporting a false JVM crash immediately.
        if (sawProcessEntry && !readProcessEntry) return true;
        return false;
    }

    private static Path latestJvmCrashLog(Path home, long startedAt) {
        Path latest = null;
        long latestModified = 0L;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(home, "hs_err_pid*.log")) {
            for (Path entry : entries) {
                if (!Files.isRegularFile(entry)) continue;
                long modified = Files.getLastModifiedTime(entry).toMillis();
                if (modified >= startedAt - 1000L && modified >= latestModified) {
                    latest = entry;
                    latestModified = modified;
                }
            }
        } catch (IOException ignored) { }
        return latest;
    }

    private static String readTail(Path file, int limit) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            int start = Math.max(0, bytes.length - limit);
            return new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
        } catch (IOException exception) {
            return "无法读取崩溃日志：" + exception.getMessage();
        }
    }

    private static boolean isNumeric(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int index = 0; index < value.length(); index++) {
            if (!Character.isDigit(value.charAt(index))) return false;
        }
        return true;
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
