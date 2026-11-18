package com.hrtoolkit.console.platform.store;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaintenanceDatabaseTest {
    @TempDir Path directory;

    @Test void upgradesActualVersionThreeWithoutInventingAnExecutorForLegacyTasks() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory, MaintenanceDatabase.migrations().subList(0, 3))) {
            assertThat(db.schemaVersion()).isEqualTo(3);
            db.transaction(c -> {
                try (Statement s = c.createStatement()) {
                    insertLegacyTask(s);
                    s.executeUpdate("INSERT INTO account_active_tasks VALUES ('operator-id','legacy-task')");
                    s.executeUpdate("INSERT INTO maintenance_resource_locks VALUES ('a','db-resource','legacy-task')");
                    s.executeUpdate("INSERT INTO maintenance_task_outbox(task_id) VALUES ('legacy-task')");
                }
                return null;
            });
        }

        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(32);
            try (ResultSet rows = s.executeQuery("SELECT t.task_state FROM tasks t "
                    + "JOIN maintenance_task_outbox o ON o.task_id=t.id "
                    + "JOIN maintenance_resource_locks l ON l.task_id=t.id "
                    + "JOIN account_active_tasks a ON a.task_id=t.id WHERE t.id='legacy-task'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("QUEUED");
            }
            try (ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM maintenance_task_bindings")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
            try (ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM maintenance_browser_admissions")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
        }
    }

    @Test void upgradesVersionSevenTargetsWithAnOptionalValidatedFingerprint() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory, MaintenanceDatabase.migrations().subList(0, 7));
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(7);
            s.executeUpdate("INSERT INTO nodes(id,display_name) VALUES ('executor','Executor')");
            s.executeUpdate("INSERT INTO maintenance_execution_revisions(node_id,revision) VALUES ('executor',1)");
            s.executeUpdate("INSERT INTO maintenance_execution_targets(node_id,revision,target_id,operation_id,resource_id) "
                    + "VALUES ('executor',1,'db','RELATIONS_OVERVIEW','db-resource')");
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(32);
            try (ResultSet rows = s.executeQuery("SELECT resource_id,scope_fingerprint FROM maintenance_execution_targets")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("db-resource");
                assertThat(rows.getString(2)).isNull();
            }
            assertThatThrownBy(() -> s.executeUpdate("UPDATE maintenance_execution_targets SET scope_fingerprint="
                    + "REPEAT('A',64)")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> s.executeUpdate("UPDATE maintenance_execution_targets SET scope_fingerprint='abc'"))
                    .isInstanceOf(SQLException.class);
        }
    }

    @Test void upgradesVersionEightResultWithoutInventingARefusalReason() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory, MaintenanceDatabase.migrations().subList(0, 8));
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(8);
            insertLegacyTask(s);
            insertLegacyDispatch(s);
            s.executeUpdate("INSERT INTO maintenance_task_results(task_id,outcome,table_count) "
                    + "VALUES ('legacy-task','FAILED_SAFE',NULL)");
            s.executeUpdate("UPDATE tasks SET task_state='FAILED_SAFE' WHERE id='legacy-task'");
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(32);
            try (ResultSet rows = s.executeQuery("SELECT outcome,table_count,reason FROM maintenance_task_results")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("FAILED_SAFE");
                assertThat(rows.getObject(2)).isNull();
                assertThat(rows.getString(3)).isNull();
            }
            assertThatThrownBy(() -> s.executeUpdate("UPDATE maintenance_task_results SET reason='OTHER'"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> s.executeUpdate("UPDATE maintenance_task_results SET "
                    + "outcome='UNKNOWN',reason='SCOPE_MISMATCH'")).isInstanceOf(SQLException.class);
        }
    }

    @Test void upgradesVersionNineWithoutChangingLegacyResultChecks() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory, MaintenanceDatabase.migrations().subList(0, 9));
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(9);
            insertLegacyTask(s);
            insertLegacyDispatch(s);
            s.executeUpdate("INSERT INTO maintenance_task_results(task_id,outcome,table_count,reason) "
                    + "VALUES ('legacy-task','FAILED_SAFE',NULL,'SCOPE_MISMATCH')");
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(32);
            try (ResultSet rows = s.executeQuery("SELECT t.update_json,r.reason FROM maintenance_tasks t "
                    + "JOIN maintenance_task_results r ON r.task_id=t.task_id")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isNull();
                assertThat(rows.getString(2)).isEqualTo("SCOPE_MISMATCH");
            }
            assertThatThrownBy(() -> s.executeUpdate("UPDATE maintenance_task_results "
                    + "SET reason='REVISION_CONFLICT'")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> s.executeUpdate("UPDATE maintenance_task_results "
                    + "SET reason=NULL,outcome='SUCCEEDED'")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> s.executeUpdate("UPDATE maintenance_tasks SET update_json='{}'"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> s.executeUpdate("INSERT INTO maintenance_backup_task_results "
                    + "(task_id,operation_id,outcome) VALUES ('legacy-task','BACKUP_PLAN_UPDATE','UNKNOWN')"))
                    .isInstanceOf(SQLException.class);
        }
    }

    @Test void upgradesVersionTenWithoutChangingDispatchOrItsHolds() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory, MaintenanceDatabase.migrations().subList(0, 10));
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(10);
            insertLegacyTask(s);
            insertLegacyDispatch(s);
            s.executeUpdate("UPDATE tasks SET task_state='DISPATCHED' WHERE id='legacy-task'");
            s.executeUpdate("INSERT INTO account_active_tasks VALUES ('operator-id','legacy-task')");
            s.executeUpdate("INSERT INTO maintenance_resource_locks VALUES ('a','db-resource','legacy-task')");
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(32);
            try (ResultSet rows = s.executeQuery("SELECT t.task_state,d.dispatch_id,d.center_epoch FROM tasks t "
                    + "JOIN maintenance_task_dispatches d ON d.task_id=t.id "
                    + "JOIN maintenance_resource_locks l ON l.task_id=t.id "
                    + "JOIN account_active_tasks a ON a.task_id=t.id WHERE t.id='legacy-task'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("DISPATCHED");
                assertThat(rows.getString(2)).isEqualTo("00000000-0000-0000-0000-000000000001");
                assertThat(rows.getString(3)).isEqualTo("old-epoch");
            }
            try (ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM maintenance_task_offers")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
        }
    }

    @Test void upgradesVersionElevenWithAnExistingTypedBackupResult() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory, MaintenanceDatabase.migrations().subList(0, 11));
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            insertLegacyTask(s, "BACKUP_HISTORY", "db.backup.mode");
            insertLegacyDispatch(s, "BACKUP_HISTORY");
            s.executeUpdate("INSERT INTO maintenance_backup_task_results (task_id,operation_id,outcome,reason) "
                    + "VALUES ('legacy-task','BACKUP_HISTORY','FAILED_SAFE','SCOPE_MISMATCH')");
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet rows = s.executeQuery("SELECT operation_id,outcome,reason FROM maintenance_backup_task_results")) {
            assertThat(db.schemaVersion()).isEqualTo(32);
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).isEqualTo("BACKUP_HISTORY");
            assertThat(rows.getString(2)).isEqualTo("FAILED_SAFE");
            assertThat(rows.getString(3)).isEqualTo("SCOPE_MISMATCH");
            assertThatThrownBy(() -> s.executeUpdate("UPDATE maintenance_backup_task_results SET reason='ARTIFACT_BUSY'"))
                    .isInstanceOf(SQLException.class);
        }
    }

    @Test void upgradesVersionTwelveWithoutResolvingExistingUnknownResults() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory, MaintenanceDatabase.migrations().subList(0, 12));
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            insertLegacyTask(s, "BACKUP_HISTORY", "db.backup.mode");
            insertLegacyDispatch(s, "BACKUP_HISTORY");
            s.executeUpdate("UPDATE tasks SET task_state='UNKNOWN' WHERE id='legacy-task'");
            s.executeUpdate("INSERT INTO maintenance_backup_task_results (task_id,operation_id,outcome) "
                    + "VALUES ('legacy-task','BACKUP_HISTORY','UNKNOWN')");
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet rows = s.executeQuery("SELECT t.task_state,b.outcome,v.verified_outcome FROM tasks t "
                     + "JOIN maintenance_backup_task_results b ON b.task_id=t.id "
                     + "LEFT JOIN maintenance_backup_reconciliations v ON v.task_id=b.task_id WHERE t.id='legacy-task'")) {
            assertThat(db.schemaVersion()).isEqualTo(32);
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).isEqualTo("UNKNOWN");
            assertThat(rows.getString(2)).isEqualTo("UNKNOWN");
            assertThat(rows.getString(3)).isNull();
        }
    }

    private static void insertLegacyDispatch(Statement s) throws SQLException {
        insertLegacyDispatch(s, "RELATIONS_OVERVIEW");
    }

    private static void insertLegacyDispatch(Statement s, String operation) throws SQLException {
        s.executeUpdate("INSERT INTO maintenance_execution_revisions(node_id,revision) VALUES ('a',1)");
        s.executeUpdate("INSERT INTO maintenance_execution_targets(node_id,revision,target_id,operation_id,resource_id) "
                + "VALUES ('a',1,'db','" + operation + "','db-resource')");
        s.executeUpdate("INSERT INTO maintenance_task_bindings(task_id,node_id,resource_id,operation_id,"
                + "executor_node_id,executor_revision,executor_target_id) "
                + "VALUES ('legacy-task','a','db-resource','" + operation + "','a',1,'db')");
        s.executeUpdate("INSERT INTO maintenance_task_dispatches(task_id,dispatch_id,center_epoch) "
                + "VALUES ('legacy-task','00000000-0000-0000-0000-000000000001','old-epoch')");
    }

    @Test void indexesPreviouslySubmittedPackagesWithoutInventingUploadMetadata() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory, MaintenanceDatabase.migrations().subList(0, 25));
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            assertThat(db.schemaVersion()).isEqualTo(25);
            insertLegacyTask(s, "WAR_PUBLISH", "package.war",
                    "'{\"sha256\":\"" + String.join("", java.util.Collections.nCopies(64, "a")) + "\",\"sizeBytes\":42}'");
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet rows = s.executeQuery("SELECT operation_id,sha256,display_name,size_bytes,uploaded_at "
                     + "FROM maintenance_package_versions")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).isEqualTo("WAR_PUBLISH");
            assertThat(rows.getString(2)).matches("a{64}");
            assertThat(rows.getString(3)).isEqualTo(rows.getString(2));
            assertThat(rows.getLong(4)).isEqualTo(42);
            assertThat(rows.getObject(5)).isNull();
            assertThat(rows.next()).isFalse();
        }
    }

    @Test void upgradesExistingPublicationInventoryWithIdenticalHistoryBindings() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory, MaintenanceDatabase.migrations().subList(0, 27));
             Connection c = db.openConnection(); Statement s = c.createStatement()) {
            insertLegacyTask(s, "WAR_PUBLISH", "package.war", "'{}'");
            insertLegacyDispatch(s, "WAR_PUBLISH");
            s.executeUpdate("UPDATE maintenance_execution_targets SET scope_fingerprint=REPEAT('a',64)");
            s.executeUpdate("INSERT INTO maintenance_target_bindings "
                    + "(node_id,settings_revision,target_id,operation_id,resource_id,executor_node_id,executor_revision,executor_target_id) "
                    + "VALUES ('a',1,'db','WAR_PUBLISH','db-resource','a',1,'db')");
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet rows = s.executeQuery("SELECT b.operation_id,b.resource_id,b.executor_node_id,b.executor_revision,"
                    + "b.executor_target_id,e.scope_fingerprint FROM maintenance_target_bindings b "
                    + "JOIN maintenance_execution_targets e ON e.node_id=b.executor_node_id AND e.revision=b.executor_revision "
                    + "AND e.target_id=b.executor_target_id AND e.operation_id=b.operation_id AND e.resource_id=b.resource_id "
                    + "ORDER BY b.operation_id")) {
            assertThat(db.schemaVersion()).isEqualTo(32);
            for (String operation : java.util.Arrays.asList("WAR_PREVIOUS_DELETE", "WAR_PREVIOUS_ROLLBACK", "WAR_PUBLISH")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo(operation);
                assertThat(rows.getString(2)).isEqualTo("db-resource");
                assertThat(rows.getString(3)).isEqualTo("a");
                assertThat(rows.getLong(4)).isEqualTo(1);
                assertThat(rows.getString(5)).isEqualTo("db");
                assertThat(rows.getString(6)).matches("a{64}");
            }
            assertThat(rows.next()).isFalse();
        }
    }

    private static void insertLegacyTask(Statement s) throws SQLException {
        insertLegacyTask(s, "RELATIONS_OVERVIEW", "db.relations");
    }

    private static void insertLegacyTask(Statement s, String operation, String feature) throws SQLException {
        insertLegacyTask(s, operation, feature, null);
    }

    private static void insertLegacyTask(Statement s, String operation, String feature, String update) throws SQLException {
        s.executeUpdate("INSERT INTO nodes(id,display_name) VALUES ('a','Legacy entry')");
        s.executeUpdate("INSERT INTO accounts(id,username) VALUES ('operator-id','operator')");
        s.executeUpdate("INSERT INTO node_settings (node_id,revision,settings_json,validated_at) "
                + "VALUES ('a',1,'{}',CURRENT_TIMESTAMP)");
        s.executeUpdate("INSERT INTO maintenance_targets "
                + "(node_id,settings_revision,target_id,operation_id,resource_id) "
                + "VALUES ('a',1,'db','" + operation + "','db-resource')");
        s.executeUpdate("INSERT INTO tasks (id,node_id,account_id,feature_id,task_state) "
                + "VALUES ('legacy-task','a','operator-id','" + feature + "','QUEUED')");
        s.executeUpdate("INSERT INTO maintenance_tasks (task_id,account_id,node_id,settings_revision,"
                + "target_id,operation_id,resource_id,request_key,request_hash,login_revision"
                + (update == null ? "" : ",update_json") + ") "
                + "VALUES ('legacy-task','operator-id','a',1,'db','" + operation + "','db-resource',"
                + "'legacy-key',X'0000000000000000000000000000000000000000000000000000000000000000',1"
                + (update == null ? "" : "," + update) + ")");
    }
}
