package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaintenanceProcessTest {
    @TempDir Path directory;

    @Test
    void startsASeparateWorkerAndCallsTheOriginalMiddlewareService() throws Exception {
        Path config = directory.resolve("toolkit.yml");
        ToolkitConfig fixture = ToolkitConfig.defaults();
        fixture.getInitialization().getRedis().setHost("fixture.invalid");
        fixture.getInitialization().getRedis().setPort(16385);
        new YamlConfigStore(config).save(fixture);

        Path work = Files.createDirectory(directory.resolve("node-work"));
        MaintenanceProcess worker = MaintenanceProcess.start(config, work);
        try {
            assertThat(worker.isAlive()).isTrue();
            assertThat(work.resolve("maintenance")).isDirectory();
            assertThat(worker.middlewareStatus().path("redis").path("host").asText())
                    .isEqualTo("fixture.invalid");
            assertThat(worker.middlewareStatus().path("redis").path("port").asInt()).isEqualTo(16385);
            assertThat(worker.middlewareStatus().path("tomcat").path("status").asText())
                    .isEqualTo("UNAVAILABLE");

            HttpURLConnection unauthorized = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + worker.port() + "/middleware").openConnection(Proxy.NO_PROXY);
            unauthorized.setConnectTimeout(2000);
            unauthorized.setReadTimeout(2000);
            try {
                assertThat(unauthorized.getResponseCode()).isEqualTo(403);
            } finally {
                unauthorized.disconnect();
            }
        } finally {
            worker.close();
        }
        assertThat(worker.isAlive()).isFalse();
        assertThatThrownBy(worker::middlewareStatus).isInstanceOf(java.io.IOException.class);
    }

    @Test
    void rejectsStartupWhenNodeConfigurationIsMissing() throws Exception {
        Path work = Files.createDirectory(directory.resolve("unconfigured"));
        assertThatThrownBy(() -> MaintenanceProcess.start(directory.resolve("absent.yml"), work))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("维护进程");
    }
}
