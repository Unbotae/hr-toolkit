package com.hrtoolkit.console.platform.store;

import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.PreparedStatement;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class MaintenanceNodeDatabaseTest {
    @TempDir Path directory;

    @Test void upgradesVersionFiveWithAnExistingBackupConflictResult() throws Exception {
        Path state = directory.resolve("journal");
        if (Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null) {
            Files.createDirectory(state, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        String task = "a2345678-abcd-1234-9876-abcdef123456";
        String dispatch = "b2345678-abcd-1234-9876-abcdef123456";
        String epoch = "c2345678-abcd-1234-9876-abcdef123456";
        try (ToolkitDatabase db = new ToolkitDatabase(state, MaintenanceNodeDatabase.migrations().subList(0, 5))) {
            db.transaction(c -> {
                try (Statement sql = c.createStatement()) {
                    sql.executeUpdate("UPDATE maintenance_node_identity SET node_id = 'node-a'");
                    sql.executeUpdate("INSERT INTO maintenance_node_acceptance (task_id, dispatch_id, executor_node_id, "
                            + "executor_revision, executor_target_id, resource_id, operation_id, center_epoch, lease_sequence, "
                            + "scope_fingerprint, update_json) VALUES ('" + task + "','" + dispatch
                            + "','node-a',1,'backup','resource','BACKUP_PLAN_UPDATE','" + epoch + "',1,REPEAT('a',64),"
                            + "'{\"expectedRevision\":0,\"enabled\":true,\"zone\":\"UTC\",\"time\":\"01:00\"}')");
                    sql.executeUpdate("INSERT INTO maintenance_node_run (task_id, owner_id, started_at) "
                            + "SELECT task_id, center_epoch, CURRENT_TIMESTAMP FROM maintenance_node_acceptance");
                    sql.executeUpdate("INSERT INTO maintenance_node_backup_result (task_id,outcome,reason) "
                            + "SELECT task_id,'FAILED_SAFE','REVISION_CONFLICT' FROM maintenance_node_run");
                }
                return null;
            });
        }
        MaintenanceResult conflict = MaintenanceResult.backup(task, dispatch, Operation.BACKUP_PLAN_UPDATE,
                Outcome.FAILED_SAFE, null, Reason.REVISION_CONFLICT);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(state, "node-a")) {
            assertThat(journal.pendingResults(1)).containsExactly(conflict);
            assertThat(journal.acknowledge(conflict)).isTrue();
        }
    }

    @Test void upgradesVersionThreeWithoutLosingUnacknowledgedRelationResults() throws Exception {
        Path state = directory.resolve("journal");
        if (Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null) {
            Files.createDirectory(state, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        try (ToolkitDatabase db = new ToolkitDatabase(state, MaintenanceNodeDatabase.migrations().subList(0, 3))) {
            db.transaction(c -> {
                try (Statement sql = c.createStatement()) {
                    sql.executeUpdate("UPDATE maintenance_node_identity SET node_id = 'node-a'");
                }
                try (PreparedStatement row = c.prepareStatement(
                        "INSERT INTO maintenance_node_acceptance (task_id, dispatch_id, executor_node_id, executor_revision, "
                                + "executor_target_id, resource_id, operation_id, center_epoch, lease_sequence) "
                                + "VALUES (?, ?, 'node-a', 1, 'target-a', 'resource-a', 'RELATIONS_OVERVIEW', ?, 1)")) {
                    row.setString(1, "a2345678-abcd-1234-9876-abcdef123456");
                    row.setString(2, "b2345678-abcd-1234-9876-abcdef123456");
                    row.setString(3, "c2345678-abcd-1234-9876-abcdef123456");
                    row.executeUpdate();
                }
                try (Statement sql = c.createStatement()) {
                    sql.executeUpdate("INSERT INTO maintenance_node_run (task_id, owner_id, started_at, finished_at, "
                            + "outcome, table_count) SELECT task_id, center_epoch, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, "
                            + "'SUCCEEDED', 2 FROM maintenance_node_acceptance");
                }
                return null;
            });
        }
        MaintenanceResult relation = new MaintenanceResult("a2345678-abcd-1234-9876-abcdef123456",
                "b2345678-abcd-1234-9876-abcdef123456", Outcome.SUCCEEDED, 2);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(state, "node-a")) {
            assertThat(journal.pendingResults(1)).containsExactly(relation);
            assertThat(journal.acknowledge(relation)).isTrue();
            assertThat(journal.pendingResults(1)).isEmpty();
        }
        try (ToolkitDatabase migrated = MaintenanceNodeDatabase.open(state)) {
            assertThat(migrated.schemaVersion()).isEqualTo(12);
        }
    }
}
