package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupView;
import com.hrtoolkit.console.features.database.backup.JschDmBackupRuntime;
import com.hrtoolkit.console.features.database.terminal.EmbeddedDatabaseTerminalRuntime;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.Executor;

final class MaintenanceBackup implements AutoCloseable {
    private static final String RECORDS = "/backup/records/";
    private final YamlConfigStore store;
    private final Path work;
    private final Path knownHosts;
    private final ExecutionRecordService records;
    private final Executor operations;
    private DatabaseBackupService service;

    MaintenanceBackup(YamlConfigStore store, Path work, ExecutionRecordService records, Executor operations) {
        this.store = store;
        this.work = work;
        this.knownHosts = work.resolve("database-backup/secrets/known_hosts");
        this.records = records;
        this.operations = operations;
    }

    DatabaseBackupView history() throws IOException {
        if (service != null) return service.view();
        ToolkitConfig current = store.load();
        if (!trustedHostConfigured()) current.getDatabaseBackup().setVerified(false);
        return DatabaseBackupService.historyView(current, work, Instant.now());
    }

    DatabaseBackupView apply(String method, String path, JsonNode body, String operator) throws IOException {
        if (!trustedHostConfigured()) throw new IllegalArgumentException("请先验证数据库服务器的 SSH 主机身份");
        if (service == null || !service.view().isRunning()) {
            close();
            service = DatabaseBackupService.manualMaintenance(store.load(), store, work,
                    new JschDmBackupRuntime(knownHosts), records, operations, Instant::now,
                    new EmbeddedDatabaseTerminalRuntime(work));
        }
        if ("/backup/schema".equals(path)) {
            return service.startSchemaBackup(new DatabaseBackupService.SchemaBackupInput(
                    text(body, "databaseHost"), port(body), text(body, "databaseUsername"), text(body, "databasePassword"),
                    text(body, "schema"), text(body, "fileName"), text(body, "localDirectory"),
                    text(body, "remoteDirectory"), text(body, "fileVersion")), operator);
        }
        if ("/backup/table".equals(path)) {
            return service.startTableBackup(text(body, "table"), text(body, "fileVersion"), operator);
        }
        if ("DELETE".equals(method)) {
            service.deleteBackup(path.substring(RECORDS.length()), operator);
            return service.view();
        }
        String id = path.substring(RECORDS.length(), path.length() - "/restore".length());
        return service.restoreTable(id, operator);
    }

    private boolean trustedHostConfigured() {
        return Files.isRegularFile(knownHosts) && Files.isReadable(knownHosts);
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static Integer port(JsonNode body) {
        String port = text(body, "databasePort");
        if (port == null) return null;
        try { return Integer.valueOf(port); }
        catch (NumberFormatException failure) { throw new IllegalArgumentException("数据库端口无效"); }
    }

    @Override
    public void close() {
        if (service != null) service.close();
        service = null;
    }
}
