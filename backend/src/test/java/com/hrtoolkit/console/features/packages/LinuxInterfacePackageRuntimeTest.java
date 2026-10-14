package com.hrtoolkit.console.features.packages;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import com.sun.net.httpserver.HttpServer;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import static org.assertj.core.api.Assertions.assertThat;

class LinuxInterfacePackageRuntimeTest {
    @TempDir Path temporary;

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
