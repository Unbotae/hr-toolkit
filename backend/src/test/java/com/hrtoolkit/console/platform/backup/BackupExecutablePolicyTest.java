package com.hrtoolkit.console.platform.backup;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackupExecutablePolicyTest {
    @TempDir Path temporary;

    @Test void acceptsRootOwnedInstallationAndRejectsWrongOwner() throws Exception {
        Path binary = installedExecutable();
        assertThatCode(() -> BackupExecutablePolicy.verify(binary, 0, 65534)).doesNotThrowAnyException();
        assertThatThrownBy(() -> BackupExecutablePolicy.verify(binary, 65533, 65534)).isInstanceOf(IOException.class);
    }

    @Test void rejectsRuntimeOwnedOrUnprotectedToolPaths() throws Exception {
        installedExecutable();
        Path fixture = Files.createFile(temporary.resolve("dexp"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x")));
        long owner = Integer.toUnsignedLong((Integer) Files.getAttribute(fixture, "unix:uid", LinkOption.NOFOLLOW_LINKS));
        assertThatThrownBy(() -> BackupExecutablePolicy.verify(fixture, owner, owner)).isInstanceOf(IOException.class);
        Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rwxrwx---"));
        assertThatThrownBy(() -> BackupExecutablePolicy.verify(fixture, owner, owner == 65534 ? 65533 : 65534))
                .isInstanceOf(IOException.class);
    }

    private static Path installedExecutable() throws IOException {
        assumeTrue("Linux".equals(System.getProperty("os.name")));
        Path binary = Paths.get("/usr/bin/true").toRealPath();
        assumeTrue(Files.getAttribute(binary, "unix:uid").equals(0));
        return binary;
    }
}
