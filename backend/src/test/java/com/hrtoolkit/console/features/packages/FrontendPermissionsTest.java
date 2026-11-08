package com.hrtoolkit.console.features.packages;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import static org.assertj.core.api.Assertions.*;

@EnabledOnOs(OS.LINUX)
class FrontendPermissionsTest {
    @TempDir Path root;

    @Test void fixesRestrictivePublicationModesAndKeepsTargetOwnership() throws Exception {
        Path target=Files.createDirectory(root.resolve("current"));
        Path staging=Files.createDirectory(root.resolve("staged"));
        Path nested=Files.createDirectory(staging.resolve("assets"));
        Path file=Files.write(nested.resolve("login.js"), new byte[]{1});
        Files.setPosixFilePermissions(staging,PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(nested,PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-------"));
        FrontendPermissions.prepare(staging,target);
        assertThat(Files.getPosixFilePermissions(staging)).isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(Files.getPosixFilePermissions(nested)).isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(PosixFilePermissions.fromString("rw-r--r--"));
        assertThat(Files.getOwner(file)).isEqualTo(Files.getOwner(target));
    }

    @Test void rejectsSymbolicLinksWithoutChangingTheirTarget() throws Exception {
        Path target=Files.createDirectory(root.resolve("current"));
        Path staging=Files.createDirectory(root.resolve("staged"));
        Path privateFile=Files.write(root.resolve("private"),new byte[]{1});
        Files.setPosixFilePermissions(privateFile,PosixFilePermissions.fromString("rw-------"));
        Files.createSymbolicLink(staging.resolve("escape"),privateFile);
        assertThatThrownBy(()->FrontendPermissions.prepare(staging,target)).hasMessageContaining("符号链接");
        assertThat(Files.getPosixFilePermissions(privateFile)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }

    @Test void installedAccessCheckLeavesModesAloneAndRejectsSymlinks() throws Exception {
        Path installed=Files.createDirectory(root.resolve("installed"));
        Path entry=Files.write(installed.resolve("login.html"),new byte[]{1});
        Files.setPosixFilePermissions(entry,PosixFilePermissions.fromString("rw-r-----"));
        com.hrtoolkit.console.platform.config.ToolkitConfig config=com.hrtoolkit.console.platform.config.ToolkitConfig.defaults();
        config.getInitialization().getPaths().setFrontendDirectory(installed.toString());
        FrontendPermissions.verifyInstalledReadAccess(config);
        assertThat(Files.getPosixFilePermissions(entry)).isEqualTo(PosixFilePermissions.fromString("rw-r-----"));
        Files.createSymbolicLink(installed.resolve("link"),entry);
        assertThatThrownBy(()->FrontendPermissions.verifyInstalledReadAccess(config)).hasMessageContaining("符号链接");
    }
}
