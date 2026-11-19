package com.hrtoolkit.console.platform.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class BackupCommandTest {
    private final Path plan = Paths.get("backup-plan.json").toAbsolutePath();
    private final Path locks = Paths.get("database-locks").toAbsolutePath();

    @Test void parsesManualTickAndManagementWithoutTakingPathsFromTheScheduleInput() {
        String input = "--plan=" + plan;
        assertThat(BackupCommand.parse(input).action).isEqualTo(BackupCommand.Action.RUN);
        assertThat(BackupCommand.parse(input, "--schedule-show").action).isEqualTo(BackupCommand.Action.SHOW);
        assertThat(BackupCommand.parse(input, "--schedule-set").action).isEqualTo(BackupCommand.Action.SET);
        BackupCommand tick = BackupCommand.parse(input, "--schedule-tick", "--database-lock-dir=" + locks);
        assertThat(tick.action).isEqualTo(BackupCommand.Action.TICK);
        assertThat(tick.plan).isEqualTo(plan);
        assertThat(tick.registry).isEqualTo(locks);
    }

    @Test void rejectsAmbiguousOrUnscopedCommandLines() {
        String input = "--plan=" + plan;
        assertThatThrownBy(() -> BackupCommand.parse(input, "--schedule-show", "--schedule-tick"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.parse(input, "--schedule-set", "--database-lock-dir=" + locks))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.parse(input, "--database-lock-dir=relative"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.parse(input, "--command=date"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.parse(input, input)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void oneTimeRequestIdentityIsOptionalAndOnlyAcceptedForOneTimeExports() {
        String input = "--plan=" + plan;
        String id = "b1911b59-b121-44fb-9cc6-003936bfd940";
        assertThat(BackupCommand.parse(input, "--export-once").requestId).isNull();
        assertThat(BackupCommand.parse(input, "--request-id=" + id, "--export-once").requestId.toString()).isEqualTo(id);
        assertThatThrownBy(() -> BackupCommand.parse(input, "--request-id=" + id)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.parse(input, "--export-once", "--request-id=1-1-1-1-1"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void managementMailboxIsLocalDeploymentConfigurationForTickCommands() {
        String input = "--plan=" + plan;
        String directory = "--management-dir=" + locks;
        BackupCommand worker = BackupCommand.parse(input, "--management-tick", directory);
        assertThat(worker.action).isEqualTo(BackupCommand.Action.MANAGEMENT);
        assertThat(worker.management).isEqualTo(locks);
        assertThat(worker.managedExportEnabled).isFalse();
        assertThat(BackupCommand.parse(input, "--management-tick", directory,
                "--database-lock-dir=" + locks).managedExportEnabled).isTrue();
        assertThatThrownBy(() -> BackupCommand.parse(input, "--schedule-tick", directory))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.parse(input, "--management-tick"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.parse(input, "--schedule-set", directory))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.parse(input, "--schedule-tick", directory, directory))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void scheduleInputIsVersionedStrictlyTypedAndLimitedToTimingFields() throws Exception {
        String settings = "{\"expectedRevision\":4,\"enabled\":true,\"zone\":\"Asia/Shanghai\",\"time\":\"02:30\"}";
        BackupCommand.Update update = BackupCommand.readUpdate(input(settings));
        assertThat(update.expectedRevision).isEqualTo(4L);
        assertThat(update.enabled).isTrue();
        assertThat(update.zone).isEqualTo(ZoneId.of("Asia/Shanghai"));
        assertThat(update.time).isEqualTo(LocalTime.of(2, 30));
        assertThat(BackupCommand.readUpdate(input(settings.replace("Asia/Shanghai", "UTC+8"))).zone.getId())
                .isEqualTo("UTC+08:00");
        assertThatThrownBy(() -> BackupCommand.readUpdate(input(settings.replace("\"02:30\"", "\"24:00\""))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.readUpdate(input(settings.replace("\"enabled\":true", "\"enabled\":1"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.readUpdate(input(settings.replace("\"expectedRevision\":4", "\"expectedRevision\":4,\"plan\":\"elsewhere\""))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCommand.readUpdate(new ByteArrayInputStream(new byte[8193])))
                .isInstanceOf(IOException.class);
    }

    private static ByteArrayInputStream input(String json) {
        return new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
    }
}
