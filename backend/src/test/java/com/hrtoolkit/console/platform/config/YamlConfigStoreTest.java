package com.hrtoolkit.console.platform.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.lang.reflect.Modifier;
import java.nio.file.FileSystems;
import java.nio.file.attribute.PosixFilePermission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class YamlConfigStoreTest {
    @TempDir
    Path tempDir;

    @Test
    void givesLegacyConfigurationAStableIdentityWithoutRequiringAStartupWrite() throws Exception {
        Path file = tempDir.resolve("legacy.yml");
        java.nio.file.Files.write(file, ("login:\n  username: operator\n  password: existing\n"
                + "initializationState: READY\n").getBytes("UTF-8"));
        YamlConfigStore store = new YamlConfigStore(file);
        byte[] original = java.nio.file.Files.readAllBytes(file);
        ToolkitConfig first = store.load();
        String identity = first.getInstanceId();
        assertThat(identity).isNotBlank();
        assertThat(java.util.UUID.fromString(identity).toString()).isEqualTo(identity);
        assertThat(store.load().getInstanceId()).isEqualTo(identity);
        assertThat(first.getLogin().getPassword()).isEqualTo("existing");
        assertThat(first.getInitializationState()).isEqualTo("READY");
        assertThat(java.nio.file.Files.readAllBytes(file)).isEqualTo(original);
        store.save(first);
        assertThat(new String(java.nio.file.Files.readAllBytes(file), "UTF-8")).contains(identity);
    }

    @Test
    void givesAnEmptyYamlDocumentTheSameIdentityAcrossLoads() throws Exception {
        Path file = tempDir.resolve("empty.yml");
        java.nio.file.Files.write(file, "---\nnull\n".getBytes("UTF-8"));
        YamlConfigStore store = new YamlConfigStore(file);
        assertThat(store.load().getInstanceId()).isEqualTo(store.load().getInstanceId());
    }

    @Test
    void savesAndLoadsToolkitConfiguration() throws Exception {
        Path file = tempDir.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(file);
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getLogin().setPassword("现场密码");
        config.setInitializationState("DRAFT");

        store.save(config);
        ToolkitConfig loaded = store.load();

        assertThat(loaded.getLogin().getUsername()).isEqualTo("admin");
        assertThat(loaded.getLogin().getPassword()).isEqualTo("现场密码");
        assertThat(loaded.getInitializationState()).isEqualTo("DRAFT");
    }

    @Test
    void persistsDatabaseBackupSshAndScheduleWithoutAReusableServerPassword() throws Exception {
        Path file = tempDir.resolve("hr-toolkit.yml"); ToolkitConfig config = ToolkitConfig.defaults();
        ToolkitConfig.DatabaseBackup backup = config.getDatabaseBackup();
        backup.setHost("10.0.0.8"); backup.setSshPort(2222); backup.setUsername("dmdba");
        backup.setPrivateKeyPath("/opt/hr-toolkit/secrets/dm-backup.key"); backup.setDexpPath("/home/dmdba/dmdbms/bin/dexp");
        backup.setVerified(true); backup.getSchedule().setEnabled(true); backup.getSchedule().setCycle("DAILY");
        new YamlConfigStore(file).save(config);

        ToolkitConfig loaded = new YamlConfigStore(file).load(); String yaml = new String(java.nio.file.Files.readAllBytes(file), "UTF-8");
        assertThat(loaded.getDatabaseBackup().getHost()).isEqualTo("10.0.0.8");
        assertThat(loaded.getDatabaseBackup().getSchedule().isEnabled()).isTrue();
        assertThat(yaml).doesNotContain("serverPassword", "sshPassword");
    }

    @Test
    void serializesWritesThatShareTheSameConfigurationStore() throws Exception {
        assertThat(Modifier.isSynchronized(YamlConfigStore.class
                .getMethod("save", ToolkitConfig.class).getModifiers())).isTrue();
    }

    @Test
    void keepsTheLastValidConfigurationAsARecoveryBackup() throws Exception {
        Path file = tempDir.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(file);
        ToolkitConfig first = ToolkitConfig.defaults();
        first.getLogin().setPassword("first-password");
        store.save(first);

        ToolkitConfig second = ToolkitConfig.defaults();
        second.getLogin().setPassword("second-password");
        store.save(second);

        ToolkitConfig backup = new YamlConfigStore(tempDir.resolve("hr-toolkit.yml.bak")).load();
        assertThat(backup.getLogin().getPassword()).isEqualTo("first-password");
        assertThat(store.load().getLogin().getPassword()).isEqualTo("second-password");
    }

    @Test
    void reportsTheConfigurationAndBackupPathsWhenYamlIsInvalid() throws Exception {
        Path file = tempDir.resolve("hr-toolkit.yml");
        java.nio.file.Files.write(file, "login: [broken\n".getBytes("UTF-8"));

        assertThatThrownBy(() -> new YamlConfigStore(file).load())
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining(file.toAbsolutePath().normalize().toString())
                .hasMessageContaining("hr-toolkit.yml.bak")
                .hasMessageContaining("无法读取配置文件");
    }

    @Test
    void neverReplacesAValidRecoveryBackupWithMalformedYaml() throws Exception {
        Path file = tempDir.resolve("hr-toolkit.yml");
        Path backup = tempDir.resolve("hr-toolkit.yml.bak");
        YamlConfigStore store = new YamlConfigStore(file);
        ToolkitConfig valid = ToolkitConfig.defaults();
        valid.getLogin().setPassword("recoverable");
        store.save(valid);
        java.nio.file.Files.copy(file, backup);
        java.nio.file.Files.write(file, "login: [broken\n".getBytes("UTF-8"));

        ToolkitConfig replacement = ToolkitConfig.defaults();
        replacement.getLogin().setPassword("replacement");
        store.save(replacement);

        assertThat(new YamlConfigStore(backup).load().getLogin().getPassword()).isEqualTo("recoverable");
        assertThat(store.load().getLogin().getPassword()).isEqualTo("replacement");
    }

    @Test
    void createsNewConfigurationWithOwnerOnlyPermissionsOnPosix() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path file = tempDir.resolve("hr-toolkit.yml");

        new YamlConfigStore(file).save(ToolkitConfig.defaults());

        assertThat(java.nio.file.Files.getPosixFilePermissions(file)).containsExactlyInAnyOrder(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    }

    @Test
    void tightensExistingConfigurationAndBackupPermissionsOnPosix() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path file = tempDir.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(file);
        store.save(ToolkitConfig.defaults());
        java.nio.file.Files.setPosixFilePermissions(file, java.util.EnumSet.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ));

        ToolkitConfig updated = ToolkitConfig.defaults();
        updated.getLogin().setPassword("updated");
        store.save(updated);

        assertThat(java.nio.file.Files.getPosixFilePermissions(file)).containsExactlyInAnyOrder(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        assertThat(java.nio.file.Files.getPosixFilePermissions(tempDir.resolve("hr-toolkit.yml.bak")))
                .containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    }
}
