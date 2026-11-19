package com.hrtoolkit.console.platform.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** Dedicated maintenance node schema. Its migration history begins independently of center stores. */
public final class MaintenanceNodeDatabase {
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");

    private MaintenanceNodeDatabase() { }

    /** The caller supplies a journal directory inside a trusted private work directory. */
    public static ToolkitDatabase open(Path directory) throws IOException, SQLException {
        Path absolute = directory.toAbsolutePath().normalize();
        boolean posix = Files.getFileAttributeView(absolute, PosixFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS) != null;
        if (posix) {
            Files.createDirectories(absolute, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        } else {
            Files.createDirectories(absolute);
        }
        if (!Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Maintenance journal path must be a real directory");
        }
        if (posix && !OWNER_ONLY.containsAll(Files.getPosixFilePermissions(absolute, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Maintenance journal directory must be accessible only to its owner");
        }
        return new ToolkitDatabase(absolute, migrations());
    }

    static List<SchemaMigration> migrations() {
        return Arrays.asList(new SchemaMigration(1, "maintenance node acceptance journal", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_node_identity ("
                        + "lock_id INT PRIMARY KEY CHECK(lock_id = 1), node_id VARCHAR(128) UNIQUE)",
                "CREATE TABLE IF NOT EXISTS maintenance_node_acceptance ("
                        + "task_id VARCHAR(36) PRIMARY KEY, dispatch_id VARCHAR(36) NOT NULL UNIQUE, "
                        + "executor_node_id VARCHAR(128) NOT NULL REFERENCES maintenance_node_identity(node_id), "
                        + "executor_revision BIGINT NOT NULL CHECK(executor_revision > 0), "
                        + "executor_target_id VARCHAR(128) NOT NULL, resource_id VARCHAR(128) NOT NULL, "
                        + "operation_id VARCHAR(64) NOT NULL, center_epoch VARCHAR(36) NOT NULL, "
                        + "lease_sequence BIGINT NOT NULL CHECK(lease_sequence > 0), "
                        + "accepted_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> {
            try (Statement s = c.createStatement()) {
                s.executeUpdate("INSERT INTO maintenance_node_identity (lock_id) VALUES (1)");
            }
        }), new SchemaMigration(2, "maintenance node execution journal and result outbox", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_node_run ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_acceptance(task_id), "
                        + "owner_id VARCHAR(36) NOT NULL, started_at TIMESTAMP WITH TIME ZONE, "
                        + "finished_at TIMESTAMP WITH TIME ZONE, outcome VARCHAR(16), table_count INT, "
                        + "acknowledged_at TIMESTAMP WITH TIME ZONE, "
                        + "CHECK ((outcome IS NULL AND finished_at IS NULL AND table_count IS NULL "
                        + "AND acknowledged_at IS NULL) OR (outcome IS NOT NULL AND finished_at IS NOT NULL "
                        + "AND started_at IS NOT NULL AND ((outcome = 'SUCCEEDED' AND table_count IS NOT NULL "
                        + "AND table_count >= 0) OR (outcome IN ('FAILED_SAFE', 'UNKNOWN') AND table_count IS NULL)))))",
                "CREATE INDEX IF NOT EXISTS maintenance_node_pending_idx "
                        + "ON maintenance_node_run (acknowledged_at, finished_at, task_id)"
        ), c -> { }), new SchemaMigration(3, "maintenance node scope refusal outbox", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD COLUMN IF NOT EXISTS scope_fingerprint VARCHAR(64)",
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_scope_fingerprint "
                        + "CHECK (scope_fingerprint IS NULL OR REGEXP_LIKE(scope_fingerprint,'^[0-9a-f]{64}$','c'))",
                "CREATE TABLE IF NOT EXISTS maintenance_node_refusal ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_acceptance(task_id), "
                        + "reason VARCHAR(32) NOT NULL CHECK(reason = 'SCOPE_MISMATCH'), "
                        + "refused_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, "
                        + "acknowledged_at TIMESTAMP WITH TIME ZONE)",
                "CREATE INDEX IF NOT EXISTS maintenance_node_refusal_pending_idx "
                        + "ON maintenance_node_refusal (acknowledged_at, task_id)"
        ), c -> { }), new SchemaMigration(4, "maintenance node backup task parameters and results", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD COLUMN IF NOT EXISTS update_json VARCHAR(2048)",
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_update_shape "
                        + "CHECK ((operation_id = 'BACKUP_PLAN_UPDATE') = (update_json IS NOT NULL))",
                "CREATE TABLE IF NOT EXISTS maintenance_node_backup_result ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_run(task_id), "
                        + "outcome VARCHAR(16) NOT NULL, result_json VARCHAR(65536), reason VARCHAR(32), "
                        + "finished_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, "
                        + "acknowledged_at TIMESTAMP WITH TIME ZONE, "
                        + "CHECK ((outcome = 'SUCCEEDED' AND result_json IS NOT NULL AND reason IS NULL) "
                        + "OR (outcome = 'FAILED_SAFE' AND result_json IS NULL "
                        + "AND (reason IS NULL OR reason IN ('REVISION_CONFLICT','INVALID_ZONE'))) "
                        + "OR (outcome = 'UNKNOWN' AND result_json IS NULL AND reason IS NULL)))",
                "CREATE INDEX IF NOT EXISTS maintenance_node_backup_result_pending_idx "
                        + "ON maintenance_node_backup_result (acknowledged_at, task_id)"
        ), c -> { }), new SchemaMigration(5, "maintenance node dispatch offers and pre-start results", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_node_offer ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_run(task_id), "
                        + "authorized_at TIMESTAMP WITH TIME ZONE, failed_at TIMESTAMP WITH TIME ZONE, "
                        + "acknowledged_at TIMESTAMP WITH TIME ZONE, "
                        + "CHECK (acknowledged_at IS NULL OR failed_at IS NOT NULL))",
                "CREATE INDEX IF NOT EXISTS maintenance_node_offer_pending_idx "
                        + "ON maintenance_node_offer (acknowledged_at, failed_at, task_id)"
        ), c -> { }), new SchemaMigration(6, "maintenance node backup artifact deletion", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_parameter_shape "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE')) = (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_backup_result ADD CONSTRAINT IF NOT EXISTS maintenance_node_backup_result_shape "
                        + "CHECK ((outcome = 'SUCCEEDED' AND result_json IS NOT NULL AND reason IS NULL) "
                        + "OR (outcome = 'FAILED_SAFE' AND result_json IS NULL "
                        + "AND (reason IS NULL OR reason IN ('REVISION_CONFLICT','INVALID_ZONE','ARTIFACT_UNAVAILABLE','ARTIFACT_BUSY'))) "
                        + "OR (outcome = 'UNKNOWN' AND result_json IS NULL AND reason IS NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_update_shape",
                // V4 left this check unnamed. Find it by table and predicate so its generated name can vary.
                "EXECUTE IMMEDIATE 'ALTER TABLE maintenance_node_backup_result DROP CONSTRAINT IF EXISTS \"' "
                        + "|| COALESCE((SELECT REPLACE(tc.CONSTRAINT_NAME, '\"', '\"\"') "
                        + "FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc JOIN INFORMATION_SCHEMA.CHECK_CONSTRAINTS cc "
                        + "ON tc.CONSTRAINT_CATALOG=cc.CONSTRAINT_CATALOG AND tc.CONSTRAINT_SCHEMA=cc.CONSTRAINT_SCHEMA "
                        + "AND tc.CONSTRAINT_NAME=cc.CONSTRAINT_NAME "
                        + "WHERE tc.TABLE_SCHEMA=CURRENT_SCHEMA AND tc.TABLE_NAME='MAINTENANCE_NODE_BACKUP_RESULT' "
                        + "AND cc.CHECK_CLAUSE LIKE '%REVISION_CONFLICT%' AND cc.CHECK_CLAUSE LIKE '%INVALID_ZONE%' "
                        + "AND cc.CHECK_CLAUSE NOT LIKE '%ARTIFACT_UNAVAILABLE%'), 'UNUSED_LEGACY_RESULT_CHECK') || '\"'"
        ), c -> { }), new SchemaMigration(7, "maintenance node backup download parameters", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_download_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE','BACKUP_ARTIFACT_DOWNLOAD')) "
                        + "= (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_parameter_shape"
        ), c -> { }), new SchemaMigration(8, "durable node middleware results", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_node_middleware_result ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_run(task_id), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "acknowledged_at TIMESTAMP WITH TIME ZONE)",
                "CREATE INDEX IF NOT EXISTS maintenance_node_middleware_pending_idx "
                        + "ON maintenance_node_middleware_result (acknowledged_at,task_id)"
        ), c -> { }), new SchemaMigration(9, "durable node frontend results", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_source_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH')) = (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_download_parameters",
                "CREATE TABLE IF NOT EXISTS maintenance_node_frontend_result ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_run(task_id), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "acknowledged_at TIMESTAMP WITH TIME ZONE)",
                "CREATE INDEX IF NOT EXISTS maintenance_node_frontend_pending_idx "
                        + "ON maintenance_node_frontend_result (acknowledged_at,task_id)"
        ), c -> { }), new SchemaMigration(10, "durable node database upgrade results", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_upgrade_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE')) = (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_source_parameters",
                "CREATE TABLE IF NOT EXISTS maintenance_node_upgrade_result ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_run(task_id), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "acknowledged_at TIMESTAMP WITH TIME ZONE)",
                "CREATE INDEX IF NOT EXISTS maintenance_node_upgrade_pending_idx "
                        + "ON maintenance_node_upgrade_result (acknowledged_at,task_id)"
        ), c -> { }), new SchemaMigration(11, "durable node backend publication results", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_backend_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH',"
                        + "'INTERFACE_PUBLISH')) = (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_upgrade_parameters",
                "ALTER TABLE maintenance_node_run ADD COLUMN IF NOT EXISTS backend_stop_intent_at TIMESTAMP WITH TIME ZONE",
                "CREATE TABLE IF NOT EXISTS maintenance_node_backend_result ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_run(task_id), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "acknowledged_at TIMESTAMP WITH TIME ZONE)",
                "CREATE INDEX IF NOT EXISTS maintenance_node_backend_pending_idx "
                        + "ON maintenance_node_backend_result (acknowledged_at,task_id)"
        ), c -> { }), new SchemaMigration(12, "scoped node relation analysis parameters", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_relation_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH',"
                        + "'INTERFACE_PUBLISH','RELATIONS_ANALYSIS')) = (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_backend_parameters"
        ), c -> { }), new SchemaMigration(13, "durable node relation analysis results", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_node_relation_result ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_run(task_id), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "result_json VARCHAR(49152), acknowledged_at TIMESTAMP WITH TIME ZONE, "
                        + "CHECK ((outcome='SUCCEEDED' AND result_json IS NOT NULL "
                        + "AND result_json IS JSON OBJECT WITH UNIQUE KEYS) OR (outcome<>'SUCCEEDED' AND result_json IS NULL)))"
        ), c -> { }), new SchemaMigration(14, "scoped node object source parameters", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_object_source_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH',"
                        + "'INTERFACE_PUBLISH','RELATIONS_ANALYSIS','RELATIONS_SOURCE')) = (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_relation_parameters"
        ), c -> { }), new SchemaMigration(15, "previous node publication evidence", Arrays.asList(
                "ALTER TABLE maintenance_node_frontend_result ADD COLUMN IF NOT EXISTS previous_package VARCHAR(128)",
                "ALTER TABLE maintenance_node_backend_result ADD COLUMN IF NOT EXISTS previous_package VARCHAR(128)"
        ), c -> { }), new SchemaMigration(16, "durable node retained package deletion", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_previous_delete_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH',"
                        + "'INTERFACE_PUBLISH','RELATIONS_ANALYSIS','RELATIONS_SOURCE','FRONTEND_PREVIOUS_DELETE',"
                        + "'WAR_PREVIOUS_DELETE','INTERFACE_PREVIOUS_DELETE')) = (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_object_source_parameters",
                "CREATE TABLE IF NOT EXISTS maintenance_node_previous_delete_result ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_run(task_id), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "acknowledged_at TIMESTAMP WITH TIME ZONE)"
        ), c -> { }), new SchemaMigration(17, "durable node retained package rollback", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_previous_rollback_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH',"
                        + "'INTERFACE_PUBLISH','RELATIONS_ANALYSIS','RELATIONS_SOURCE','FRONTEND_PREVIOUS_DELETE',"
                        + "'WAR_PREVIOUS_DELETE','INTERFACE_PREVIOUS_DELETE','FRONTEND_PREVIOUS_ROLLBACK',"
                        + "'WAR_PREVIOUS_ROLLBACK','INTERFACE_PREVIOUS_ROLLBACK')) = (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_previous_delete_parameters",
                "CREATE TABLE IF NOT EXISTS maintenance_node_previous_rollback_result ("
                        + "task_id VARCHAR(36) PRIMARY KEY REFERENCES maintenance_node_run(task_id), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "previous_package VARCHAR(128), acknowledged_at TIMESTAMP WITH TIME ZONE)"
        ), c -> { }), new SchemaMigration(18, "scoped node one-time backup exports", Arrays.asList(
                "ALTER TABLE maintenance_node_acceptance ALTER COLUMN update_json SET DATA TYPE VARCHAR(8192)",
                "ALTER TABLE maintenance_node_acceptance ADD CONSTRAINT IF NOT EXISTS maintenance_node_export_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH',"
                        + "'INTERFACE_PUBLISH','RELATIONS_ANALYSIS','RELATIONS_SOURCE','FRONTEND_PREVIOUS_DELETE',"
                        + "'WAR_PREVIOUS_DELETE','INTERFACE_PREVIOUS_DELETE','FRONTEND_PREVIOUS_ROLLBACK',"
                        + "'WAR_PREVIOUS_ROLLBACK','INTERFACE_PREVIOUS_ROLLBACK','BACKUP_EXPORT_START',"
                        + "'BACKUP_EXPORT_STATUS')) = (update_json IS NOT NULL))",
                "ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT IF EXISTS maintenance_node_previous_rollback_parameters"
        ), c -> { }));
    }
}
