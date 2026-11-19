package com.hrtoolkit.console.platform.maintenance;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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
    void besRedeploysRegisteredApplicationAndRetainsManagedWar() throws Exception {
        Path home = Files.createDirectory(directory.resolve("bes"));
        Path conf = Files.createDirectory(home.resolve("conf"));
        Path config = conf.resolve("server.config");
        Files.write(config, ("<server><applications><web-module name='hr' "
                + "location='${com.bes.installRoot}/deployments/hr' context-root='/longshine'/>"
                + "</applications></server>").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path password = Files.write(conf.resolve(".passwordfile"), new byte[]{1});
        Path app = Files.createDirectories(home.resolve("deployments/__internal")).resolve("hr.war");
        Files.write(app, new byte[]{7});
        SystemdMiddlewareControl control = new SystemdMiddlewareControl(directory.resolve("systemctl"),
                "hr.service", Duration.ofSeconds(5), (command, timeout) -> {
                    throw new AssertionError("BES application redeploy must not stop the service");
                });
        AtomicBoolean intent = new AtomicBoolean();
        AtomicBoolean nativeFailure = new AtomicBoolean();
        BesWarDeployment bes = new BesWarDeployment(app, directory, password, "manager", 1900, 8080,
                Duration.ofSeconds(10), control, () -> true, (command, timeout) -> {
                    assertThat(intent.get()).isTrue();
                    assertThat(command).containsSubsequence("--host", "127.0.0.1", "--port", "1900",
                            "--user", "manager", "--passwordfile", password.toString(), "deploy",
                            "--name", "hr", "--contextroot", "/longshine", "--redeploy", "true");
                    if (nativeFailure.get()) return 1;
                    Files.write(app, Files.readAllBytes(java.nio.file.Paths.get(command.get(command.size() - 1))));
                    return 0;
                });
        BackendPackagePublication publication = new BackendPackagePublication(app, history, control, 8080,
                Duration.ofSeconds(2), null, bes);
        assertThat(publication.publish(source, task, () -> true, () -> intent.set(true), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
        assertThat(Files.readAllBytes(app)).containsExactly(2);
        assertThat(Files.readAllBytes(publication.previousPackage(task).get())).containsExactly(7);
        assertThat(history.resolve(task.toString()).resolve("incoming.war")).doesNotExist();

        UUID uncertain = UUID.randomUUID();
        nativeFailure.set(true);
        assertThat(publication.publish(source, uncertain, () -> true, () -> intent.set(true), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.UNKNOWN);
        assertThat(history.resolve(uncertain.toString()).resolve("incoming.war")).exists();
        assertThat(Files.readAllBytes(publication.previousPackage(uncertain).get())).containsExactly(2);

        Files.write(config, "<server/>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        intent.set(false);
        assertThat(publication.publish(source, UUID.randomUUID(), () -> true, () -> intent.set(true), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
        assertThat(intent.get()).isFalse();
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
            assertThat(directory.resolve(".hr-package-" + task + ".tmp")).doesNotExist();
            assertThat(result.getOutcome()).isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
            assertThat(result.getOperation()).isEqualTo(operation);
            assertThat(calls).containsExactly("stop", "start");
            assertThat(journal.finish(dispatch, result)).isTrue();
            assertThat(journal.pendingResults(1)).containsExactly(result);
        }
    }

    @Test
    void recoversOnlyTaskOwnedStagingAfterNodeRestart() throws Exception {
        String node = "local-node";
        String fingerprint = String.join("", java.util.Collections.nCopies(64, "a"));
        MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.INTERFACE_PUBLISH;
        MaintenanceTargets.ExecutionTarget scope = new MaintenanceTargets.ExecutionTarget(
                "interface", operation, "service", fingerprint);
        MaintenanceDispatch dispatch = new MaintenanceDispatch(task.toString(), UUID.randomUUID().toString(),
                node, 1, "interface", "service", operation, UUID.randomUUID().toString(), 1, fingerprint,
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                        .put("sha256", fingerprint).put("sizeBytes", 1));
        Path staged = directory.resolve(".hr-package-" + task + ".tmp");
        Path unknown = Files.write(directory.resolve(".hr-package-" + UUID.randomUUID() + ".tmp"), new byte[]{3});
        Path legacy = Files.write(directory.resolve(".hr-package-1234.tmp"), new byte[]{4});
        BackendPackagePublication publication = publication((command, timeout) -> 0);
        Path journalPath = directory.resolve("journal");
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, node)) {
            assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.NEW);
            assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
            assertThat(journal.begin(dispatch.withContinuousLease(1), () -> true)).isTrue();
            Files.write(staged, new byte[]{2});
            publication.removeAbandonedStages(journal, scope, 1, revision -> fingerprint);
            assertThat(staged).exists();
        }
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, node)) {
            journal.settleAbandonedRuns();
            publication.removeAbandonedStages(journal, scope, 2, revision -> fingerprint.replace('a', 'b'));
            assertThat(staged).exists();
            publication.removeAbandonedStages(journal, scope, 2, revision -> fingerprint);
            assertThat(staged).doesNotExist();
            assertThat(unknown).exists();
            assertThat(legacy).exists();
            assertThat(Files.readAllBytes(target)).containsExactly(1);
            assertThat(calls).isEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource(value = MaintenanceTaskRequest.Operation.class, names = {"WAR_PUBLISH", "INTERFACE_PUBLISH"})
    void opensOnlyRetainedPackagesFromSuccessfulPublicationsInTheSameScope(MaintenanceTaskRequest.Operation operation)
            throws Exception {
        String fingerprint = String.join("", java.util.Collections.nCopies(64, "a"));
        if (operation == MaintenanceTaskRequest.Operation.WAR_PUBLISH) {
            target = Files.write(directory.resolve("longshine.war"), new byte[]{1});
        }
        MaintenanceTaskRequest.Operation other = operation == MaintenanceTaskRequest.Operation.WAR_PUBLISH
                ? MaintenanceTaskRequest.Operation.INTERFACE_PUBLISH : MaintenanceTaskRequest.Operation.WAR_PUBLISH;
        BackendPackagePublication publication = publication((command, timeout) -> 0);
        Path journalPath = directory.resolve("journal");
        UUID first;
        UUID second;
        UUID unknown;
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, "local-node")) {
            first = publishAndFinish(publication, journal, operation, fingerprint, true);
            Files.write(source, new byte[]{3, 4});
            second = publishAndFinish(publication, journal, operation, fingerprint, true);
            Files.write(source, new byte[]{5});
            unknown = publishAndFinish(publication, journal, operation, fingerprint, false);
        }
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, "local-node")) {
            assertThat(journal.previousPackageTasks(operation, "interface", "service", 1, revision -> fingerprint, 10))
                    .containsExactly(second, first);
            assertThat(journal.previousPackageTasks(operation, "interface", "service", 1, revision -> fingerprint, 1))
                    .containsExactly(second);
            assertThat(journal.previousPackageTasks(operation, "different", "service", 1, revision -> fingerprint, 10)).isEmpty();
            assertThat(journal.previousPackageTasks(operation, "interface", "other", 1, revision -> fingerprint, 10)).isEmpty();
            assertThat(journal.previousPackageTasks(operation, "interface", "service", 1, revision -> fingerprint.replace('a', 'b'), 10))
                    .isEmpty();
            assertThat(journal.previousPackageTasks(other,
                    "interface", "service", 1, revision -> fingerprint, 10)).isEmpty();
            assertThat(Files.readAllBytes(publication.previousPackage(first).get())).containsExactly(1);
            assertThat(Files.readAllBytes(publication.previousPackage(second).get())).containsExactly(2);
            assertThat(history.resolve(unknown.toString()).resolve("previous")).isRegularFile();
            assertThat(publication.deletePreviousPackage(second, () -> false)).isFalse();
            assertThat(publication.previousPackage(second)).isPresent();
            calls.clear();
            assertThat(publication.deletePreviousPackage(second, () -> true)).isTrue();
            assertThat(publication.deletePreviousPackage(second, () -> true)).isFalse();
            assertThat(publication.previousPackage(second)).isEmpty();
            assertThat(publication.previousPackage(first)).isPresent();
            assertThat(Files.readAllBytes(target)).containsExactly(5);
            assertThat(calls).isEmpty();
        }
    }

    private UUID publishAndFinish(BackendPackagePublication publication, NodeMaintenanceJournal journal,
                                  MaintenanceTaskRequest.Operation operation, String fingerprint, boolean ready)
            throws Exception {
        UUID id = UUID.randomUUID();
        MaintenanceDispatch dispatch = new MaintenanceDispatch(id.toString(), UUID.randomUUID().toString(),
                "local-node", 1, "interface", "service", operation, UUID.randomUUID().toString(), 1, fingerprint,
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                        .put("sha256", fingerprint).put("sizeBytes", Files.size(source)));
        assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.NEW);
        assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
        MaintenanceDispatch running = dispatch.withContinuousLease(1);
        assertThat(journal.begin(running, () -> true)).isTrue();
        MaintenanceResult outcome = publication.execute(running, source, journal, () -> true, () -> ready);
        assertThat(outcome.getOutcome()).isEqualTo(ready ? MaintenanceResult.Outcome.SUCCEEDED : MaintenanceResult.Outcome.UNKNOWN);
        assertThat(journal.finish(running, outcome)).isTrue();
        return id;
    }

    @ParameterizedTest
    @EnumSource(value = MaintenanceTaskRequest.Operation.class, names = {"WAR_PUBLISH", "INTERFACE_PUBLISH"})
    void rollbackUsesRetainedBytesAndPreservesTheCurrentRelease(MaintenanceTaskRequest.Operation operation) throws Exception {
        if (operation == MaintenanceTaskRequest.Operation.WAR_PUBLISH) {
            target = Files.write(directory.resolve("longshine.war"), new byte[]{1});
        }
        BackendPackagePublication publication = publication((command, timeout) -> {
            calls.add(command.get(2));
            return 0;
        });
        assertThat(publication.publish(source, task, () -> true, () -> { }, () -> true))
                .isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
        calls.clear();
        UUID rollback = UUID.randomUUID();
        assertThat(publication.rollback(UUID.randomUUID(), rollback, () -> true, () -> calls.add("intent"), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
        assertThat(calls).isEmpty();
        assertThat(publication.rollback(task, rollback, () -> false, () -> calls.add("intent"), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
        assertThat(calls).isEmpty();
        assertThat(publication.rollback(task, rollback, () -> true, () -> calls.add("intent"), () -> true))
                .isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
        assertThat(calls).containsExactly("intent", "stop", "start");
        assertThat(Files.readAllBytes(target)).containsExactly(1);
        assertThat(Files.readAllBytes(publication.previousPackage(task).get())).containsExactly(1);
        assertThat(Files.readAllBytes(publication.previousPackage(rollback).get())).containsExactly(2);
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
