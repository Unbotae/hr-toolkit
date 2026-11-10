package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.security.RuntimeEdition;
import org.junit.jupiter.api.Test;

import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeOptionsTest {
    @Test
    void separatesBrowserAndMachineListenerOptions() {
        RuntimeOptions center = RuntimeOptions.parse(new String[]{"--role=center", "--node-port=18443", "--node-host=127.0.0.1"}, Paths.get("."));
        assertThat(center.getNodePort()).isEqualTo(18443);
        assertThat(center.getNodeHost()).isEqualTo("127.0.0.1");
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=center", "--node-port=18080"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("port");
    }
    @Test
    void separatesCenterAndNodeStorageByRole() {
        RuntimeOptions center = RuntimeOptions.parse(new String[]{"--role=center"}, Paths.get("C:/toolkit"));
        RuntimeOptions node = RuntimeOptions.parse(new String[]{"--role=node"}, Paths.get("C:/toolkit"));
        assertThat(center.getRole()).isEqualTo(RuntimeRole.CENTER);
        assertThat(node.getRole()).isEqualTo(RuntimeRole.NODE);
        assertThat(center.getWorkDir()).isNotEqualTo(node.getWorkDir());
        assertThat(center.getConfigPath()).isNotEqualTo(node.getConfigPath());
        assertThat(node.getWorkDir().getFileName().toString()).isEqualTo("node");
    }

    @Test
    void defaultsToCenterAndLegacyIsNoLongerAProductionEntry() {
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=legacy"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(RuntimeOptions.parse(new String[0], Paths.get(".")).getRole())
                .isEqualTo(RuntimeRole.CENTER);
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=unknown"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("role");
    }

    @Test
    void regularDistributionDefaultsToLoopbackAndAcceptsExplicitMachineBind() {
        RuntimeOptions center = RuntimeOptions.parseRegular(new String[0], Paths.get("."));
        assertThat(center.getEdition()).isEqualTo(RuntimeEdition.REGULAR);
        assertThat(center.getRole()).isEqualTo(RuntimeRole.CENTER);
        assertThat(center.getHost()).isEqualTo("127.0.0.1");
        assertThat(center.getNodeHost()).isEqualTo("127.0.0.1");
        assertThat(RuntimeOptions.parseRegular(new String[]{"--node-host=0.0.0.0"}, Paths.get(".")).getNodeHost())
                .isEqualTo("0.0.0.0");
        assertThat(RuntimeOptions.parse(new String[0], Paths.get(".")).getNodeHost()).isEqualTo("0.0.0.0");
    }

    @Test
    void regularDistributionAcceptsNodeRoleAndRejectsOtherEditionsAndLegacy() {
        RuntimeOptions node = RuntimeOptions.parseRegular(new String[]{"--role=node", "--edition=regular"}, Paths.get("."));
        assertThat(node.getRole()).isEqualTo(RuntimeRole.NODE);
        assertThat(node.getEdition()).isEqualTo(RuntimeEdition.REGULAR);
        assertThatThrownBy(() -> RuntimeOptions.parseRegular(new String[]{"--edition=maintenance"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only the regular edition");
        assertThatThrownBy(() -> RuntimeOptions.parseRegular(new String[]{"--role=legacy"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("legacy");
    }

    @Test
    void parsesExplicitRuntimeOptionsAndNormalizesBasePath() {
        RuntimeOptions options = RuntimeOptions.parse(new String[]{
                "--role=center", "--host=0.0.0.0",
                "--port=18081", "--node-port=18082",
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
        assertThat(options.getConfigPath().getFileName().toString()).isEqualTo("hr-toolkit-regular-center.yml");
        assertThat(options.getWorkDir().getFileName().toString()).isEqualTo("center");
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
