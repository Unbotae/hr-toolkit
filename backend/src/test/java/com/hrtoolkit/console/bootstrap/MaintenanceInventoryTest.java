package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskViews;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaintenanceInventoryTest {
    @TempDir Path root;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void keepsPreviousPackagesAcrossRevisionChangesOnlyForTheSameBinding() throws Exception {
        Path work = root.resolve("package-node");
        Path live = Files.createDirectory(root.resolve("live")).toRealPath();
        Path other = Files.createDirectory(root.resolve("other")).toRealPath();
        Path config = root.resolve("package-config.json");
        ObjectNode inventory = JSON.createObjectNode().put("nodeId", "node-a").put("revision", 1)
                .put("scopeKey", String.join("", Collections.nCopies(64, "a")));
        inventory.putArray("targets");
        ObjectNode entry = inventory.putArray("frontendTargets").addObject()
                .put("targetId", "web").put("resourceId", "web-resource")
                .put("directory", live.toString().replace('\\', '/')).put("directoryMode", "0755")
                .put("fileMode", "0644").put("expandedLimitBytes", 4096);
        MaintenanceApplicationTest.writePrivate(config, inventory.toString());
        String original = output("--inventory-action=export-execution", "--config=" + config)
                .path("targets").get(0).path("scopeFingerprint").asText();
        String task = recordPackageSuccess(work, original, 1);
        String[] command = {"--inventory-action=list-previous-packages", "--config=" + config, "--work-dir=" + work};
        assertThat(output(command).path("targets").get(0).path("versions").path(0).path("taskId").asText())
                .isEqualTo(task);
        inventory.put("revision", 2);
        Files.write(config, inventory.toString().getBytes(StandardCharsets.UTF_8));
        String newer = output("--inventory-action=export-execution", "--config=" + config)
                .path("targets").get(0).path("scopeFingerprint").asText();
        assertThat(newer).isNotEqualTo(original);
        recordPackageSuccess(work, newer, 2);
        inventory.put("revision", 1);
        Files.write(config, inventory.toString().getBytes(StandardCharsets.UTF_8));
        assertThat(output(command).path("targets").get(0).path("versions").size()).isEqualTo(1);
        inventory.put("revision", 2);
        Files.write(config, inventory.toString().getBytes(StandardCharsets.UTF_8));
        assertThat(output(command).path("targets").get(0).path("versions")).extracting(row -> row.path("taskId").asText())
                .contains(task).hasSize(2);
        String[] exact = {command[0], command[1], command[2], "--task-id=" + task};
        JsonNode historical = output(exact).path("targets").get(0).path("versions");
        assertThat(historical).hasSize(1);
        assertThat(historical.path(0).path("taskId").asText()).isEqualTo(task);
        assertThat(historical.path(0).path("available").booleanValue()).isFalse();
        assertThat(output(command[0], command[1], command[2], "--task-id=" + UUID.randomUUID())
                .path("targets").get(0).path("versions").isEmpty()).isTrue();
        assertThatThrownBy(() -> output(command[0], command[1], command[2], "--task-id=../previous"))
                .isInstanceOf(IllegalArgumentException.class);
        String key = inventory.path("scopeKey").asText();
        inventory.put("scopeKey", String.join("", Collections.nCopies(64, "b")));
        Files.write(config, inventory.toString().getBytes(StandardCharsets.UTF_8));
        assertThat(output(command).path("targets").get(0).path("versions").isEmpty()).isTrue();
        inventory.put("scopeKey", key);
        entry.put("directory", other.toString().replace('\\', '/'));
        Files.write(config, inventory.toString().getBytes(StandardCharsets.UTF_8));
        assertThat(output(command).path("targets").get(0).path("versions").isEmpty()).isTrue();
        assertThat(output(exact).path("targets").get(0).path("versions").isEmpty()).isTrue();
    }

    private static String recordPackageSuccess(Path work, String fingerprint, long revision) throws Exception {
        String task = UUID.randomUUID().toString();
        String dispatch = UUID.randomUUID().toString();
        MaintenanceDispatch offer = new MaintenanceDispatch(task, dispatch, "node-a", revision,
                        "web", "web-resource", Operation.FRONTEND_PUBLISH, UUID.randomUUID().toString(), 1, fingerprint,
                        JSON.createObjectNode().put("sha256", fingerprint).put("sizeBytes", 1));
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.NODE);
             NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(work.resolve("maintenance-journal"), "node-a")) {
            assertThat(journal.recordOffer(offer, () -> true).name()).isEqualTo("NEW");
            assertThat(journal.authorizeOffer(offer, () -> true)).isTrue();
            assertThat(journal.begin(offer.withContinuousLease(1), () -> true)).isTrue();
            assertThat(journal.finish(offer.withContinuousLease(1),
                    MaintenanceResult.frontend(task, dispatch, MaintenanceResult.Outcome.SUCCEEDED, null))).isTrue();
        }
        return task;
    }

    @Test void exportsOnlyTheNodeInventoryAndStartsNoWorkDirectory() throws Exception {
        Path config = root.resolve("empty.json");
        MaintenanceApplicationTest.writePrivate(config, "{\"nodeId\":\"node-a\",\"revision\":1,\"targets\":[]}");
        JsonNode exported = output("--inventory-action=export-execution", "--config=" + config);
        assertThat(exported).isEqualTo(JSON.readTree("{\"nodeId\":\"node-a\",\"revision\":1,\"targets\":[]}"));
        assertThat(root.resolve(".maintenance-role")).doesNotExist();
    }

    @Test void exportsAnOpaquePinThatChangesOnlyWithTheDatabaseScope() throws Exception {
        String key = "0f210487cd3a4a519a063e3afce0103c92fe9ee9f14c42e5447710170e3942a3";
        String inventory = "{\"nodeId\":\"node-a\",\"revision\":1,\"scopeKey\":\"" + key + "\",\"targets\":["
                + "{\"targetId\":\"db\",\"resourceId\":\"resource-db\",\"driver\":\"DM\",\"host\":\"DB.example\","
                + "\"port\":5236,\"schema\":\"Fixture_1\",\"credentialFile\":\"private.json\"}]}";
        Path credential = root.resolve("private.json");
        MaintenanceApplicationTest.writePrivate(credential, "{\"username\":\"fixture-user\",\"password\":\"first-fixture-password\"}");
        JsonNode exported = export("initial", inventory);
        String pin = exported.path("targets").get(0).path("scopeFingerprint").asText();
        assertThat(pin).matches("[0-9a-f]{64}");
        assertThat(exported.toString()).doesNotContain(key, "DB.example", "Fixture_1", "5236", "private.json", "fixture-user", "first-fixture-password");

        Files.write(credential, "{\"username\":\"fixture-user\",\"password\":\"rotated-fixture-password\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(export("rotated", inventory.replace("DB.example", "db.example"))).isEqualTo(exported);
        assertThat(export("changed-host", inventory.replace("DB.example", "other.example"))).isNotEqualTo(exported);
        assertThat(export("changed-port", inventory.replace("5236", "5237"))).isNotEqualTo(exported);
        assertThat(export("changed-schema", inventory.replace("Fixture_1", "Fixture_2"))).isNotEqualTo(exported);
        Files.write(credential, "{\"username\":\"another-user\",\"password\":\"rotated-fixture-password\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(export("changed-user", inventory)).isNotEqualTo(exported);
        assertThatThrownBy(() -> export("missing-key", inventory.replace("\"scopeKey\":\"" + key + "\",", "")))
                .hasMessageContaining("scope key");
    }

    @Test void bindsBackupOperationsToThePrivateMailboxDirectoryAndPlan() throws Exception {
        String scopeKey = "0f210487cd3a4a519a063e3afce0103c92fe9ee9f14c42e5447710170e3942a3";
        String binding = "38b9bedbb8477bfe0a14096076c234bbdb847e48134c603678556e0f46b8444b";
        String mailboxDirectory = root.resolve("local-backup-mailbox").toString().replace('\\', '/');
        ObjectNode inventory = JSON.createObjectNode().put("nodeId", "node-a").put("revision", 1).put("scopeKey", scopeKey);
        inventory.putArray("targets");
        inventory.putArray("backupTargets").addObject().put("targetId", "plan").put("resourceId", "backup")
                .put("mailboxDirectory", mailboxDirectory).put("mailboxBinding", binding);
        String source = inventory.toString();
        JsonNode original = export("original-backup", source);
        JsonNode moved = export("changed-mailbox", source.replace("local-backup-mailbox", "other-mailbox"));
        JsonNode rebound = export("changed-binding", source.replace(binding, scopeKey));
        assertThat(original.toString()).doesNotContain(scopeKey, binding, mailboxDirectory, "mailboxDirectory", "mailboxBinding");
        assertThat(original.path("targets")).extracting(target -> target.path("operation").asText())
                .containsExactlyInAnyOrder("BACKUP_PLAN_READ", "BACKUP_PLAN_UPDATE", "BACKUP_HISTORY", "BACKUP_ARTIFACT_DELETE", "BACKUP_ARTIFACT_DOWNLOAD");
        for (int i = 0; i < original.path("targets").size(); i++) {
            JsonNode pin = original.path("targets").get(i).path("scopeFingerprint");
            assertThat(pin.textValue()).matches("[0-9a-f]{64}");
            assertThat(pin).isNotEqualTo(moved.path("targets").get(i).path("scopeFingerprint"))
                    .isNotEqualTo(rebound.path("targets").get(i).path("scopeFingerprint"));
        }
    }

    @Test void exportsSqlObservationScopeWithoutDatabaseDetails() throws Exception {
        String key = String.join("", java.util.Collections.nCopies(64, "b"));
        Path credential = root.resolve("observer.json");
        MaintenanceApplicationTest.writePrivate(credential,
                "{\"username\":\"observer-user\",\"password\":\"observer-fixture-password\"}");
        Path center = root.resolve("observation-center");
        String executor;
        String entry;
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(center, RuntimeRole.CENTER);
             ToolkitDatabase db = MaintenanceDatabase.open(center.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            executor = pair(registration, "observer");
            entry = pair(registration, "application");
        }
        ObjectNode config = JSON.createObjectNode().put("nodeId", executor).put("revision", 1).put("scopeKey", key);
        config.putArray("targets");
        config.putArray("sqlObservationTargets").addObject().put("targetId", "observe-hr")
                .put("host", "database.example").put("port", 5236).put("observedUsername", "HR_BUSINESS")
                .put("credentialFile", "observer.json");
        String source = config.toString();
        JsonNode result = export("observe", source);
        JsonNode target = result.path("targets").get(0);
        assertThat(target.path("operation").asText()).isEqualTo("SQL_OBSERVATION");
        assertThat(target.path("scopeFingerprint").asText()).matches("[0-9a-f]{64}");
        assertThat(result.toString()).doesNotContain(key, "database.example", "5236", "HR_BUSINESS",
                "observer-user", "observer.json", "observer-fixture-password");
        Files.write(credential, "{\"username\":\"observer-user\",\"password\":\"rotated-fixture-password\"}"
                .getBytes(StandardCharsets.UTF_8));
        assertThat(export("rotate", source)).isEqualTo(result);
        assertThat(export("change-account", source.replace("HR_BUSINESS", "OTHER_HR"))).isNotEqualTo(result);
        assertThat(export("change-endpoint", source.replace("5236", "5237"))).isNotEqualTo(result);
        Path exported = root.resolve("observation-execution.json");
        MaintenanceApplicationTest.writePrivate(exported, result.toString());
        assertThat(publish("publish-execution", center, exported).path("revision").longValue()).isEqualTo(1);
        ObjectNode binding = JSON.createObjectNode().put("nodeId", entry).put("expectedRevision", 0);
        binding.putArray("targets").addObject().put("targetId", "app-sql").put("executorNodeId", executor)
                .put("executorRevision", 1).put("executorTargetId", "observe-hr").put("operation", "SQL_OBSERVATION");
        Path bindingPath = root.resolve("observation-entry.json");
        MaintenanceApplicationTest.writePrivate(bindingPath, binding.toString());
        publish("publish-entry", center, bindingPath);
        try (ToolkitDatabase db = MaintenanceDatabase.open(center.resolve("data"))) {
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);
            MaintenanceTaskViews.ObservationTarget resolved = views.currentObservationTarget(entry, "app-sql", 1).get();
            assertThat(resolved.getNodeId()).isEqualTo(executor);
            assertThat(resolved.getTargetId()).isEqualTo("observe-hr");
            assertThat(resolved.getScopeFingerprint()).isEqualTo(target.path("scopeFingerprint").asText());
            assertThat(views.currentObservationTarget(entry, "app-sql", 2)).isEmpty();
            assertThat(views.currentObservationTarget(executor, "app-sql", 1)).isEmpty();
        }
        config.put("revision", 2);
        Files.write(exported, export("revision-two", config.toString()).toString().getBytes(StandardCharsets.UTF_8));
        publish("publish-execution", center, exported);
        try (ToolkitDatabase db = MaintenanceDatabase.open(center.resolve("data"))) {
            assertThat(new MaintenanceTaskViews(db).currentObservationTarget(entry, "app-sql", 1)).isEmpty();
        }
        config.remove("scopeKey");
        assertThatThrownBy(() -> export("no-key", config.toString())).hasMessageContaining("scope key");
    }

    private JsonNode export(String name, String inventory) throws Exception {
        Path file = root.resolve(name + ".json");
        MaintenanceApplicationTest.writePrivate(file, inventory);
        return output("--inventory-action=export-execution", "--config=" + file);
    }

    @Test void publishesVersionedPairedInventoriesAndAuditsOnlyCommittedChanges() throws Exception {
        Path center = root.resolve("center");
        String entry;
        String executor;
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(center, RuntimeRole.CENTER);
             ToolkitDatabase db = MaintenanceDatabase.open(center.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            entry = pair(registration, "application");
            executor = pair(registration, "database");
        }
        Path execution = root.resolve("execution.json");
        MaintenanceApplicationTest.writePrivate(execution, "{\"nodeId\":\"" + executor + "\",\"revision\":1,\"targets\":["
                + "{\"targetId\":\"db\",\"resourceId\":\"resource-db\",\"operation\":\"RELATIONS_OVERVIEW\"}]}");
        Path binding = root.resolve("entry.json");
        MaintenanceApplicationTest.writePrivate(binding, "{\"nodeId\":\"" + entry + "\",\"expectedRevision\":0,\"targets\":["
                + "{\"targetId\":\"app-db\",\"executorNodeId\":\"" + executor + "\",\"executorRevision\":1,"
                + "\"executorTargetId\":\"db\",\"operation\":\"RELATIONS_OVERVIEW\"}]}");
        assertThatThrownBy(() -> publish("publish-entry", center, binding)).hasMessage("TARGET_UNAVAILABLE");
        assertThat(publish("publish-execution", center, execution).path("revision").longValue()).isEqualTo(1);
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(center, RuntimeRole.CENTER)) {
            assertThatThrownBy(() -> publish("publish-entry", center, binding)).hasMessageContaining("工作目录正在使用");
        }
        assertThat(publish("publish-entry", center, binding).path("revision").longValue()).isEqualTo(1);
        assertThatThrownBy(() -> publish("publish-execution", center, execution)).hasMessage("REVISION_CONFLICT");

        try (ToolkitDatabase db = MaintenanceDatabase.open(center.resolve("data"));
             Connection connection = db.openConnection(); Statement sql = connection.createStatement();
             ResultSet audit = sql.executeQuery("SELECT node_id,event_type,details_json FROM audit_events ORDER BY id")) {
            assertThat(audit.next()).isTrue();
            assertThat(audit.getString("node_id")).isEqualTo(executor);
            assertThat(audit.getString("event_type")).isEqualTo("MAINTENANCE_EXECUTION_INVENTORY_PUBLISHED");
            assertThat(JSON.readTree(audit.getString("details_json")).path("revision").longValue()).isEqualTo(1);
            assertThat(audit.next()).isTrue();
            assertThat(audit.getString("node_id")).isEqualTo(entry);
            assertThat(audit.getString("event_type")).isEqualTo("MAINTENANCE_ENTRY_INVENTORY_PUBLISHED");
            assertThat(audit.next()).isFalse();
        }
    }

    @Test void refusesMissingWorkDirectoryAndManifestWithConnectionParameters() throws Exception {
        Path missing = root.resolve("missing");
        Path valid = root.resolve("execution.json");
        MaintenanceApplicationTest.writePrivate(valid, "{\"nodeId\":\"node-a\",\"revision\":1,\"targets\":[]}");
        assertThatThrownBy(() -> publish("publish-execution", missing, valid)).hasMessageContaining("existing maintenance center");
        assertThat(missing).doesNotExist();

        Path invalid = root.resolve("private.json");
        MaintenanceApplicationTest.writePrivate(invalid, "{\"nodeId\":\"node-a\",\"revision\":1,\"targets\":[{"
                + "\"targetId\":\"db\",\"resourceId\":\"resource-db\",\"operation\":\"RELATIONS_OVERVIEW\","
                + "\"password\":\"fixture-should-never-be-echoed\"}]}");
        assertThatThrownBy(() -> publish("publish-execution", missing, invalid)).hasMessageContaining("fields")
                .hasMessageNotContaining("fixture-should-never-be-echoed");
    }

    private static JsonNode publish(String action, Path work, Path config) throws Exception {
        return output("--inventory-action=" + action, "--work-dir=" + work, "--config=" + config);
    }

    private static JsonNode output(String... args) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try (PrintStream output = new PrintStream(buffer, true, StandardCharsets.UTF_8.name())) {
            System.setOut(output);
            MaintenanceApplication.main(args);
        } finally {
            System.setOut(previous);
        }
        return JSON.readTree(buffer.toByteArray());
    }

    private static String pair(NodeRegistrationService registration, String name) throws Exception {
        Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(1));
        registration.pair(invitation.getNodeId(), invitation.getCode());
        return invitation.getNodeId();
    }
}
