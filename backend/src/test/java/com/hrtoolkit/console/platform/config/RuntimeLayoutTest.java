package com.hrtoolkit.console.platform.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileSystems;
import java.nio.file.attribute.PosixFilePermission;

import static org.assertj.core.api.Assertions.assertThat;

class RuntimeLayoutTest {
    @TempDir
    Path tempDir;

    @Test
    void createsStandardDirectoriesAndDoesNotOverwriteExistingConfig() throws Exception {
        Path configPath = tempDir.resolve("hr-toolkit.yml");
        RuntimeLayout layout = new RuntimeLayout(configPath, tempDir.resolve("work"));

        layout.initialize();
        String generated = new String(Files.readAllBytes(configPath), StandardCharsets.UTF_8);

        assertThat(generated).contains("username: admin").contains("initializationState: UNINITIALIZED");
        assertThat(layout.requiredDirectories()).allMatch(Files::isDirectory);

        Files.write(configPath, "custom: true\n".getBytes(StandardCharsets.UTF_8));
        layout.initialize();
        assertThat(new String(Files.readAllBytes(configPath), StandardCharsets.UTF_8)).isEqualTo("custom: true\n");
    }

    @Test
    void protectsTheInitialConfigurationOnPosix() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path configPath = tempDir.resolve("hr-toolkit.yml");

        new RuntimeLayout(configPath, tempDir.resolve("work")).initialize();

        assertThat(Files.getPosixFilePermissions(configPath)).containsExactlyInAnyOrder(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    }
}
