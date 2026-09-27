package com.hrtoolkit.console.bootstrap;

import org.junit.jupiter.api.Test;

import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeOptionsTest {
    @Test
    void parsesExplicitRuntimeOptionsAndNormalizesBasePath() {
        RuntimeOptions options = RuntimeOptions.parse(new String[]{
                "--host=0.0.0.0",
                "--port=18081",
                "--base-path=hr-toolkit/",
                "--config=C:/toolkit/custom.yml",
                "--work-dir=C:/toolkit/work"
        }, Paths.get("C:/toolkit"));

        assertThat(options.getHost()).isEqualTo("0.0.0.0");
        assertThat(options.getPort()).isEqualTo(18081);
        assertThat(options.getBasePath()).isEqualTo("/hr-toolkit");
        assertThat(options.getConfigPath()).isEqualTo(Paths.get("C:/toolkit/custom.yml").toAbsolutePath().normalize());
        assertThat(options.getWorkDir()).isEqualTo(Paths.get("C:/toolkit/work").toAbsolutePath().normalize());
    }

    @Test
    void usesJarDirectoryDefaults() {
        RuntimeOptions options = RuntimeOptions.parse(new String[0], Paths.get("C:/toolkit"));

        assertThat(options.getHost()).isEqualTo("127.0.0.1");
        assertThat(options.getPort()).isEqualTo(18080);
        assertThat(options.getBasePath()).isEmpty();
        assertThat(options.getConfigPath().getFileName().toString()).isEqualTo("hr-toolkit.yml");
        assertThat(options.getWorkDir().getFileName().toString()).isEqualTo("work");
    }

    @Test
    void rejectsUnsafeBasePathAndInvalidPort() {
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--base-path=/../admin"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("base-path");
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--port=70000"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("port");
    }
}
