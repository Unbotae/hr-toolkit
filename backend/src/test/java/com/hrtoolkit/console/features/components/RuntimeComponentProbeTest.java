package com.hrtoolkit.console.features.components;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class RuntimeComponentProbeTest {
    @TempDir Path temporaryDirectory;

    @Test
    void readsTheHttpConnectorFromTheConfiguredTomcatOnly() throws Exception {
        Path conf = temporaryDirectory.resolve("conf");
        Files.createDirectories(conf);
        Files.write(conf.resolve("server.xml"), ("<Server><Service>" +
                "<Connector port=\"8009\" protocol=\"AJP/1.3\" />" +
                "<Connector port=\"8082\" protocol=\"HTTP/1.1\" address=\"0.0.0.0\" />" +
                "</Service></Server>").getBytes(StandardCharsets.UTF_8));

        RuntimeComponentProbe.TomcatConnector connector = RuntimeComponentProbe.readTomcatConnector(temporaryDirectory);

        assertThat(connector.getPort()).isEqualTo(8082);
        assertThat(connector.getProbeHost()).isEqualTo("127.0.0.1");
    }

    @Test
    void extractsRedisVersionFromInfoResponse() {
        assertThat(RuntimeComponentProbe.redisVersion("# Server\r\nredis_version:6.2.6\r\nredis_mode:standalone\r\n"))
                .isEqualTo("6.2.6");
        assertThat(RuntimeComponentProbe.redisVersion("# Clients\r\nconnected_clients:4\r\n")).isNull();
    }
}
