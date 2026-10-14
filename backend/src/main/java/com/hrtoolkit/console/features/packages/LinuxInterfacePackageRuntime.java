package com.hrtoolkit.console.features.packages;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class LinuxInterfacePackageRuntime implements InterfacePackageRuntime {
    @Override public Status status(ToolkitConfig.InterfacePackage config) {
        boolean process = false;
        try { process = !matchingPids(Paths.get("/proc"), Paths.get(config.getJarPath())).isEmpty(); } catch (Exception ignored) { }
        boolean port = config.getPort() == null || config.getPort() <= 0 || listening(config.getPort());
        boolean health = blank(config.getHealthUrl()) || healthy(config.getHealthUrl());
        return new Status(process, port, health, process ? "接口进程已运行" : "未找到接口进程");
    }
    @Override public void stop(ToolkitConfig.InterfacePackage config, LineListener listener) throws Exception {
        signal(config, false, listener);
        long deadline = System.currentTimeMillis() + 15_000L;
        while (status(config).isRunning() && System.currentTimeMillis() < deadline) Thread.sleep(500L);
        if (status(config).isRunning()) {
            listener.onLine("接口进程未在限定时间退出，执行强制结束");
            signal(config, true, listener);
            long forceDeadline = System.currentTimeMillis() + 5000L;
            while (status(config).isRunning() && System.currentTimeMillis() < forceDeadline) Thread.sleep(200L);
            if (status(config).isRunning()) throw new IllegalStateException("接口进程强制结束后仍在运行");
        }
    }

    static List<String> matchingPids(Path proc, Path jar) throws Exception {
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

    private static void signal(ToolkitConfig.InterfacePackage config, boolean force, LineListener listener) throws Exception {
        List<String> pids = matchingPids(Paths.get("/proc"), Paths.get(config.getJarPath()));
        for (String pid : pids) {
            if (!matchingPids(Paths.get("/proc"), Paths.get(config.getJarPath())).contains(pid)) continue;
            Result result = command("kill " + (force ? "-KILL " : "-TERM ") + pid);
            if (!blank(result.output)) listener.onLine(result.output);
            if (result.exit != 0 && matchingPids(Paths.get("/proc"), Paths.get(config.getJarPath())).contains(pid))
                throw new IllegalStateException("接口进程无权停止或执行失败：" + result.output);
        }
    }
    @Override public void start(ToolkitConfig.InterfacePackage config, Path workingDirectory, LineListener listener) throws Exception {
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
                + (last == null || !last.isRunning() ? "未找到目标进程"
                : !last.isPortListening() ? "端口尚未监听" : "健康检查未通过"));
    }
    private static Result command(String command) throws Exception {
        Process process = new ProcessBuilder("/bin/sh", "-lc", command).redirectErrorStream(true).start();
        String output = read(process.getInputStream(), 256 * 1024);
        if (!process.waitFor(120, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new IllegalStateException("接口命令执行超时"); }
        return new Result(process.exitValue(), output.trim());
    }
    private static boolean listening(int port) { try (Socket socket = new Socket()) { socket.connect(new InetSocketAddress("127.0.0.1", port), 2000); return true; } catch (Exception ignored) { return false; } }
    private static boolean healthy(String address) { HttpURLConnection connection=null; try { connection=(HttpURLConnection)new URL(address).openConnection(); connection.setConnectTimeout(2500); connection.setReadTimeout(2500); int code=connection.getResponseCode(); return code>=200&&code<300; } catch(Exception ignored){return false;} finally {if(connection!=null)connection.disconnect();} }
    private static String read(InputStream input,int limit)throws Exception{ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buffer=new byte[4096];int read;while((read=input.read(buffer))>=0&&out.size()<limit)out.write(buffer,0,Math.min(read,limit-out.size()));return new String(out.toByteArray(), StandardCharsets.UTF_8);}
    private static String shell(String value){return "'"+(value==null?"":value).replace("'","'\"'\"'")+"'";} private static boolean blank(String value){return value==null||value.trim().isEmpty();}
    private static final class Result{final int exit;final String output;Result(int exit,String output){this.exit=exit;this.output=output;}}
}
