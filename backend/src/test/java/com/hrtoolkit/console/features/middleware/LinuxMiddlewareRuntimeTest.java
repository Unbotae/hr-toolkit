package com.hrtoolkit.console.features.middleware;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LinuxMiddlewareRuntimeTest {
    @TempDir Path temporaryDirectory;

    @Test
    void acceptsTheStandardHrFrontendEntryNamesCaseInsensitively() throws Exception {
        Path frontend = temporaryDirectory.resolve("webapp");
        Files.createDirectories(frontend);
        Files.write(frontend.resolve("Index.html"), "ready".getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().getPaths().setFrontendDirectory(frontend.toString());
        Map<String, String> stages = new LinkedHashMap<String, String>();

        LinuxMiddlewareRuntime.verifyFrontend(config, new MiddlewareRuntime.OperationListener() {
            @Override public void onStage(String key, String status, String message) { stages.put(key, status); }
            @Override public void onLog(String line) { }
        });

        assertThat(stages).containsEntry("FRONTEND", "SUCCEEDED");
    }

    @Test
    void requiresTheHrBusinessProbeInsteadOfAContextRedirect() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/longshine/", exchange -> {
            exchange.getResponseHeaders().add("Location", "/longshine/Index.html");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/longshine/api/Com/GetCustTag", exchange -> {
            byte[] body = "hcm".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            assertThat(LinuxMiddlewareRuntime.applicationReady(port)).isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsAnEmptyBusinessProbeResponse() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/longshine/api/Com/GetCustTag", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            assertThat(LinuxMiddlewareRuntime.applicationReady(server.getAddress().getPort())).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void passesTheBoundApplicationConfigToTomcatScripts() {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().setApplicationConfigPath("/opt/hr3/config/application.yml");
        ProcessBuilder builder = new ProcessBuilder("sh", "-c", "true");
        builder.environment().put("CATALINA_OPTS", "-Xmx256m");

        LinuxMiddlewareRuntime.applyExternalApplicationConfig(builder, config);

        assertThat(builder.environment().get("CATALINA_OPTS"))
                .isEqualTo("-Xmx256m -Dspring.config.location=/opt/hr3/config/application.yml");
    }
}
