package com.hrtoolkit.console.features.database.backup;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JschDmBackupRuntimeCommandTest {
    @Test
    void addsTheDmBinaryDirectoryToTheRemoteLibraryPath() {
        String command = JschDmBackupRuntime.withToolEnvironment(
                "/app/dmdba/dmdbms/bin/dexp", "'/app/dmdba/dmdbms/bin/dexp' HELP");

        assertThat(command).contains("LD_LIBRARY_PATH='/app/dmdba/dmdbms/bin'");
        assertThat(command).endsWith("'/app/dmdba/dmdbms/bin/dexp' HELP");
    }
}
