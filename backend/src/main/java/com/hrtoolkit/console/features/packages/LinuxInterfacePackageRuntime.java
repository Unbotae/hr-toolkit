package com.hrtoolkit.console.features.packages;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.maintenance.LinuxProcessSockets;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class LinuxInterfacePackageRuntime implements InterfacePackageRuntime {
    private final Path proc;
    private final LinuxProcessSockets.SocketLinkReader socketLinks;

    public LinuxInterfacePackageRuntime() {
        this(Paths.get("/proc"), path -> Files.readSymbolicLink(path).toString());
    }

    LinuxInterfacePackageRuntime(Path proc, LinuxProcessSockets.SocketLinkReader socketLinks) {
        this.proc = proc;
        this.socketLinks = socketLinks;
    }

    @Override public Status status(ToolkitConfig.InterfacePackage config) {
        boolean process = false;
        boolean port = false;
        String detail = "未找到接口进程";
        try {
            Path jar = Paths.get(config.getJarPath());
            List<String> pids = matchingPids(proc, jar);
            process = !pids.isEmpty();
            if (process) {
                if (config.getPort() == null || config.getPort() < 1 || config.getPort() > 65535)
                    detail = "未配置可验证归属的接口监听端口";
                else {
                    port = ownsListener(pids, jar, config.getPort());
                    detail = port ? "接口进程及其监听端口已确认" : "目标接口进程尚未持有配置端口的监听 socket";
                }
            }
        } catch (Exception exception) {
            detail = "无法验证接口进程/端口归属：" + exception.getClass().getSimpleName() + ": " + exception.getMessage();
        }
        boolean health = blank(config.getHealthUrl()) ? port : healthy(config.getHealthUrl());
        if (port && health && !blank(config.getHealthUrl())) {
            try {
                Path jar = Paths.get(config.getJarPath());
                List<String> pids = matchingPids(proc, jar);
                process = !pids.isEmpty();
                port = process && ownsListener(pids, jar, config.getPort());
                if (!port) detail = "健康检查后目标进程或其监听端口已失效";
            } catch (Exception exception) {
                port = false;
                detail = "健康检查后无法复核端口归属：" + exception.getClass().getSimpleName() + ": " + exception.getMessage();
            }
        }
        return new Status(process, port, health, detail);
    }
    @Override public void stop(ToolkitConfig.InterfacePackage config, LineListener listener) throws Exception {
        signal(config, false, listener);
        if (!awaitExit(config, 15_000L, 500L)) {
            listener.onLine("接口进程未在限定时间退出，执行强制结束");
            signal(config, true, listener);
            if (!awaitExit(config, 5000L, 200L)) throw new IllegalStateException("接口进程强制结束后仍在运行");
        }
    }

    private boolean awaitExit(ToolkitConfig.InterfacePackage config, long timeoutMillis, long intervalMillis) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (matchingPids(proc, Paths.get(config.getJarPath())).isEmpty()) return true;
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(intervalMillis)));
        }
        return matchingPids(proc, Paths.get(config.getJarPath())).isEmpty();
    }

    private boolean ownsListener(List<String> pids, Path jar, int port) throws IOException {
        for (String pid : pids) {
            if (LinuxProcessSockets.ownsListener(proc.resolve(pid), port, socketLinks,
                    () -> matchingPids(proc, jar).contains(pid))) return true;
        }
        return false;
    }

    static List<String> matchingPids(Path proc, Path jar) throws IOException {
        Path target = jar.toAbsolutePath().normalize();
        List<String> pids = new ArrayList<String>();
        try (java.nio.file.DirectoryStream<Path> entries = Files.newDirectoryStream(proc)) {
            for (Path entry : entries) {
                if (!entry.getFileName().toString().matches("[0-9]+")) continue;
                try {
                    String[] arguments = new String(Files.readAllBytes(entry.resolve("cmdline")), StandardCharsets.UTF_8).split("\u0000");
                    if (arguments.length == 0 || !"java".equals(Paths.get(arguments[0]).getFileName().toString())) continue;
                    for (int index = 1; index + 1 < arguments.length; index++) {
                        if (!"-jar".equals(arguments[index])) continue;
                        Path candidate = Paths.get(arguments[index + 1]);
                        if (!candidate.isAbsolute()) candidate = entry.resolve("cwd").toRealPath().resolve(candidate);
                        if (candidate.toAbsolutePath().normalize().equals(target)) pids.add(entry.getFileName().toString());
                        break;
                    }
                } catch (Exception ignored) {
                    // A process may exit or be hidden from the current runtime user.
                }
            }
        }
        return pids;
    }

    private void signal(ToolkitConfig.InterfacePackage config, boolean force, LineListener listener) throws Exception {
        List<String> pids = matchingPids(proc, Paths.get(config.getJarPath()));
        for (String pid : pids) {
            if (!matchingPids(proc, Paths.get(config.getJarPath())).contains(pid)) continue;
            Result result = command("kill " + (force ? "-KILL " : "-TERM ") + pid);
            if (!blank(result.output)) listener.onLine(result.output);
            if (result.exit != 0 && matchingPids(proc, Paths.get(config.getJarPath())).contains(pid))
                throw new IllegalStateException("接口进程无权停止或执行失败：" + result.output);
        }
    }
    @Override public void start(ToolkitConfig.InterfacePackage config, Path workingDirectory, LineListener listener) throws Exception {
        if (config.getPort() == null || config.getPort() < 1 || config.getPort() > 65535)
            throw new IllegalArgumentException("接口启动前必须配置有效监听端口（1 至 65535），以验证目标进程归属");
        Result started = command("cd " + shell(workingDirectory.toString()) + " && " + config.getStartCommand());
        if (!blank(started.output)) listener.onLine(started.output);
        if (started.exit != 0) throw new IllegalStateException("接口启动命令退出码 " + started.exit);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.getStartupTimeoutSeconds());
        Status last = null;
        while (System.nanoTime() < deadline) {
            Status status = status(config);
            last = status;
            if (status.isRunning() && status.isPortListening() && status.isHealthy()) return;
            Thread.sleep(1000L);
        }
        throw new IllegalStateException("接口包启动验证超时（" + config.getStartupTimeoutSeconds() + " 秒）："
                + (last == null ? "未找到目标进程"
                : !last.isRunning() || !last.isPortListening() ? last.getDetail() : "健康检查未通过"));
    }
    private static Result command(String command) throws Exception {
        Process process = new ProcessBuilder("/bin/sh", "-lc", command).redirectErrorStream(true).start();
        return command(process, TimeUnit.SECONDS.toMillis(120));
    }
    static Result command(Process process, long timeoutMillis) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        FutureTask<String> output = new FutureTask<String>(() -> read(process.getInputStream(), 256 * 1024));
        Thread reader = new Thread(output, "interface-command-output");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS))
                throw new IllegalStateException("接口命令执行超时（" + timeoutMillis + " 毫秒）；仅结束本次命令进程，子服务需显式停止");
            try {
                return new Result(process.exitValue(), output.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS).trim());
            } catch (TimeoutException exception) {
                IllegalStateException failure = new IllegalStateException("接口命令输出读取超时（" + timeoutMillis + " 毫秒）；请将后台服务输出重定向到日志文件，子服务需显式停止");
                // Callers unwrap causes for display; retain the actionable message and the diagnostic.
                failure.addSuppressed(exception);
                throw failure;
            } catch (ExecutionException exception) {
                throw new IOException("接口命令输出读取失败", exception.getCause());
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw exception;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            output.cancel(true);
            // Closing an inherited pipe can also block; cleanup must not hold the operation open.
            Thread cleanup = new Thread(() -> {
                for (java.io.Closeable stream : new java.io.Closeable[] {
                        process.getOutputStream(), process.getInputStream(), process.getErrorStream() }) {
                    try { stream.close(); } catch (IOException ignored) { }
                }
            }, "interface-command-stream-cleanup");
            cleanup.setDaemon(true);
            cleanup.start();
        }
    }
    private static boolean healthy(String address) { HttpURLConnection connection=null; try { connection=(HttpURLConnection)new URL(address).openConnection(); connection.setConnectTimeout(2500); connection.setReadTimeout(2500); int code=connection.getResponseCode(); return code>=200&&code<300; } catch(Exception ignored){return false;} finally {if(connection!=null)connection.disconnect();} }
    private static String read(InputStream input,int limit)throws Exception{ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buffer=new byte[4096];int read;while((read=input.read(buffer))>=0){if(out.size()<limit)out.write(buffer,0,Math.min(read,limit-out.size()));}return new String(out.toByteArray(), StandardCharsets.UTF_8);}
    private static String shell(String value){return "'"+(value==null?"":value).replace("'","'\"'\"'")+"'";} private static boolean blank(String value){return value==null||value.trim().isEmpty();}
    static final class Result{final int exit;final String output;Result(int exit,String output){this.exit=exit;this.output=output;}}
}
