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

    @Test
    void buildsAProbeThatUsesTheDiscoveredNativeExecutables() {
        String command = JschDmBackupRuntime.verificationCommand(
                "/opt/dmdbms/bin/dexp", "/opt/dmdbms/bin/dimp", "/remote/backups");

        assertThat(command).contains("test -x '/opt/dmdbms/bin/dexp'")
                .contains("test -x '/opt/dmdbms/bin/dimp'")
                .contains("'/opt/dmdbms/bin/dexp' HELP")
                .contains("'/opt/dmdbms/bin/dimp' HELP")
                .contains("mkdir -p '/remote/backups'");
    }

    @Test
    void recognizesACompletedExportThatReturnsWarnings() {
        assertThat(JschDmBackupRuntime.exportCompletedWithWarnings(
                "terminate export success with 2194 warnings")).isTrue();
        assertThat(JschDmBackupRuntime.exportCompletedWithWarnings(
                "successfully exported NO.1 SCHEMA : GD")).isTrue();
        assertThat(JschDmBackupRuntime.exportCompletedWithWarnings(
                "export failed: connection refused")).isFalse();
    }
}
