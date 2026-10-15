package com.hrtoolkit.console.features.packages;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import java.nio.file.AccessDeniedException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.time.Duration;
import com.sun.net.httpserver.HttpServer;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class LinuxInterfacePackageRuntimeTest {
    @TempDir Path temporary;

    @Test
    void startRejectsMissingOrInvalidPortBeforeLaunchingACommand() {
        for (Integer port : new Integer[] { null, 0, -1, 65536 }) {
            ToolkitConfig.InterfacePackage config = new ToolkitConfig.InterfacePackage();
            config.setJarPath(temporary.resolve("interface.jar").toString());
            config.setPort(port);
            config.setStartCommand("this-command-must-not-run");
            config.setStartupTimeoutSeconds(1800);
            assertThatThrownBy(() -> fixtureRuntime().start(config, temporary, line -> { }))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("端口");
        }
    }

    @Test
    void runningCommandWithBlockedStdoutTimesOutAndOnlyDestroysThatCommand() {
        BlockingOutput output = new BlockingOutput();
        CommandProcess process = new CommandProcess(output, false);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                    assertThatThrownBy(() -> LinuxInterfacePackageRuntime.command(process, 50))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("命令执行超时"));
            assertThat(process.destroys).hasValue(1);
        } finally { output.close(); }
    }

    @Test
    void exitedCommandWithInheritedStdoutCannotWaitForEofForever() {
        BlockingOutput output = new BlockingOutput();
        CommandProcess process = new CommandProcess(output, true);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                    assertThatThrownBy(() -> LinuxInterfacePackageRuntime.command(process, 50))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("输出读取超时")
                            .satisfies(failure -> {
                                Throwable root = failure;
                                while (root.getCause() != null) root = root.getCause();
                                assertThat(root.getMessage()).contains("输出读取超时");
                            }));
            assertThat(process.destroys).hasValue(0);
        } finally { output.close(); }
    }

    @Test
    void normalRedirectedBackgroundCommandReturnsExitAndOutput() throws Exception {
        CommandProcess process = new CommandProcess(new ByteArrayInputStream("started\n".getBytes(StandardCharsets.UTF_8)), true);
        LinuxInterfacePackageRuntime.Result result = LinuxInterfacePackageRuntime.command(process, 1000);
        assertThat(result.exit).isZero();
        assertThat(result.output).isEqualTo("started");
        assertThat(process.destroys).hasValue(0);
    }

    @Test
    void outputPastTheCaptureLimitIsDrainedWithoutGrowingTheResult() throws Exception {
        byte[] bytes = new byte[1024 * 1024]; java.util.Arrays.fill(bytes, (byte) 'x');
        ByteArrayInputStream output = new ByteArrayInputStream(bytes);
        LinuxInterfacePackageRuntime.Result result = LinuxInterfacePackageRuntime.command(new CommandProcess(output, true), 1000);
        assertThat(result.output).hasSize(256 * 1024);
        assertThat(output.available()).isZero();
    }

    private static final class BlockingOutput extends InputStream {
        private final CountDownLatch closed = new CountDownLatch(1);
        @Override public int read() throws IOException {
            try { closed.await(); return -1; }
            catch (InterruptedException exception) { Thread.currentThread().interrupt(); throw new IOException("interrupted", exception); }
        }
        @Override public void close() { closed.countDown(); }
    }

    private static final class CommandProcess extends Process {
        private final InputStream output;
        private volatile boolean exited;
        private final AtomicInteger destroys = new AtomicInteger();
        private CommandProcess(InputStream output, boolean exited) { this.output = output; this.exited = exited; }
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public InputStream getInputStream() { return output; }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() throws InterruptedException { while (!exited) Thread.sleep(10); return 0; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            if (!exited) unit.sleep(timeout);
            return exited;
        }
        @Override public int exitValue() { if (!exited) throw new IllegalThreadStateException(); return 0; }
        @Override public void destroy() { destroys.incrementAndGet(); exited = true; }
        @Override public Process destroyForcibly() { destroy(); return this; }
        @Override public boolean isAlive() { return !exited; }
    }

    private LinuxInterfacePackageRuntime fixtureRuntime() {
        return new LinuxInterfacePackageRuntime(temporary, path ->
                new String(Files.readAllBytes(path), StandardCharsets.US_ASCII));
    }

    private ToolkitConfig.InterfacePackage interfaceProcess(int port) throws Exception {
        ToolkitConfig.InterfacePackage config = new ToolkitConfig.InterfacePackage();
        config.setJarPath(temporary.resolve("interface.jar").toString());
        config.setPort(port);
        process("201", "java", "-jar", config.getJarPath());
        Files.write(temporary.resolve("201/stat"),
                "201 (java) S 1 1 1 0 -1 0 0 0 0 0 0 0 0 0 20 0 1 0 12345 0".getBytes(StandardCharsets.US_ASCII));
        Path fd = Files.createDirectories(temporary.resolve("201/fd")).resolve("7");
        Files.write(fd, "socket:[12345]".getBytes(StandardCharsets.US_ASCII));
        Files.createDirectories(temporary.resolve("201/net"));
        return config;
    }

    private void tcp(String table, String address, int port, String state, String inode) throws Exception {
        String row = "  sl local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n"
                + "  0: " + address + ":" + String.format("%04X", port)
                + " 00000000:0000 " + state + " 00000000:00000000 00:00000000 00000000 1000 0 " + inode + "\n";
        Files.write(temporary.resolve("201/net/" + table), row.getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void liveTargetCannotBorrowAnotherProcessesListener() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        try {
            ToolkitConfig.InterfacePackage config = interfaceProcess(server.getAddress().getPort());
            tcp("tcp", "0100007F", config.getPort(), "0A", "99999");
            InterfacePackageRuntime.Status status = fixtureRuntime().status(config);
            assertThat(status.isRunning()).isTrue();
            assertThat(status.isPortListening()).isFalse();
            assertThat(status.isHealthy()).isFalse();
        } finally { server.stop(0); }
    }

    @Test
    void targetOwnedIpv4ListenerIsReadinessWithoutAnOptionalHealthUrl() throws Exception {
        ToolkitConfig.InterfacePackage config = interfaceProcess(19095);
        tcp("tcp", "00000000", 19095, "0A", "12345");
        InterfacePackageRuntime.Status status = fixtureRuntime().status(config);
        assertThat(status.isRunning()).isTrue();
        assertThat(status.isPortListening()).isTrue();
        assertThat(status.isHealthy()).isTrue();
    }

    @Test
    void targetOwnedIpv6AndMappedIpv4ListenersDoNotRequireIpv4Loopback() throws Exception {
        ToolkitConfig.InterfacePackage config = interfaceProcess(19095);
        for (String address : new String[] { "00000000000000000000000000000000",
                "00000000000000000000000001000000", "0000000000000000FFFF00000100007F" }) {
            tcp("tcp6", address, 19095, "0A", "12345");
            assertThat(fixtureRuntime().status(config).isPortListening()).as(address).isTrue();
        }
    }

    @Test
    void establishedSocketOrWrongPortIsNotReadiness() throws Exception {
        ToolkitConfig.InterfacePackage config = interfaceProcess(19095);
        tcp("tcp", "00000000", 19095, "01", "12345");
        assertThat(fixtureRuntime().status(config).isPortListening()).isFalse();
        tcp("tcp", "00000000", 19096, "0A", "12345");
        assertThat(fixtureRuntime().status(config).isPortListening()).isFalse();
    }

    @Test
    void unreadableSocketOwnershipIsAnExplicitFailureNotReadiness() throws Exception {
        ToolkitConfig.InterfacePackage config = interfaceProcess(19095);
        tcp("tcp", "00000000", 19095, "0A", "12345");
        LinuxInterfacePackageRuntime runtime = new LinuxInterfacePackageRuntime(temporary,
                path -> { throw new AccessDeniedException(path.toString()); });
        InterfacePackageRuntime.Status status = runtime.status(config);
        assertThat(status.isRunning()).isTrue();
        assertThat(status.isPortListening()).isFalse();
        assertThat(status.getDetail()).contains("AccessDeniedException");
    }

    @Test
    void aTargetExitingDuringHealthCheckCannotReturnReady() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ready", exchange -> {
            Files.delete(temporary.resolve("201/cmdline"));
            exchange.sendResponseHeaders(200, -1); exchange.close();
        });
        server.start();
        try {
            ToolkitConfig.InterfacePackage config = interfaceProcess(server.getAddress().getPort());
            tcp("tcp", "00000000", config.getPort(), "0A", "12345");
            config.setHealthUrl("http://127.0.0.1:" + config.getPort() + "/ready");
            assertThat(fixtureRuntime().status(config).isPortListening()).isFalse();
        } finally { server.stop(0); }
    }

    @Test
    void changedPidIdentityOrDisappearingDescriptorCannotProveOwnership() throws Exception {
        ToolkitConfig.InterfacePackage config = interfaceProcess(19095);
        tcp("tcp", "00000000", 19095, "0A", "12345");
        LinuxInterfacePackageRuntime runtime = new LinuxInterfacePackageRuntime(temporary, path -> {
            Path stat = temporary.resolve("201/stat");
            String content = new String(Files.readAllBytes(stat), StandardCharsets.US_ASCII);
            Files.write(stat, content.replace("12345", "67890").getBytes(StandardCharsets.US_ASCII));
            return "socket:[12345]";
        });
        assertThat(runtime.status(config).isPortListening()).isFalse();
        Files.delete(temporary.resolve("201/fd/7"));
        assertThat(fixtureRuntime().status(config).isPortListening()).isFalse();
    }

    @Test
    void stopNeverProbesHealthWhenTheProcessIsAlreadyGone() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ready", exchange -> {
            requests.incrementAndGet(); exchange.sendResponseHeaders(200, -1); exchange.close();
        });
        server.start();
        try {
            ToolkitConfig.InterfacePackage config = new ToolkitConfig.InterfacePackage();
            config.setJarPath(temporary.resolve("gone.jar").toString());
            config.setHealthUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/ready");
            fixtureRuntime().stop(config, line -> { });
            assertThat(requests).hasValue(0);
        } finally { server.stop(0); }
    }

    @Test
    void onlyMatchesTheExactJavaJarArgumentNotQueriesOrSimilarNames() throws Exception {
        Path target = temporary.resolve("app/longshine-api.jar").toAbsolutePath();
        process("201", "/opt/java/bin/java", "-Xmx128m", "-jar", target.toString());
        process("202", "/bin/sh", "-lc", "pgrep -f " + target);
        process("203", "java", "-jar", target + ".backup");
        process("204", "java", "-Dpath=" + target, "-jar", temporary.resolve("other.jar").toString());
        Path relative = Files.createDirectories(temporary.resolve("205/cwd"));
        process("205", "java", "-jar", "relative.jar");
        assertThat(LinuxInterfacePackageRuntime.matchingPids(temporary, target)).containsExactly("201");
        assertThat(LinuxInterfacePackageRuntime.matchingPids(temporary, relative.resolve("relative.jar"))).containsExactly("205");
    }

    private void process(String pid, String... arguments) throws Exception {
        Path directory = Files.createDirectories(temporary.resolve(pid));
        Files.write(directory.resolve("cmdline"), (String.join("\u0000", arguments) + "\u0000").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void anUnrelatedListenerIsNotTheInterfacePortEvenWhenItsHealthReturnsOk() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ready", exchange -> { exchange.sendResponseHeaders(200, -1); exchange.close(); });
        server.start();
        try {
            ToolkitConfig.InterfacePackage config = new ToolkitConfig.InterfacePackage();
            config.setJarPath(temporary.resolve("not-running.jar").toString());
            config.setPort(server.getAddress().getPort());
            config.setHealthUrl("http://127.0.0.1:" + config.getPort() + "/ready");
            assertThat(new LinuxInterfacePackageRuntime().status(config).isPortListening()).isFalse();
        } finally { server.stop(0); }
    }

    @Test
    void missingPortAndHealthAreNotReadinessEvidence() {
        ToolkitConfig.InterfacePackage config = new ToolkitConfig.InterfacePackage();
        config.setJarPath(temporary.resolve("not-running.jar").toString());
        InterfacePackageRuntime.Status status = new LinuxInterfacePackageRuntime().status(config);
        assertThat(status.isPortListening()).isFalse();
        assertThat(status.isHealthy()).isFalse();
    }

    @Test
    void missingOrRejectedHealthEndpointDoesNotCountAsHealthy() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ready", exchange -> { exchange.sendResponseHeaders(200, -1); exchange.close(); });
        server.createContext("/denied", exchange -> { exchange.sendResponseHeaders(403, -1); exchange.close(); });
        server.start();
        try {
            ToolkitConfig.InterfacePackage config = new ToolkitConfig.InterfacePackage();
            config.setJarPath(temporary.resolve("not-running.jar").toString());
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            LinuxInterfacePackageRuntime runtime = new LinuxInterfacePackageRuntime();
            config.setHealthUrl(base + "/ready");
            assertThat(runtime.status(config).isHealthy()).isTrue();
            config.setHealthUrl(base + "/missing");
            assertThat(runtime.status(config).isHealthy()).isFalse();
            config.setHealthUrl(base + "/denied");
            assertThat(runtime.status(config).isHealthy()).isFalse();
        } finally { server.stop(0); }
    }
}
