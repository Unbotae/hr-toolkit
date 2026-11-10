package com.hrtoolkit.console.platform.center;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

class CenterRuntimeTest {
    @TempDir Path root;

    @Test void startsOnlyControlPlaneAndUsesPersistentBootstrapWithoutBusinessServices() throws Exception {
        String pin;
        try (CenterRuntime runtime = CenterRuntime.start(root,
                new InetSocketAddress("127.0.0.1", 0), new InetSocketAddress("127.0.0.1", 0))) {
            pin = runtime.machineFingerprint();
            assertThat(pin).matches("[a-f0-9]{64}");
            assertThat(runtime.browserPort()).isNotEqualTo(runtime.machinePort());
            URL url = new URL("http://127.0.0.1:" + runtime.browserPort() + "/api/bootstrap");
            try (java.io.InputStream in = url.openStream()) {
                com.fasterxml.jackson.databind.JsonNode state = new com.fasterxml.jackson.databind.ObjectMapper().readTree(in);
                assertThat(state.path("authenticated").asBoolean()).isFalse();
            }
            assertThat(root.resolve("bootstrap-admin.txt")).isRegularFile();
        }
        try (CenterRuntime runtime = CenterRuntime.start(root,
                new InetSocketAddress("127.0.0.1", 0), new InetSocketAddress("127.0.0.1", 0))) {
            assertThat(runtime.machineFingerprint()).isEqualTo(pin);
        }
    }
}
