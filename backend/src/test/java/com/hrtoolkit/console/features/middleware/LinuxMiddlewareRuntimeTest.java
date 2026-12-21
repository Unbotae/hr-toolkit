package com.hrtoolkit.console.features.middleware;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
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
    void missingTomcatProcessHasNoRuntimeUserEvenWhenToolkitHasOne() {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().getPaths().setTomcatHome(temporaryDirectory.resolve("unused-tomcat").toString());
        assertThat(new LinuxMiddlewareRuntime(temporaryDirectory).tomcatStatus(config).getUser()).isNull();
    }

    @Test
    void attributesTheEffectiveUidOnlyToTheUniquelyMatchingCatalinaBase() throws Exception {
        Path home = temporaryDirectory.resolve("tomcat");
        Path proc = Files.createDirectory(temporaryDirectory.resolve("proc"));
        writeProcess(proc, "21", home.resolveSibling("tomcat2"), "42003");
        writeProcess(proc, "22", home, "42001");
        assertThat(LinuxMiddlewareRuntime.tomcatProcessUser(proc, home)).isEqualTo("UID 42001");
        writeProcess(proc, "23", home, "42002");
        assertThat(LinuxMiddlewareRuntime.tomcatProcessUser(proc, home)).isNull();
    }

    private static void writeProcess(Path proc, String pid, Path home, String uid) throws Exception {
        Path process = Files.createDirectory(proc.resolve(pid));
        String command = "java\0-Dcatalina.base=" + home + "\0org.apache.catalina.startup.Bootstrap\0start\0";
        Files.write(process.resolve("cmdline"), command.getBytes(StandardCharsets.UTF_8));
        Files.write(process.resolve("status"), ("Uid:\t8\t" + uid + "\t9\t9\n").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void doesNotMatchAPrefixDirectoryOrSharedCatalinaHomeWithDifferentBase() {
        Path home = temporaryDirectory.resolve("tomcat").toAbsolutePath().normalize();
        assertThat(LinuxMiddlewareRuntime.isTomcatCommandLine("java -Dcatalina.base=" + home
                + "-other org.apache.catalina.startup.Bootstrap start", home)).isFalse();
        assertThat(LinuxMiddlewareRuntime.isTomcatCommandLine("java -Dcatalina.home=" + home
                + " -Dcatalina.base=/another-instance org.apache.catalina.startup.Bootstrap start", home)).isFalse();
    }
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

    @Test
    void rejectsUnsafeTomcatConfigBeforeChangingEnvironment() {
        for (String path : new String[] {"/opt/hr test/application.yml", "/opt/hr;bad/application.yml",
                "/opt/hr$var/application.yml", "../application.yml", "/etc/../opt/app.yml", "/opt/hr/app.yml\n"}) {
            ToolkitConfig config = ToolkitConfig.defaults();
            config.getInitialization().setApplicationConfigPath(path);
            ProcessBuilder builder = new ProcessBuilder("true");
            builder.environment().put("CATALINA_OPTS", "-Xmx256m");
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> LinuxMiddlewareRuntime.applyExternalApplicationConfig(builder, config))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(builder.environment().get("CATALINA_OPTS")).isEqualTo("-Xmx256m");
        }
    }

}
