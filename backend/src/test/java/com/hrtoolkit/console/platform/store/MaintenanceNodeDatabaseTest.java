package com.hrtoolkit.console.platform.store;

import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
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
            assertThat(migrated.schemaVersion()).isEqualTo(5);
        }
    }
}
