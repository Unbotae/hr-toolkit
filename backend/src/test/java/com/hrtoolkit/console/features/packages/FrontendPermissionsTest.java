package com.hrtoolkit.console.features.packages;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FrontendPermissionsTest {
    @TempDir Path temp;

    @Test
    void stagesWithSiteModesWithoutChangingExistingFiles() throws Exception {
        assumeTrue(Files.getFileStore(temp).supportsFileAttributeView("posix"));
        Path current = Files.createDirectory(temp.resolve("current"));
        Path stage = Files.createDirectory(temp.resolve("stage"));
        Files.setPosixFilePermissions(current, PosixFilePermissions.fromString("rwxr-x---"));
        Path existing = Files.createFile(current.resolve("existing"));
        Files.setPosixFilePermissions(existing, PosixFilePermissions.fromString("rw-------"));
        Files.createFile(stage.resolve("existing"));
        Files.createFile(stage.resolve("new"));

        FrontendPermissions.prepare(stage, current);

        assertThat(Files.getPosixFilePermissions(stage)).isEqualTo(Files.getPosixFilePermissions(current));
        assertThat(Files.getPosixFilePermissions(stage.resolve("existing"))).isEqualTo(Files.getPosixFilePermissions(existing));
        assertThat(Files.getPosixFilePermissions(stage.resolve("new"))).isEqualTo(PosixFilePermissions.fromString("rw-r-----"));
    }
}
