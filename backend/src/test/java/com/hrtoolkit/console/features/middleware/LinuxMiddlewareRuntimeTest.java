package com.hrtoolkit.console.features.middleware;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.maintenance.BackendApplicationProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class LinuxMiddlewareRuntimeTest {
    @TempDir Path temporaryDirectory;

    @Test
    void usesTheConfiguredColdStartupWindowAndRejectsUnboundedValues() {
        ToolkitConfig config = ToolkitConfig.defaults();
        assertThat(LinuxMiddlewareRuntime.applicationTimeoutMillis(config)).isEqualTo(900000L);
        config.getInitialization().getPaths().setTomcatStartupTimeoutSeconds(1800);
        assertThat(LinuxMiddlewareRuntime.applicationTimeoutMillis(config)).isEqualTo(1800000L);
        config.getInitialization().getPaths().setTomcatStartupTimeoutSeconds(3601);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> LinuxMiddlewareRuntime.applicationTimeoutMillis(config))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("60 至 3600");
    }

    @Test
    void reservesEnoughTimeForColdHrApplicationStartup() throws Exception {
        Field timeout = LinuxMiddlewareRuntime.class.getDeclaredField("APPLICATION_TIMEOUT_MILLIS");
        timeout.setAccessible(true);

        assertThat(timeout.getLong(null)).isGreaterThanOrEqualTo(300000L);
    }

    @Test
    void acceptsTheStandardHrFrontendEntryNamesCaseInsensitively() throws Exception {
        Path frontend = temporaryDirectory.resolve("webapp");
        Files.createDirectories(frontend);
        Files.write(frontend.resolve("Index.html"), "ready".getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().getPaths().setFrontendDirectory(frontend.toString());
        Map<String, String> stages = new LinkedHashMap<String, String>();
        java.util.List<String> transitions = new java.util.ArrayList<String>();

        LinuxMiddlewareRuntime.verifyFrontend(config, new MiddlewareRuntime.OperationListener() {
            @Override public void onStage(String key, String status, String message) { stages.put(key, status); transitions.add(key + ":" + status); }
            @Override public void onLog(String line) { }
        });

        assertThat(stages).containsEntry("FRONTEND", "SUCCEEDED");
        assertThat(transitions).containsExactly("FRONTEND:RUNNING", "FRONTEND:SUCCEEDED");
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
    void rejectsAJsonErrorEnvelopeEvenWhenTheProbeReturnsHttp200() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/longshine/api/Com/GetCustTag", exchange -> {
            byte[] body = "{\"success\":false,\"message\":\"database connection failed\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        try { assertThat(LinuxMiddlewareRuntime.applicationReady(server.getAddress().getPort())).isFalse(); }
        finally { server.stop(0); }
    }

    @Test
    void sharedTomcatProbeRejectsHtmlAndDoesNotFollowRedirects() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicBoolean redirect = new AtomicBoolean();
        AtomicBoolean followed = new AtomicBoolean();
        server.createContext("/longshine/api/Com/GetCustTag", exchange -> {
            if (redirect.get()) {
                exchange.getResponseHeaders().add("Location", "/pretend-healthy");
                exchange.sendResponseHeaders(302, -1);
            } else {
                byte[] body = "<html>Login</html>".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html; charset=UTF-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.createContext("/pretend-healthy", exchange -> {
            followed.set(true);
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            assertThat(BackendApplicationProbe.tomcatReady(port)).isFalse();
            redirect.set(true);
            assertThat(BackendApplicationProbe.tomcatReady(port)).isFalse();
            assertThat(followed.get()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void acceptsAValidNonHcmBusinessProbeResponseAndSendsBrowserHeaders() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicBoolean browserHeaders = new AtomicBoolean();
        server.createContext("/longshine/api/Com/GetCustTag", exchange -> {
            browserHeaders.set(exchange.getRequestHeaders().getFirst("Referer") != null
                    && exchange.getRequestHeaders().getFirst("Accept") != null);
            byte[] body = "http://127.0.0.1/Comm/ErWeiMa.html?code=license-pending".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain;charset=UTF-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            assertThat(LinuxMiddlewareRuntime.applicationReady(server.getAddress().getPort())).isTrue();
            assertThat(browserHeaders.get()).isTrue();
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

    @Test
    void recognizesTheConfiguredTomcatBootstrapProcess() {
        Path home = temporaryDirectory.resolve("tomcat").toAbsolutePath().normalize();
        String commandLine = "/opt/java/bin/java -Dcatalina.home=" + home
                + " -Dcatalina.base=" + home
                + " org.apache.catalina.startup.Bootstrap start";

        assertThat(LinuxMiddlewareRuntime.isTomcatCommandLine(commandLine, home)).isTrue();
        assertThat(LinuxMiddlewareRuntime.isTomcatCommandLine(
                "java -Dcatalina.home=/other org.apache.catalina.startup.Bootstrap start", home)).isFalse();
        assertThat(LinuxMiddlewareRuntime.isTomcatCommandLine(
                "java -Dcatalina.home=" + home + " org.example.OtherMain", home)).isFalse();
    }
}
