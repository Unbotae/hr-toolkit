package com.hrtoolkit.console.platform.maintenance;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class BackendPackagePublicationTest {
    @TempDir Path directory;
    private final UUID task = UUID.randomUUID();
    private final List<String> calls = new ArrayList<>();
    private Path target;
    private Path source;
    private Path history;

    @BeforeEach
    void files() throws IOException {
        directory = directory.toRealPath();
        target = Files.write(directory.resolve("interface.jar"), new byte[]{1});
        source = Files.write(directory.resolve("upload"), new byte[]{2});
        history = Files.createDirectory(directory.resolve("history"));
    }

    @Test
    void recordsIntentAndRetainsBaselineBeforeStopThenFinishesAfterLeaseExpiry() throws IOException {
        AtomicBoolean lease = new AtomicBoolean(true);
        BackendPackagePublication publication = publication((command, timeout) -> {
            String action = command.get(2);
            calls.add(action);
            if ("stop".equals(action)) {
                assertThat(Files.readAllBytes(target)).containsExactly(1);
                assertThat(Files.readAllBytes(history.resolve(task.toString()).resolve("previous"))).containsExactly(1);
                lease.set(false);
            } else {
                assertThat(Files.readAllBytes(target)).containsExactly(2);
            }
            return 0;
        });

        assertThat(publication.publish(source, task, lease::get, () -> calls.add("journal"), () -> {
            calls.add("verify");
            return true;
        })).isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
        assertThat(calls).containsExactly("journal", "stop", "start", "verify");
    }

    @Test
    void missingSourceLeavesServiceAndPackageAlone() throws IOException {
        Files.delete(source);
        BackendPackagePublication publication = publication((command, timeout) -> {
            calls.add(command.get(2));
            return 0;
        });

        assertThat(publication.publish(source, task, () -> true, () -> calls.add("journal"), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
        assertThat(calls).isEmpty();
        assertThat(Files.readAllBytes(target)).containsExactly(1);
    }

    @Test
    void uncertainStopNeverPublishesNewPackage() throws IOException {
        BackendPackagePublication publication = publication((command, timeout) -> {
            calls.add(command.get(2));
            return null;
        });

        assertThat(publication.publish(source, task, () -> true, () -> calls.add("journal"), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.UNKNOWN);
        assertThat(calls).containsExactly("journal", "stop");
        assertThat(Files.readAllBytes(target)).containsExactly(1);
    }

    @Test
    void failedStartupProbeRetainsBothCurrentPackageAndBaseline() throws IOException {
        BackendPackagePublication publication = publication((command, timeout) -> 0);

        assertThat(publication.publish(source, task, () -> true, () -> { }, () -> false))
                .isEqualTo(MaintenanceResult.Outcome.UNKNOWN);
        assertThat(Files.readAllBytes(target)).containsExactly(2);
        assertThat(Files.readAllBytes(history.resolve(task.toString()).resolve("previous"))).containsExactly(1);
    }

    private BackendPackagePublication publication(SystemdMiddlewareControl.CommandRunner runner) throws IOException {
        SystemdMiddlewareControl service = new SystemdMiddlewareControl(
                directory.resolve("systemctl"), "hr-package-test.service", Duration.ofSeconds(1), runner);
        return new BackendPackagePublication(target, history, service);
    }
}
