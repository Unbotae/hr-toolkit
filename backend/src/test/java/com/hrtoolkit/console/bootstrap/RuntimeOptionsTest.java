package com.hrtoolkit.console.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeOptionsTest {
    @Test
    void aReleaseArchiveDefaultsToItsRoleAndCannotStartAnUnrelatedService() {
        Path base = Paths.get(".");
        assertThat(RuntimeOptions.parse(new String[0], base, "center").getRole()).isEqualTo(RuntimeOptions.Role.CENTER);
        assertThat(RuntimeOptions.parse(new String[0], base, "node").getRole()).isEqualTo(RuntimeOptions.Role.NODE);
        assertThat(RuntimeOptions.parse(new String[]{"--role=database-backup-tick"}, base, "node").getRole())
                .isEqualTo(RuntimeOptions.Role.DATABASE_BACKUP_TICK);
        for (String role : new String[]{"node-reset", "database-backup-plan"}) {
            assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=" + role}, base, "node"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("node");
            assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=" + role}, base, "center"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("center");
        }
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=standalone"}, base, "node"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unsupported runtime role: standalone");
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=center"}, base, "node"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("node");
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=node"}, base, "center"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("center");
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[0], base, "standalone"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("release role");
    }

    @Test
    void parsesExplicitRuntimeOptionsAndNormalizesBasePath(@TempDir Path directory) {
        Path base = directory.resolve("toolkit");
        Path config = directory.resolve("custom.yml");
        RuntimeOptions options = RuntimeOptions.parse(new String[]{
                "--host=0.0.0.0",
                "--port=18081",
                "--base-path=hr-toolkit/",
                "--config=" + config,
                "--work-dir=work"
        }, base);

        assertThat(options.getHost()).isEqualTo("0.0.0.0");
        assertThat(options.getPort()).isEqualTo(18081);
        assertThat(options.getBasePath()).isEqualTo("/hr-toolkit");
        assertThat(options.getConfigPath()).isEqualTo(config);
        assertThat(options.getWorkDir()).isEqualTo(base.resolve("work"));
    }

    @Test
    void usesJarDirectoryDefaults() {
        RuntimeOptions options = RuntimeOptions.parse(new String[0], Paths.get("toolkit"));

        assertThat(options.getRole()).isEqualTo(RuntimeOptions.Role.CENTER);
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=standalone"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(options.getHost()).isEqualTo("127.0.0.1");
        assertThat(options.getPort()).isEqualTo(18080);
        assertThat(options.getBasePath()).isEmpty();
        assertThat(options.getConfigPath().getFileName().toString()).isEqualTo("center.vault");
        assertThat(options.getWorkDir().getFileName().toString()).isEqualTo("center-work");
    }

    @Test
    void nodeUsesPrivateDefaultsAndRequiresAnExplicitResetRole() {
        RuntimeOptions node = RuntimeOptions.parse(new String[]{"--role=node"}, Paths.get("."));
        assertThat(node.getRole()).isEqualTo(RuntimeOptions.Role.NODE);
        assertThat(node.getHost()).isEqualTo("127.0.0.1");
        assertThat(node.getPort()).isEqualTo(18443);
        assertThat(node.getWorkDir().getFileName().toString()).isEqualTo("node-work");
        RuntimeOptions reset = RuntimeOptions.parse(new String[]{"--role=node-reset"}, Paths.get("."));
        assertThat(reset.getRole()).isEqualTo(RuntimeOptions.Role.NODE_RESET);
        assertThat(reset.getWorkDir()).isEqualTo(node.getWorkDir());
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=unexpected"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("role");
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=node", "--base-path=/browser"},
                Paths.get("."))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("base-path");
    }

    @Test
    void databaseBackupTickDoesNotAcceptAnExternalPlanOrListener() {
        RuntimeOptions options = RuntimeOptions.parse(new String[]{"--role=database-backup-tick"}, Paths.get("."));
        assertThat(options.getRole()).isEqualTo(RuntimeOptions.Role.DATABASE_BACKUP_TICK);
        assertThat(options.getConfigPath()).isEqualTo(options.getWorkDir().resolve("plan.vault"));
        assertThatThrownBy(() -> RuntimeOptions.parse(
                new String[]{"--role=database-backup-tick", "--config=shared.yml"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("plan.vault");
        assertThatThrownBy(() -> RuntimeOptions.parse(
                new String[]{"--role=database-backup-tick", "--port=8080"}, Paths.get(".")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("network address");
    }

    @Test
    void requiresBothBrowserTlsFilesAndRestrictsThemToCenterMode() {
        Path base = Paths.get(".");
        assertThat(RuntimeOptions.parse(new String[]{"--role=center", "--https-keystore=browser.p12",
                "--https-password-file=browser.pass"}, base).getRole()).isEqualTo(RuntimeOptions.Role.CENTER);
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=center", "--https-keystore=browser.p12"},
                base)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("https-password-file");
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--role=node", "--https-keystore=browser.p12",
                "--https-password-file=browser.pass"}, base)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("center");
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
