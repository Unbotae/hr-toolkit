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
    void requiresMatchingJournalBeforeChangingServiceAndRecordsTypedResult() throws Exception {
        String node = "local-node";
        String scope = String.join("", java.util.Collections.nCopies(64, "a"));
        MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.INTERFACE_PUBLISH;
        MaintenanceDispatch dispatch = new MaintenanceDispatch(task.toString(), UUID.randomUUID().toString(),
                node, 1, "interface", "service", operation, UUID.randomUUID().toString(), 1, scope,
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                        .put("sha256", scope).put("sizeBytes", 1));
        BackendPackagePublication publication = publication((command, timeout) -> {
            calls.add(command.get(2));
            return 0;
        });
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory.resolve("journal"), node)) {
            MaintenanceDispatch unmatched = new MaintenanceDispatch(UUID.randomUUID().toString(),
                    dispatch.getDispatchId(), node, 1, "interface", "service", operation, dispatch.getCenterEpoch(),
                    1, scope, dispatch.getUpdate());
            assertThat(publication.execute(unmatched, source, journal, () -> true, () -> true).getOutcome())
                    .isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
            assertThat(calls).isEmpty();
            assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.NEW);
            assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
            assertThat(journal.begin(dispatch.withContinuousLease(1), () -> true)).isTrue();
            MaintenanceResult result = publication.execute(dispatch.withContinuousLease(1), source, journal,
                    () -> true, () -> true);
            assertThat(result.getOutcome()).isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
            assertThat(result.getOperation()).isEqualTo(operation);
            assertThat(calls).containsExactly("stop", "start");
            assertThat(journal.finish(dispatch, result)).isTrue();
            assertThat(journal.pendingResults(1)).containsExactly(result);
        }
    }

    @Test
    void cannotPublishWhenTheUnitIdentityCannotBeVerified() throws IOException {
        BackendPackagePublication publication = new BackendPackagePublication(target, history,
                new SystemdMiddlewareControl(directory.resolve("systemctl"), "hr-package-test.service",
                        Duration.ofSeconds(1), (command, timeout) -> {
                            calls.add(command.get(2));
                            return 0;
                        }));

        assertThat(publication.publish(source, task, () -> true, () -> calls.add("intent"), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
        assertThat(calls).isEmpty();
        assertThat(history.resolve(task.toString())).doesNotExist();
        assertThat(Files.readAllBytes(target)).containsExactly(1);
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
    void removesOnlyTheMatchingWarExpansionAfterTheUnitStops() throws IOException {
        target = Files.write(directory.resolve("longshine.war"), new byte[]{1});
        Path expanded = Files.createDirectory(directory.resolve("longshine"));
        Path stale = Files.write(expanded.resolve("stale.txt"), new byte[]{9});
        Path other = Files.write(Files.createDirectory(directory.resolve("other")).resolve("keep.txt"), new byte[]{7});
        BackendPackagePublication publication = publication((command, timeout) -> {
            String action = command.get(2);
            calls.add(action);
            if ("stop".equals(action)) {
                assertThat(stale).exists();
                assertThat(Files.readAllBytes(target)).containsExactly(1);
            } else {
                assertThat(expanded).doesNotExist();
                assertThat(Files.readAllBytes(target)).containsExactly(2);
            }
            return 0;
        });
        assertThat(publication.publish(source, task, () -> true, () -> { }, () -> true))
                .isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
        assertThat(calls).containsExactly("stop", "start");
        assertThat(other).exists();
    }

    @Test
    void refusesUnexpectedWarExpansionBeforeStoppingAnything() throws IOException {
        target = Files.write(directory.resolve("longshine.war"), new byte[]{1});
        Path unexpected = Files.write(directory.resolve("longshine"), new byte[]{3});
        BackendPackagePublication publication = publication((command, timeout) -> {
            calls.add(command.get(2));
            return 0;
        });
        assertThat(publication.publish(source, task, () -> true, () -> { }, () -> true))
                .isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
        assertThat(calls).isEmpty();
        assertThat(Files.readAllBytes(unexpected)).containsExactly(3);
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
        target = Files.write(directory.resolve("longshine.war"), new byte[]{1});
        Path expanded = Files.createDirectory(directory.resolve("longshine"));
        Path stale = Files.write(expanded.resolve("stale.txt"), new byte[]{9});
        BackendPackagePublication publication = publication((command, timeout) -> {
            calls.add(command.get(2));
            return null;
        });

        assertThat(publication.publish(source, task, () -> true, () -> calls.add("journal"), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.UNKNOWN);
        assertThat(calls).containsExactly("journal", "stop");
        assertThat(Files.readAllBytes(target)).containsExactly(1);
        assertThat(stale).exists();
    }

    @Test
    void attemptsToStartTheServiceAfterAConfirmedStopEvenIfReplacementFails() throws IOException {
        target = Files.write(directory.resolve("longshine.war"), new byte[]{1});
        Path expanded = Files.createDirectory(directory.resolve("longshine"));
        BackendPackagePublication publication = publication((command, timeout) -> {
            String action = command.get(2);
            calls.add(action);
            if ("stop".equals(action)) {
                Files.delete(expanded);
                Files.write(expanded, new byte[]{3});
            }
            return 0;
        });
        assertThat(publication.publish(source, task, () -> true, () -> calls.add("journal"), () -> {
            calls.add("probe");
            return true;
        })).isEqualTo(MaintenanceResult.Outcome.UNKNOWN);
        assertThat(calls).containsExactly("journal", "stop", "start");
        assertThat(Files.readAllBytes(target)).containsExactly(1);
        assertThat(Files.readAllBytes(history.resolve(task.toString()).resolve("previous"))).containsExactly(1);
        assertThat(Files.readAllBytes(expanded)).containsExactly(3);
    }

    @Test
    void requestedCleanupWithoutANodeBindingFailsBeforeStop() throws Exception {
        target = Files.write(directory.resolve("longshine.war"), new byte[]{1});
        BackendPackagePublication publication = publication((command, timeout) -> {
            calls.add(command.get(2));
            return 0;
        });
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory.resolve("journal"), "local-node")) {
            MaintenanceDispatch dispatch = warWithCleanup();
            assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.NEW);
            assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
            assertThat(journal.begin(dispatch.withContinuousLease(1), () -> true)).isTrue();
            assertThat(publication.execute(dispatch, source, journal, () -> true, () -> true).getOutcome())
                    .isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
        }
        assertThat(calls).isEmpty();
        assertThat(Files.readAllBytes(target)).containsExactly(1);
    }

    @Test
    void startsTheServiceEvenIfRedisCleanupCannotConnect() throws Exception {
        target = Files.write(directory.resolve("longshine.war"), new byte[]{1});
        SystemdMiddlewareControl service = service((command, timeout) -> {
            calls.add(command.get(2));
            return 0;
        });
        RedisLogicalDatabase redis = new RedisLogicalDatabase("127.0.0.1", 0, 3, "");
        BackendPackagePublication publication = new BackendPackagePublication(target, history, service, 8081,
                Duration.ofSeconds(1), redis);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory.resolve("journal"), "local-node")) {
            MaintenanceDispatch dispatch = warWithCleanup();
            assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.NEW);
            assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
            assertThat(journal.begin(dispatch.withContinuousLease(1), () -> true)).isTrue();
            assertThat(publication.execute(dispatch, source, journal, () -> true, () -> true).getOutcome())
                    .isEqualTo(MaintenanceResult.Outcome.UNKNOWN);
        }
        assertThat(calls).containsExactly("stop", "start");
        assertThat(Files.readAllBytes(target)).containsExactly(2);
    }

    private MaintenanceDispatch warWithCleanup() {
        String fingerprint = String.join("", java.util.Collections.nCopies(64, "a"));
        return new MaintenanceDispatch(task.toString(), UUID.randomUUID().toString(), "local-node", 1, "application",
                "service", MaintenanceTaskRequest.Operation.WAR_PUBLISH, UUID.randomUUID().toString(), 1, fingerprint,
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                        .put("sha256", fingerprint).put("sizeBytes", 1).put("clearRedis", true));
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
        return new BackendPackagePublication(target, history, service(runner));
    }

    private SystemdMiddlewareControl service(SystemdMiddlewareControl.CommandRunner runner) {
        return new SystemdMiddlewareControl(
                directory.resolve("systemctl"), "hr-package-test.service", Duration.ofSeconds(1), runner, () -> true);
    }
}
