package com.hrtoolkit.console.platform.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Maintenance center store. The regular package retains its own schema ceiling. */
public final class MaintenanceDatabase {
    private MaintenanceDatabase() { }

    public static ToolkitDatabase open(Path directory) throws IOException, SQLException {
        return new ToolkitDatabase(directory, migrations());
    }

    /** Explicit operator recovery after backing up and inspecting an interrupted migration. */
    public static ToolkitDatabase recover(Path directory) throws IOException, SQLException {
        return new ToolkitDatabase(directory, migrations(), true);
    }

    static List<SchemaMigration> migrations() {
        List<SchemaMigration> migrations = new ArrayList<>(StoreSchema.migrations());
        migrations.add(new SchemaMigration(3, "maintenance task admission", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_targets ("
                        + "node_id VARCHAR(128) NOT NULL, settings_revision BIGINT NOT NULL, "
                        + "target_id VARCHAR(128) NOT NULL, operation_id VARCHAR(64) NOT NULL, resource_id VARCHAR(128) NOT NULL, "
                        + "PRIMARY KEY (node_id, settings_revision, target_id, operation_id), "
                        + "UNIQUE (node_id, settings_revision, target_id, operation_id, resource_id), "
                        + "FOREIGN KEY (node_id, settings_revision) REFERENCES node_settings(node_id, revision))",
                "CREATE TABLE IF NOT EXISTS maintenance_tasks ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES tasks(id), account_id VARCHAR(128) NOT NULL REFERENCES accounts(id), "
                        + "node_id VARCHAR(128) NOT NULL, settings_revision BIGINT NOT NULL, target_id VARCHAR(128) NOT NULL, "
                        + "operation_id VARCHAR(64) NOT NULL, resource_id VARCHAR(128) NOT NULL, "
                        + "request_key VARCHAR(128) NOT NULL, request_hash BINARY(32) NOT NULL, "
                        + "login_revision BIGINT NOT NULL CHECK(login_revision > 0), "
                        + "UNIQUE (account_id, node_id, request_key), UNIQUE (task_id, node_id, resource_id), "
                        + "FOREIGN KEY (node_id, settings_revision, target_id, operation_id, resource_id) "
                        + "REFERENCES maintenance_targets(node_id, settings_revision, target_id, operation_id, resource_id))",
                "CREATE TABLE IF NOT EXISTS maintenance_resource_locks ("
                        + "node_id VARCHAR(128) NOT NULL, resource_id VARCHAR(128) NOT NULL, task_id VARCHAR(128) NOT NULL UNIQUE, "
                        + "PRIMARY KEY (resource_id), FOREIGN KEY (task_id, node_id, resource_id) "
                        + "REFERENCES maintenance_tasks(task_id, node_id, resource_id))",
                "CREATE TABLE IF NOT EXISTS maintenance_task_outbox ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_tasks(task_id), "
                        + "queued_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(4, "maintenance execution target catalog", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_execution_revisions ("
                        + "node_id VARCHAR(128) NOT NULL REFERENCES nodes(id), revision BIGINT NOT NULL CHECK(revision > 0), "
                        + "PRIMARY KEY (node_id, revision))",
                "CREATE TABLE IF NOT EXISTS maintenance_execution_targets ("
                        + "node_id VARCHAR(128) NOT NULL, revision BIGINT NOT NULL, target_id VARCHAR(128) NOT NULL, "
                        + "operation_id VARCHAR(64) NOT NULL, resource_id VARCHAR(128) NOT NULL, "
                        + "PRIMARY KEY (node_id, revision, target_id, operation_id), "
                        + "UNIQUE (node_id, revision, target_id, operation_id, resource_id), "
                        + "FOREIGN KEY (node_id, revision) REFERENCES maintenance_execution_revisions(node_id, revision))",
                "CREATE TABLE IF NOT EXISTS maintenance_target_bindings ("
                        + "node_id VARCHAR(128) NOT NULL, settings_revision BIGINT NOT NULL, target_id VARCHAR(128) NOT NULL, "
                        + "operation_id VARCHAR(64) NOT NULL, resource_id VARCHAR(128) NOT NULL, "
                        + "executor_node_id VARCHAR(128) NOT NULL, executor_revision BIGINT NOT NULL, "
                        + "executor_target_id VARCHAR(128) NOT NULL, "
                        + "PRIMARY KEY (node_id, settings_revision, target_id, operation_id), "
                        + "FOREIGN KEY (node_id, settings_revision, target_id, operation_id, resource_id) "
                        + "REFERENCES maintenance_targets(node_id, settings_revision, target_id, operation_id, resource_id), "
                        + "FOREIGN KEY (executor_node_id, executor_revision, executor_target_id, operation_id, resource_id) "
                        + "REFERENCES maintenance_execution_targets(node_id, revision, target_id, operation_id, resource_id))",
                "CREATE TABLE IF NOT EXISTS maintenance_task_bindings ("
                        + "task_id VARCHAR(128) PRIMARY KEY, node_id VARCHAR(128) NOT NULL, "
                        + "resource_id VARCHAR(128) NOT NULL, operation_id VARCHAR(64) NOT NULL, "
                        + "executor_node_id VARCHAR(128) NOT NULL, executor_revision BIGINT NOT NULL, "
                        + "executor_target_id VARCHAR(128) NOT NULL, "
                        + "FOREIGN KEY (task_id, node_id, resource_id) "
                        + "REFERENCES maintenance_tasks(task_id, node_id, resource_id), "
                        + "FOREIGN KEY (executor_node_id, executor_revision, executor_target_id, operation_id, resource_id) "
                        + "REFERENCES maintenance_execution_targets(node_id, revision, target_id, operation_id, resource_id))"
        ), c -> { }));
        migrations.add(new SchemaMigration(5, "durable maintenance dispatch", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_task_dispatches ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_bindings(task_id), "
                        + "dispatch_id VARCHAR(36) NOT NULL UNIQUE, center_epoch VARCHAR(128) NOT NULL, "
                        + "dispatched_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(6, "durable maintenance result", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_task_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "outcome VARCHAR(40) NOT NULL, table_count INTEGER, "
                        + "recorded_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, "
                        + "CHECK ((outcome='SUCCEEDED' AND table_count IS NOT NULL AND table_count BETWEEN 0 AND 50000) OR "
                        + "(outcome IN ('FAILED_SAFE','UNKNOWN') AND table_count IS NULL)))"
        ), c -> { }));
        migrations.add(new SchemaMigration(7, "maintenance browser admission window", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_browser_admissions ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_tasks(task_id), "
                        + "window_id VARCHAR(36) NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(8, "maintenance execution scope fingerprint", Arrays.asList(
                "ALTER TABLE maintenance_execution_targets ADD COLUMN IF NOT EXISTS scope_fingerprint VARCHAR(64)",
                "ALTER TABLE maintenance_execution_targets ADD CONSTRAINT IF NOT EXISTS maintenance_execution_scope_fingerprint "
                        + "CHECK (scope_fingerprint IS NULL OR REGEXP_LIKE(scope_fingerprint,'^[0-9a-f]{64}$','c'))"
        ), c -> { }));
        migrations.add(new SchemaMigration(9, "maintenance result reason", Arrays.asList(
                "ALTER TABLE maintenance_task_results ADD COLUMN IF NOT EXISTS reason VARCHAR(32)",
                "ALTER TABLE maintenance_task_results ADD CONSTRAINT IF NOT EXISTS maintenance_result_reason "
                        + "CHECK (reason IS NULL OR (outcome='FAILED_SAFE' AND reason='SCOPE_MISMATCH'))"
        ), c -> { }));
        migrations.add(new SchemaMigration(10, "typed backup maintenance payloads", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD COLUMN IF NOT EXISTS update_json CLOB",
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_typed_operation "
                        + "UNIQUE (task_id, operation_id)",
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_backup_update "
                        + "CHECK ((operation_id='BACKUP_PLAN_UPDATE' AND update_json IS NOT NULL "
                        + "AND update_json IS JSON OBJECT WITH UNIQUE KEYS) "
                        + "OR (operation_id<>'BACKUP_PLAN_UPDATE' AND update_json IS NULL))",
                // Keep the original result checks and rows intact for the relation protocol.
                "CREATE TABLE IF NOT EXISTS maintenance_backup_task_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "operation_id VARCHAR(64) NOT NULL, outcome VARCHAR(40) NOT NULL, data_json CLOB, "
                        + "reason VARCHAR(32), recorded_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, "
                        + "FOREIGN KEY (task_id, operation_id) REFERENCES maintenance_tasks(task_id, operation_id), "
                        + "CONSTRAINT maintenance_backup_result_operation CHECK "
                        + "(operation_id IN ('BACKUP_PLAN_READ','BACKUP_PLAN_UPDATE','BACKUP_HISTORY')), "
                        + "CONSTRAINT maintenance_backup_result_data CHECK "
                        + "((outcome='SUCCEEDED' AND data_json IS NOT NULL AND data_json IS JSON OBJECT WITH UNIQUE KEYS) "
                        + "OR (outcome IN ('FAILED_SAFE','UNKNOWN') AND data_json IS NULL)), "
                        + "CONSTRAINT maintenance_backup_result_reason CHECK (reason IS NULL OR "
                        + "(outcome='FAILED_SAFE' AND (reason='SCOPE_MISMATCH' "
                        + "OR (operation_id='BACKUP_PLAN_UPDATE' AND reason IN ('REVISION_CONFLICT','INVALID_ZONE'))))))"
        ), c -> { }));
        migrations.add(new SchemaMigration(11, "durable maintenance dispatch offers", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_task_offers ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_bindings(task_id), "
                        + "dispatch_id VARCHAR(36) NOT NULL UNIQUE, center_epoch VARCHAR(36) NOT NULL, "
                        + "lease_id VARCHAR(36) NOT NULL, receiver_id VARCHAR(36) NOT NULL, "
                        + "expires_at TIMESTAMP WITH TIME ZONE NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(12, "typed backup artifact deletion", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_backup_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE') AND update_json IS NOT NULL "
                        + "AND update_json IS JSON OBJECT WITH UNIQUE KEYS) "
                        + "OR (operation_id NOT IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE') AND update_json IS NULL))",
                "ALTER TABLE maintenance_backup_task_results ADD CONSTRAINT IF NOT EXISTS maintenance_backup_result_operations "
                        + "CHECK (operation_id IN ('BACKUP_PLAN_READ','BACKUP_PLAN_UPDATE','BACKUP_HISTORY','BACKUP_ARTIFACT_DELETE'))",
                "ALTER TABLE maintenance_backup_task_results ADD CONSTRAINT IF NOT EXISTS maintenance_backup_result_reasons "
                        + "CHECK (reason IS NULL OR (outcome='FAILED_SAFE' AND (reason='SCOPE_MISMATCH' "
                        + "OR (operation_id='BACKUP_PLAN_UPDATE' AND reason IN ('REVISION_CONFLICT','INVALID_ZONE')) "
                        + "OR (operation_id='BACKUP_ARTIFACT_DELETE' AND reason IN ('ARTIFACT_UNAVAILABLE','ARTIFACT_BUSY')))))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_backup_update",
                "ALTER TABLE maintenance_backup_task_results DROP CONSTRAINT IF EXISTS maintenance_backup_result_operation",
                "ALTER TABLE maintenance_backup_task_results DROP CONSTRAINT IF EXISTS maintenance_backup_result_reason"
        ), c -> { }));
        migrations.add(new SchemaMigration(13, "audited backup result reconciliation", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_backup_reconciliations ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_backup_task_results(task_id), "
                        + "verified_outcome VARCHAR(16) NOT NULL CHECK(verified_outcome='SUCCEEDED'), "
                        + "evidence_json VARCHAR(4096) NOT NULL CHECK(evidence_json IS JSON OBJECT WITH UNIQUE KEYS), "
                        + "verified_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(14, "typed backup artifact download", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_download_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE','BACKUP_ARTIFACT_DOWNLOAD') "
                        + "AND update_json IS NOT NULL AND update_json IS JSON OBJECT WITH UNIQUE KEYS) "
                        + "OR (operation_id NOT IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE','BACKUP_ARTIFACT_DOWNLOAD') "
                        + "AND update_json IS NULL))",
                "ALTER TABLE maintenance_backup_task_results ADD CONSTRAINT IF NOT EXISTS maintenance_backup_result_download "
                        + "CHECK (operation_id IN ('BACKUP_PLAN_READ','BACKUP_PLAN_UPDATE','BACKUP_HISTORY',"
                        + "'BACKUP_ARTIFACT_DELETE','BACKUP_ARTIFACT_DOWNLOAD'))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_backup_parameters",
                "ALTER TABLE maintenance_backup_task_results DROP CONSTRAINT IF EXISTS maintenance_backup_result_operations"
        ), c -> { }));
        migrations.add(new SchemaMigration(15, "durable middleware result", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_middleware_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id IN "
                        + "('MIDDLEWARE_START','MIDDLEWARE_STOP','MIDDLEWARE_RESTART')), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "reason VARCHAR(32) CHECK(reason IS NULL OR (outcome='FAILED_SAFE' AND reason='SCOPE_MISMATCH')), "
                        + "recorded_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, "
                        + "FOREIGN KEY (task_id, operation_id) REFERENCES maintenance_tasks(task_id, operation_id))"
        ), c -> { }));
        migrations.add(new SchemaMigration(16, "audited middleware result reconciliation", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_middleware_reconciliations ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_middleware_results(task_id), "
                        + "inspection_reference VARCHAR(128) NOT NULL, "
                        + "reviewed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(17, "frontend publication package identity", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_source_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH') "
                        + "AND update_json IS NOT NULL AND update_json IS JSON OBJECT WITH UNIQUE KEYS) "
                        + "OR (operation_id NOT IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH') AND update_json IS NULL))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_download_parameters"
        ), c -> { }));
        migrations.add(new SchemaMigration(18, "durable frontend publication result", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_frontend_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id='FRONTEND_PUBLISH'), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "reason VARCHAR(32) CHECK(reason IS NULL OR (outcome='FAILED_SAFE' AND reason='SCOPE_MISMATCH')), "
                        + "recorded_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, "
                        + "FOREIGN KEY (task_id, operation_id) REFERENCES maintenance_tasks(task_id, operation_id))"
        ), c -> { }));
        migrations.add(new SchemaMigration(19, "audited frontend publication reconciliation", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_frontend_reconciliations ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_frontend_results(task_id), "
                        + "inspection_reference VARCHAR(128) NOT NULL, "
                        + "reviewed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(20, "durable database upgrade result", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_upgrade_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE') "
                        + "AND update_json IS NOT NULL AND update_json IS JSON OBJECT WITH UNIQUE KEYS) "
                        + "OR (operation_id NOT IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE') AND update_json IS NULL))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_source_parameters",
                "CREATE TABLE IF NOT EXISTS maintenance_database_upgrade_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id='DATABASE_UPGRADE'), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "reason VARCHAR(32) CHECK(reason IS NULL OR (outcome='FAILED_SAFE' AND reason='SCOPE_MISMATCH')), "
                        + "recorded_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, "
                        + "FOREIGN KEY (task_id, operation_id) REFERENCES maintenance_tasks(task_id, operation_id))"
        ), c -> { }));
        migrations.add(new SchemaMigration(21, "audited database upgrade reconciliation", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_database_upgrade_reconciliations ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_database_upgrade_results(task_id), "
                        + "inspection_reference VARCHAR(128) NOT NULL, "
                        + "reviewed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(22, "durable backend publication results", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_backend_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH','INTERFACE_PUBLISH') "
                        + "AND update_json IS NOT NULL AND update_json IS JSON OBJECT WITH UNIQUE KEYS) "
                        + "OR (operation_id NOT IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH','INTERFACE_PUBLISH') "
                        + "AND update_json IS NULL))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_upgrade_parameters",
                "CREATE TABLE IF NOT EXISTS maintenance_backend_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id IN ('WAR_PUBLISH','INTERFACE_PUBLISH')), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "reason VARCHAR(32) CHECK(reason IS NULL OR (outcome='FAILED_SAFE' AND reason='SCOPE_MISMATCH')), "
                        + "recorded_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, "
                        + "FOREIGN KEY (task_id, operation_id) REFERENCES maintenance_tasks(task_id, operation_id))",
                "CREATE TABLE IF NOT EXISTS maintenance_backend_reconciliations ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_backend_results(task_id), "
                        + "inspection_reference VARCHAR(128) NOT NULL, "
                        + "reviewed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(23, "scoped relation analysis parameters", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_relation_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH',"
                        + "'INTERFACE_PUBLISH','RELATIONS_ANALYSIS') AND update_json IS NOT NULL "
                        + "AND update_json IS JSON OBJECT WITH UNIQUE KEYS) OR (operation_id NOT IN "
                        + "('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE','BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH',"
                        + "'DATABASE_UPGRADE','WAR_PUBLISH','INTERFACE_PUBLISH','RELATIONS_ANALYSIS') AND update_json IS NULL))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_backend_parameters"
        ), c -> { }));
        migrations.add(new SchemaMigration(24, "durable relation analysis results", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_relation_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id='RELATIONS_ANALYSIS'), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "data_json VARCHAR(49152), reason VARCHAR(32), "
                        + "CHECK ((outcome='SUCCEEDED' AND data_json IS NOT NULL "
                        + "AND data_json IS JSON OBJECT WITH UNIQUE KEYS) OR (outcome<>'SUCCEEDED' AND data_json IS NULL)), "
                        + "CHECK (reason IS NULL OR (outcome='FAILED_SAFE' AND reason='SCOPE_MISMATCH')), "
                        + "FOREIGN KEY (task_id, operation_id) REFERENCES maintenance_tasks(task_id, operation_id))"
        ), c -> { }));
        migrations.add(new SchemaMigration(25, "scoped object source requests and receipts", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_object_source_parameters "
                        + "CHECK ((operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE',"
                        + "'BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH',"
                        + "'INTERFACE_PUBLISH','RELATIONS_ANALYSIS','RELATIONS_SOURCE') AND update_json IS NOT NULL "
                        + "AND update_json IS JSON OBJECT WITH UNIQUE KEYS) OR (operation_id NOT IN "
                        + "('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE','BACKUP_ARTIFACT_DOWNLOAD','FRONTEND_PUBLISH',"
                        + "'DATABASE_UPGRADE','WAR_PUBLISH','INTERFACE_PUBLISH','RELATIONS_ANALYSIS','RELATIONS_SOURCE') "
                        + "AND update_json IS NULL))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_relation_parameters",
                "CREATE TABLE IF NOT EXISTS maintenance_object_source_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id='RELATIONS_SOURCE'), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "data_json VARCHAR(49152), reason VARCHAR(32), "
                        + "CHECK ((outcome='SUCCEEDED' AND data_json IS NOT NULL "
                        + "AND data_json IS JSON OBJECT WITH UNIQUE KEYS) OR (outcome<>'SUCCEEDED' AND data_json IS NULL)), "
                        + "CHECK (reason IS NULL OR (outcome='FAILED_SAFE' AND reason='SCOPE_MISMATCH')), "
                        + "FOREIGN KEY (task_id, operation_id) REFERENCES maintenance_tasks(task_id, operation_id))"
        ), c -> { }));
        migrations.add(new SchemaMigration(26, "shared source package versions", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_package_versions ("
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id IN "
                        + "('FRONTEND_PUBLISH','WAR_PUBLISH','INTERFACE_PUBLISH')), "
                        + "sha256 VARCHAR(64) NOT NULL, display_name VARCHAR(255) NOT NULL, "
                        + "size_bytes BIGINT NOT NULL CHECK(size_bytes>0), "
                        + "uploaded_at TIMESTAMP WITH TIME ZONE, recorded_at TIMESTAMP WITH TIME ZONE NOT NULL, "
                        + "PRIMARY KEY(operation_id, sha256))",
                "CREATE INDEX IF NOT EXISTS maintenance_package_versions_recent "
                        + "ON maintenance_package_versions(operation_id, uploaded_at DESC NULLS LAST, recorded_at DESC, sha256)"
        ), MaintenanceDatabase::indexSubmittedPackages));
        migrations.add(new SchemaMigration(27, "previous publication evidence", Arrays.asList(
                "ALTER TABLE maintenance_frontend_results ADD COLUMN IF NOT EXISTS previous_package VARCHAR(128)",
                "ALTER TABLE maintenance_backend_results ADD COLUMN IF NOT EXISTS previous_package VARCHAR(128)"
        ), c -> { }));
        String parameterOperations = "('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE','BACKUP_ARTIFACT_DOWNLOAD',"
                + "'FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH','INTERFACE_PUBLISH','RELATIONS_ANALYSIS',"
                + "'RELATIONS_SOURCE','FRONTEND_PREVIOUS_DELETE','WAR_PREVIOUS_DELETE','INTERFACE_PREVIOUS_DELETE')";
        migrations.add(new SchemaMigration(28, "scoped retained package deletion admission", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_previous_delete_parameters "
                        + "CHECK ((operation_id IN " + parameterOperations + " AND update_json IS NOT NULL "
                        + "AND update_json IS JSON OBJECT WITH UNIQUE KEYS) OR (operation_id NOT IN "
                        + parameterOperations + " AND update_json IS NULL))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_object_source_parameters"
        ), c -> deriveRetainedPackageTargets(c, "_PREVIOUS_DELETE")));
        migrations.add(new SchemaMigration(29, "durable retained package deletion result", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_previous_delete_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id IN "
                        + "('FRONTEND_PREVIOUS_DELETE','WAR_PREVIOUS_DELETE','INTERFACE_PREVIOUS_DELETE')), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "reason VARCHAR(32) CHECK(reason IS NULL OR (outcome='FAILED_SAFE' AND reason='SCOPE_MISMATCH')), "
                        + "FOREIGN KEY (task_id,operation_id) REFERENCES maintenance_tasks(task_id,operation_id))"
        ), c -> { }));
        migrations.add(new SchemaMigration(30, "audited retained package deletion reconciliation", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_previous_delete_reconciliations ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_previous_delete_results(task_id), "
                        + "inspection_reference VARCHAR(128) NOT NULL, "
                        + "verified_outcome VARCHAR(16) NOT NULL CHECK(verified_outcome IN ('SUCCEEDED','FAILED_SAFE')), "
                        + "reviewed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> { }));
        String rollbackParameters = parameterOperations.substring(0, parameterOperations.length() - 1)
                + ",'FRONTEND_PREVIOUS_ROLLBACK','WAR_PREVIOUS_ROLLBACK','INTERFACE_PREVIOUS_ROLLBACK')";
        migrations.add(new SchemaMigration(31, "scoped retained package rollback admission", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_previous_rollback_parameters "
                        + "CHECK ((operation_id IN " + rollbackParameters + " AND update_json IS NOT NULL "
                        + "AND update_json IS JSON OBJECT WITH UNIQUE KEYS) OR (operation_id NOT IN "
                        + rollbackParameters + " AND update_json IS NULL))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_previous_delete_parameters"
        ), c -> deriveRetainedPackageTargets(c, "_PREVIOUS_ROLLBACK")));
        migrations.add(new SchemaMigration(32, "durable retained package rollback result", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_previous_rollback_results ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_task_dispatches(task_id), "
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id IN "
                        + "('FRONTEND_PREVIOUS_ROLLBACK','WAR_PREVIOUS_ROLLBACK','INTERFACE_PREVIOUS_ROLLBACK')), "
                        + "outcome VARCHAR(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','FAILED_SAFE','UNKNOWN')), "
                        + "reason VARCHAR(32) CHECK(reason IS NULL OR (outcome='FAILED_SAFE' AND reason='SCOPE_MISMATCH')), "
                        + "previous_package VARCHAR(128), "
                        + "FOREIGN KEY (task_id,operation_id) REFERENCES maintenance_tasks(task_id,operation_id))"
        ), c -> { }));
        migrations.add(new SchemaMigration(33, "audited retained package rollback reconciliation", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_previous_rollback_reconciliations ("
                        + "task_id VARCHAR(128) PRIMARY KEY REFERENCES maintenance_previous_rollback_results(task_id), "
                        + "inspection_reference VARCHAR(128) NOT NULL, "
                        + "verified_outcome VARCHAR(16) NOT NULL CHECK(verified_outcome IN ('SUCCEEDED','FAILED_SAFE')), "
                        + "reviewed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        ), c -> { }));
        migrations.add(new SchemaMigration(34, "ordered package publication batches", Arrays.asList(
                "CREATE TABLE IF NOT EXISTS maintenance_package_batches ("
                        + "id VARCHAR(36) PRIMARY KEY, account_id VARCHAR(128) NOT NULL REFERENCES accounts(id), "
                        + "operation_id VARCHAR(64) NOT NULL CHECK(operation_id IN "
                        + "('FRONTEND_PUBLISH','WAR_PUBLISH','INTERFACE_PUBLISH')), "
                        + "source_sha256 VARCHAR(64) NOT NULL, size_bytes BIGINT NOT NULL CHECK(size_bytes>0), "
                        + "plan_json CLOB NOT NULL, closed BOOLEAN DEFAULT FALSE NOT NULL, "
                        + "created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)",
                "CREATE TABLE IF NOT EXISTS maintenance_batch_steps ("
                        + "batch_id VARCHAR(36) NOT NULL REFERENCES maintenance_package_batches(id), "
                        + "step_index INTEGER NOT NULL CHECK(step_index>=0), entry_node_id VARCHAR(128) NOT NULL REFERENCES nodes(id), "
                        + "target_id VARCHAR(128) NOT NULL, settings_revision BIGINT NOT NULL CHECK(settings_revision>0), "
                        + "resource_id VARCHAR(128) NOT NULL, task_id VARCHAR(128) UNIQUE REFERENCES maintenance_tasks(task_id), "
                        + "PRIMARY KEY (batch_id,step_index), UNIQUE (batch_id,resource_id))"
        ), c -> { }));
        String exportParameters = rollbackParameters.substring(0, rollbackParameters.length() - 1)
                + ",'BACKUP_EXPORT_START','BACKUP_EXPORT_STATUS')";
        migrations.add(new SchemaMigration(35, "one-time backup export admission and receipts", Arrays.asList(
                "ALTER TABLE maintenance_tasks ADD CONSTRAINT IF NOT EXISTS maintenance_task_export_parameters "
                        + "CHECK ((operation_id IN " + exportParameters + " AND update_json IS NOT NULL "
                        + "AND update_json IS JSON OBJECT WITH UNIQUE KEYS) OR (operation_id NOT IN "
                        + exportParameters + " AND update_json IS NULL))",
                "ALTER TABLE maintenance_backup_task_results ADD CONSTRAINT IF NOT EXISTS maintenance_backup_result_exports "
                        + "CHECK (operation_id IN ('BACKUP_PLAN_READ','BACKUP_PLAN_UPDATE','BACKUP_HISTORY',"
                        + "'BACKUP_ARTIFACT_DELETE','BACKUP_ARTIFACT_DOWNLOAD','BACKUP_EXPORT_START','BACKUP_EXPORT_STATUS'))",
                "ALTER TABLE maintenance_tasks DROP CONSTRAINT IF EXISTS maintenance_task_previous_rollback_parameters",
                "ALTER TABLE maintenance_backup_task_results DROP CONSTRAINT IF EXISTS maintenance_backup_result_download"
        ), c -> { }));
        migrations.add(new SchemaMigration(36, "relation analysis target engine", Arrays.asList(
                "ALTER TABLE maintenance_execution_targets ADD COLUMN IF NOT EXISTS relation_engine VARCHAR(8)",
                "ALTER TABLE maintenance_execution_targets ADD CONSTRAINT IF NOT EXISTS maintenance_relation_engine "
                        + "CHECK (relation_engine IS NULL OR (operation_id='RELATIONS_ANALYSIS' AND relation_engine='MYSQL'))"
        ), c -> { }));
        return migrations;
    }

    private static void deriveRetainedPackageTargets(Connection c, String suffix) throws SQLException {
        String publications = "('FRONTEND_PUBLISH','WAR_PUBLISH','INTERFACE_PUBLISH')";
        String operation = "REPLACE(operation_id,'_PUBLISH','" + suffix + "')";
        try (java.sql.Statement s = c.createStatement()) {
            s.executeUpdate("MERGE INTO maintenance_execution_targets "
                    + "(node_id,revision,target_id,operation_id,resource_id,scope_fingerprint) "
                    + "KEY (node_id,revision,target_id,operation_id) SELECT node_id,revision,target_id,"
                    + operation + ",resource_id,scope_fingerprint FROM maintenance_execution_targets "
                    + "WHERE operation_id IN " + publications);
            s.executeUpdate("MERGE INTO maintenance_targets "
                    + "(node_id,settings_revision,target_id,operation_id,resource_id) "
                    + "KEY (node_id,settings_revision,target_id,operation_id) SELECT node_id,settings_revision,target_id,"
                    + operation + ",resource_id FROM maintenance_target_bindings WHERE operation_id IN " + publications);
            s.executeUpdate("MERGE INTO maintenance_target_bindings "
                    + "(node_id,settings_revision,target_id,operation_id,resource_id,executor_node_id,"
                    + "executor_revision,executor_target_id) KEY (node_id,settings_revision,target_id,operation_id) "
                    + "SELECT node_id,settings_revision,target_id," + operation + ",resource_id,executor_node_id,"
                    + "executor_revision,executor_target_id FROM maintenance_target_bindings "
                    + "WHERE operation_id IN " + publications);
        }
    }

    private static void indexSubmittedPackages(Connection connection) throws SQLException {
        String history = "SELECT m.operation_id,m.update_json,t.created_at FROM maintenance_tasks m "
                + "JOIN tasks t ON t.id=m.task_id "
                + "WHERE m.operation_id IN ('FRONTEND_PUBLISH','WAR_PUBLISH','INTERFACE_PUBLISH') "
                + "ORDER BY t.created_at,m.task_id";
        String insert = "INSERT INTO maintenance_package_versions "
                + "(operation_id,sha256,display_name,size_bytes,recorded_at) SELECT ?,?,?,?,? "
                + "WHERE NOT EXISTS (SELECT 1 FROM maintenance_package_versions WHERE operation_id=? AND sha256=?)";
        ObjectMapper mapper = new ObjectMapper();
        try (PreparedStatement query = connection.prepareStatement(history);
             PreparedStatement record = connection.prepareStatement(insert);
             ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                String operation = rows.getString(1);
                JsonNode source = mapper.readTree(rows.getString(2));
                String digest = source.path("sha256").asText();
                long size = source.path("sizeBytes").asLong();
                if (!digest.matches("[a-f0-9]{64}") || size < 1) continue;
                record.setString(1, operation);
                record.setString(2, digest);
                record.setString(3, digest);
                record.setLong(4, size);
                record.setObject(5, rows.getObject(3, java.time.OffsetDateTime.class));
                record.setString(6, operation);
                record.setString(7, digest);
                record.executeUpdate();
            }
        } catch (IOException failure) {
            throw new SQLException("Unable to index submitted package versions", failure);
        }
    }
}
