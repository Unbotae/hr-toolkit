package com.hrtoolkit.console.platform.store;

import java.io.IOException;
import java.nio.file.Path;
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

    private static List<SchemaMigration> migrations() {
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
        return migrations;
    }
}
