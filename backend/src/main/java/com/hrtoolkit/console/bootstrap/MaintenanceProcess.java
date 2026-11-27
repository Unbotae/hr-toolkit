package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.middleware.LinuxMiddlewareRuntime;
import com.hrtoolkit.console.features.middleware.MiddlewareControlService;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Node-owned child process with a loopback-only service and lifetime tied to its input pipe. */
public final class MaintenanceProcess implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LOOPBACK = "127.0.0.1";
    private static final String ROUTE = "/middleware";
    private static final Pattern CAPABILITY = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final Process process;
    private final int port;
    private final String capability;

    private MaintenanceProcess(Process process, int port, String capability) {
        this.process = process;
        this.port = port;
        this.capability = capability;
    }

    static MaintenanceProcess start(Path configuration, Path nodeWork) throws IOException {
        Path work = nodeWork.toAbsolutePath().normalize();
        Path workerDirectory = Files.createDirectories(work.resolve("maintenance"));
        String executable = File.separatorChar == '\\' ? "java.exe" : "java";
        Path java = Paths.get(System.getProperty("java.home"), "bin", executable);
        Process process = new ProcessBuilder(java.toString(), "-cp", absoluteClassPath(),
                MaintenanceProcess.class.getName(), configuration.toAbsolutePath().normalize().toString(),
                work.toString()).directory(workerDirectory.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            String capability = Base64.getUrlEncoder().withoutPadding().encodeToString(key);
            OutputStream owner = process.getOutputStream();
            owner.write((capability + "\n").getBytes(StandardCharsets.US_ASCII));
            owner.flush();
            return new MaintenanceProcess(process, awaitPort(process), capability);
        } catch (IOException | RuntimeException failure) {
            stop(process);
            throw failure;
        }
    }

    JsonNode middlewareStatus() throws IOException {
        if (!process.isAlive()) {
            throw new IOException("维护进程已停止");
        }
        HttpURLConnection request = (HttpURLConnection) new URL(
                "http", LOOPBACK, port, ROUTE).openConnection(Proxy.NO_PROXY);
        request.setInstanceFollowRedirects(false);
        request.setConnectTimeout(2000);
        request.setReadTimeout(15000);
        request.setRequestProperty("Authorization", "Bearer " + capability);
        try {
            if (request.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("维护进程读取中间件状态失败");
            }
            try (InputStream body = request.getInputStream()) {
                return JSON.readTree(body);
            }
        } finally {
            request.disconnect();
        }
    }

    boolean isAlive() {
        return process.isAlive();
    }

    int port() {
        return port;
    }

    @Override
    public synchronized void close() {
        stop(process);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("维护进程需要节点配置和工作目录");
        }
        BufferedReader owner = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        String capability = owner.readLine();
        if (capability == null || !CAPABILITY.matcher(capability).matches()) {
            throw new IllegalArgumentException("维护进程启动令牌无效");
        }
        ToolkitConfig config;
        try {
            config = new YamlConfigStore(Paths.get(args[0])).load();
        } catch (IOException failure) {
            System.err.println("维护进程无法读取节点配置");
            return;
        }
        Path work = Paths.get(args[1]);
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        try (MiddlewareControlService middleware = new MiddlewareControlService(config, new LinuxMiddlewareRuntime(work),
                records, work.resolve("middleware"), Runnable::run, Instant::now)) {
            HttpServer server = HttpServer.create(new InetSocketAddress(LOOPBACK, 0), 16);
            byte[] authorization = ("Bearer " + capability).getBytes(StandardCharsets.US_ASCII);
            server.createContext(ROUTE, request -> serve(request, authorization, middleware));
            try {
                server.start();
                System.out.println("READY " + server.getAddress().getPort());
                System.out.flush();
                // The parent holds this pipe open. EOF also stops the worker when the parent exits unexpectedly.
                while (owner.read() != -1) {
                    // No commands are accepted on this pipe.
                }
            } finally {
                server.stop(0);
            }
        }
    }

    private static void serve(HttpExchange request, byte[] authorization, MiddlewareControlService middleware) throws IOException {
        try {
            String seen = request.getRequestHeaders().getFirst("Authorization");
            if (seen == null || !MessageDigest.isEqual(authorization, seen.getBytes(StandardCharsets.US_ASCII))) {
                request.sendResponseHeaders(403, -1);
                return;
            }
            if (!ROUTE.equals(request.getRequestURI().getRawPath()) || request.getRequestURI().getRawQuery() != null
                    || !"GET".equals(request.getRequestMethod())) {
                request.sendResponseHeaders(404, -1);
                return;
            }
            byte[] response = JSON.writeValueAsBytes(middleware.view());
            request.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            request.sendResponseHeaders(200, response.length);
            request.getResponseBody().write(response);
        } finally {
            request.close();
        }
    }

    private static int awaitPort(Process process) throws IOException {
        CompletableFuture<Integer> port = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader output = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.US_ASCII))) {
                String ready = output.readLine();
                if (ready == null || !ready.matches("READY [0-9]{1,5}")) {
                    throw new IOException("维护进程未报告启动成功");
                }
                int number = Integer.parseInt(ready.substring("READY ".length()));
                if (number < 1 || number > 65535) {
                    throw new IOException("维护进程端口无效");
                }
                port.complete(number);
            } catch (IOException failure) {
                port.completeExceptionally(failure);
            }
        }, "hr-toolkit-maintenance-startup");
        reader.setDaemon(true);
        reader.start();
        try {
            return port.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("维护进程启动等待已中断", failure);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IOException("维护进程启动失败", failure);
        }
    }

    private static String absoluteClassPath() {
        StringJoiner result = new StringJoiner(File.pathSeparator);
        for (String entry : System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator), -1)) {
            result.add(Paths.get(entry).toAbsolutePath().normalize().toString());
        }
        return result.toString();
    }

    private static void stop(Process process) {
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // An exited child may have closed the pipe already.
        }
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException failure) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
