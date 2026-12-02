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
    void verificationProbeExplainsMissingPathPermissionAndToolStartupSeparately() {
        String command = JschDmBackupRuntime.verificationCommand("/dm/bin/dexp", "/dm/bin/dimp", "/backup");
        assertThat(command).contains("test -e '/dm/bin/dexp'", "SSH 远端工具路径不存在", "SSH 远端工具不可执行",
                "SSH 远端备份目录", "DM 工具启动失败");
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

    @Test
    void trustedExportsRequireTheNativeTerminalResultRatherThanProgress() {
        assertThat(JschDmBackupRuntime.verifiedExportExit(137, "successfully exported NO.1 SCHEMA : GD")).isFalse();
        assertThat(JschDmBackupRuntime.verifiedExportExit(1, "successfully exported NO.1 SCHEMA : GD")).isFalse();
        assertThat(JschDmBackupRuntime.verifiedExportExit(137, "terminate export success with 3 warnings")).isFalse();
        assertThat(JschDmBackupRuntime.verifiedExportExit(1, "terminate export success with 3 warnings")).isTrue();
    }
}
