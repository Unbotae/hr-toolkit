package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupView;
import com.hrtoolkit.console.features.database.backup.JschDmBackupRuntime;
import com.hrtoolkit.console.features.database.backup.ScheduledBackupSpool;
import com.hrtoolkit.console.features.database.terminal.EmbeddedDatabaseTerminalRuntime;
import com.hrtoolkit.console.features.initialization.InitializationConnectionDiagnostics;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.Executor;

final class MaintenanceBackup implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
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
        return DatabaseBackupService.historyView(currentConfig(), work, Instant.now());
    }

    JsonNode scheduledHistory() throws IOException {
        Path plan = work.resolve("automatic-backup");
        return JSON.valueToTree(DatabaseBackupService.scheduledHistory(DatabaseServerBackupPlan.snapshot(plan), plan));
    }

    Path scheduledArtifact(String id, boolean log, String receiverName) throws IOException {
        Path plan = work.resolve("automatic-backup");
        DatabaseBackupService.ScheduledArtifact artifact = DatabaseBackupService.scheduledArtifact(DatabaseServerBackupPlan.snapshot(plan), plan, id, log);
        Path receiver = ScheduledBackupSpool.receivingDirectory(work, receiverName);
        Path copy = receiver.resolve(artifact.getPath().getFileName());
        try (InputStream in = Files.newInputStream(artifact.getPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS);
             java.io.OutputStream out = Files.newOutputStream(copy, java.nio.file.StandardOpenOption.CREATE_NEW)) {
            byte[] buffer = new byte[65536];
            int count; long total = 0;
            while ((count = in.read(buffer)) != -1) {
                if (!ScheduledBackupSpool.receiving(receiver)) throw new IOException("自动备份下载已取消");
                total += count;
                if (total > artifact.getSize()) throw new IOException("自动备份文件大小已变化");
                out.write(buffer, 0, count);
            }
            if (total != artifact.getSize()) throw new IOException("自动备份文件读取不完整");
        } catch (IOException failure) {
            ScheduledBackupSpool.discard(receiver);
            throw failure;
        }
        return copy;
    }

    Object apply(String method, String path, JsonNode body, String operator) throws IOException {
        if ("/backup/verify".equals(path)) return verify(body, operator);
        if ("/backup/schedule".equals(path)) return schedule(body, operator);
        if (service == null || !service.view().isRunning()) {
            ToolkitConfig current = currentConfig();
            ToolkitConfig.DatabaseBackup connection = current.getDatabaseBackup();
            String fingerprint = connection.getSshHostFingerprint();
            if (fingerprint == null && !trustedHostConfigured()) {
                throw new IllegalArgumentException("请先验证数据库服务器的 SSH 主机身份");
            }
            if (!DatabaseBackupService.historyView(current, work, Instant.now()).isAvailable()) {
                throw new IllegalArgumentException("请先验证当前达梦数据库连接及备份环境");
            }
            close();
            service = DatabaseBackupService.manualMaintenance(current, store, work,
                    fingerprint == null ? new JschDmBackupRuntime(knownHosts)
                            : JschDmBackupRuntime.pinned(fingerprint, connection.getSshHostKeyType()),
                    records, operations, Instant::now,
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

    JsonNode schedule(JsonNode body, String operator) throws IOException {
        ToolkitConfig config = currentConfig();
        ToolkitConfig.DatabaseBackup connection = config.getDatabaseBackup();
        DatabaseBackupView view = history();
        DatabaseBackupService.ScheduleInput change;
        try {
            if (body != null && !body.path("enabled").isBoolean()) {
                throw new IllegalArgumentException("自动备份计划状态无效");
            }
            change = body == null ? null : JSON.treeToValue(body, DatabaseBackupService.ScheduleInput.class);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("自动备份计划参数无效");
        }
        ToolkitConfig.Database currentDatabase = config.getInitialization().getDatabase();
        ToolkitConfig.BackupScheduleBinding binding = connection.getScheduleBinding();
        boolean changed = binding != null && !matchesScheduleBinding(binding, currentDatabase);
        boolean enabling = change != null && change.enabled;
        ToolkitConfig.Database database = changed ? databaseForSchedule(binding) : currentDatabase;
        String targetId = scheduleTargetId(connection, database);
        if (change != null && !targetId.equals(change.targetId)) {
            throw new IllegalArgumentException("备份计划目标已变化，请刷新后重新保存");
        }
        if (enabling && (!connection.isVerified() || database.getPort() < 1 || database.getPort() > 65535
                || database.getUsername() == null || database.getUsername().trim().isEmpty() || !view.isAvailable())) {
            throw new IllegalArgumentException("请先验证当前达梦数据库连接及备份环境");
        }
        if (enabling && changed) {
            throw new IllegalArgumentException("请先停用旧数据库的自动备份计划，再验证当前数据库的备份环境");
        }
        if (enabling && view.isRunning()) {
            throw new IllegalArgumentException("有备份任务正在执行或待核查");
        }
        JsonNode remote = DatabaseServerBackupPlan.local(work.resolve("automatic-backup"), store.path(), config, change);
        if (enabling && (binding == null || binding.stopped)) binding = rememberScheduleBinding(connection, database);
        if (change == null && binding == null && needsScheduleHandoff(remote)) binding = rememberScheduleBinding(connection, database);
        if (change != null && !change.enabled && binding != null && !binding.stopped) {
            binding.stopped = true;
            saveSettings(connection);
        }
        if (change != null) {
            try {
                DatabaseBackupService.recordSettings(records, Instant.now(), connection.getHost(), "保存自动备份设置",
                        "SUCCEEDED", change.enabled ? "自动备份已启用" : "自动备份已停用", operator);
            } catch (IllegalStateException failure) {
                org.slf4j.LoggerFactory.getLogger(MaintenanceBackup.class).warn("计划已保存，执行记录写入失败");
            }
        }
        ObjectNode result = JSON.valueToTree(view);
        ObjectNode settings = (ObjectNode) result.get("settings");
        JsonNode schedule = remote.path("schedule");
        for (String field : new String[]{"cycle", "weekday", "hour", "retentionCopies", "retentionDays", "fileVersion", "nextRunAt", "lastRunAt"}) {
            settings.set(field, "nextRunAt".equals(field) && !schedule.path("enabled").asBoolean() ? JSON.nullNode() : schedule.path(field));
        }
        settings.put("scheduleEnabled", schedule.path("enabled").asBoolean());
        settings.set("schedulePublicationId", schedule.path("publicationId"));
        settings.set("scheduleTimezone", schedule.path("timezone"));
        settings.put("scheduleBindingChanged", changed);
        settings.put("scheduleDatabase", database.getDatabase() + "/" + database.getUsername());
        settings.put("scheduleTargetId", targetId);
        ToolkitConfig.DatabaseBackup published = DatabaseServerBackupPlan.snapshot(work.resolve("automatic-backup")).getDatabaseBackup();
        settings.put("scheduleStopPending", !published.getSchedule().isEnabled()
                && published.getScheduleBinding()!=null && published.getScheduleBinding().stopped);
        settings.put("scheduleInstalled", remote.path("installed").asBoolean());
        settings.put("scheduleConsistent", remote.path("consistent").asBoolean());
        return result;
    }

    private static boolean matchesScheduleBinding(ToolkitConfig.BackupScheduleBinding binding, ToolkitConfig.Database database) {
        return binding.port == database.getPort() && Objects.equals(binding.host, database.getHost())
                && Objects.equals(binding.username, database.getUsername()) && Objects.equals(binding.database, database.getDatabase());
    }

    private static String scheduleTargetId(ToolkitConfig.DatabaseBackup connection, ToolkitConfig.Database database) {
        String identity = JSON.createArrayNode().add(connection.getHost()).add(connection.getSshPort())
                .add(connection.getUsername()).add(connection.getSshHostFingerprint())
                .add(connection.getDexpPath()).add(connection.getRemoteDirectory())
                .add(database.getHost()).add(database.getPort()).add(database.getDatabase()).add(database.getUsername()).toString();
        return UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private ToolkitConfig.BackupScheduleBinding rememberScheduleBinding(ToolkitConfig.DatabaseBackup connection,
                                                                         ToolkitConfig.Database database) throws IOException {
        ToolkitConfig.BackupScheduleBinding binding = new ToolkitConfig.BackupScheduleBinding();
        binding.host = database.getHost();
        binding.database = database.getDatabase();
        binding.username = database.getUsername();
        binding.port = database.getPort();
        connection.setScheduleBinding(binding);
        saveSettings(connection);
        return binding;
    }

    private static boolean needsScheduleHandoff(JsonNode plan) {
        return plan.path("schedule").path("enabled").asBoolean() || !plan.path("consistent").asBoolean();
    }

    private static ToolkitConfig.Database databaseForSchedule(ToolkitConfig.BackupScheduleBinding binding) {
        ToolkitConfig.Database database = new ToolkitConfig.Database();
        database.setHost(binding.host);
        database.setDatabase(binding.database);
        database.setUsername(binding.username);
        database.setPort(binding.port);
        return database;
    }

    private ToolkitConfig currentConfig() throws IOException {
        ToolkitConfig config = store.load();
        ToolkitConfig.DatabaseBackup connection = config.getDatabaseBackup();
        Path planFile = work.resolve("automatic-backup/plan.vault");
        if (connection.getScheduleBinding()!=null && Files.isRegularFile(planFile,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            ToolkitConfig.DatabaseBackup published = DatabaseServerBackupPlan.snapshot(planFile.getParent()).getDatabaseBackup();
            if (!published.getSchedule().isEnabled()) connection.getScheduleBinding().stopped=true;
        }
        String key = connection.getPrivateKeyPath();
        if (connection.isVerified() && (key == null || !Files.isRegularFile(Paths.get(key))
                || !Files.isReadable(Paths.get(key)))) connection.setVerified(false);
        return config;
    }

    private DatabaseBackupView verify(JsonNode body, String operator) throws IOException {
        if (history().isRunning()) throw new IllegalArgumentException("已有数据库备份任务正在执行或待核查");
        ToolkitConfig current = currentConfig();
        ToolkitConfig.Initialization initialization = current.getInitialization();
        if (!initialization.isDatabaseVerified()) throw new IllegalArgumentException("当前应用数据库尚未验证");
        String databaseType = initialization.getDatabaseType() + " " + initialization.getDatabase().getType();
        if (!databaseType.toLowerCase(java.util.Locale.ROOT).contains("dm")) {
            throw new IllegalArgumentException("数据库备份首版仅支持达梦数据库");
        }
        String value = text(body, "sshHostFingerprint");
        String fingerprint = value == null ? null : value.trim();
        String keyType = text(body, "sshHostKeyType");
        JschDmBackupRuntime runtime = JschDmBackupRuntime.pinned(fingerprint, keyType);
        String password = text(body, "password");
        String host = requiredText(body, "host", "SSH 地址不能为空");
        String username = requiredText(body, "username", "SSH 用户名不能为空");
        int port=number(body, "sshPort", "SSH 端口无效");
        com.hrtoolkit.console.features.database.backup.BackupSshHostProbe.checkPin(current.getDatabaseBackup(),host,port,fingerprint);
        String remote=absolutePath(body,"remoteDirectory","数据库服务器临时目录");
        String local=absolutePath(body,"localDirectory","应用服务器数据库备份保存路径");
        String home=text(body,"installationDirectory");
        DatabaseBackupService.VerificationInput input;
        if (home != null && !home.trim().isEmpty()) {
            input=new DatabaseBackupService.VerificationInput(host,port,username,password,
                    absolutePath(body,"installationDirectory","达梦安装目录"),remote,local);
        } else {
            String dexp = absolutePath(body, "dexpPath", "dexp 路径");
            String dimp = absolutePath(body, "dimpPath", "dimp 路径");
            if (!dexp.endsWith("/dexp") || !dimp.endsWith("/dimp")
                    || !dexp.substring(0,dexp.length()-4).equals(dimp.substring(0,dimp.length()-4)))
                throw new IllegalArgumentException("请选择同一达梦工具目录下的 dexp 和 dimp");
            input=new DatabaseBackupService.VerificationInput(host,port,username,password,dexp,dimp,remote,local);
        }
        ToolkitConfig.DatabaseBackup connection = new ToolkitConfig.DatabaseBackup();
        connection.setSchedule(current.getDatabaseBackup().getSchedule());
        connection.setSshHostFingerprint(fingerprint);
        connection.setSshHostKeyType(keyType);
        ToolkitConfig.DatabaseBackup prior = current.getDatabaseBackup();
        Path previousKey = managedKey(prior.getPrivateKeyPath());
        boolean sameSshTarget = Objects.equals(host, prior.getHost()) && input.getSshPort() == prior.getSshPort()
                && Objects.equals(username, prior.getUsername())
                && Objects.equals(fingerprint, prior.getSshHostFingerprint());
        ToolkitConfig.BackupScheduleBinding binding = prior.getScheduleBinding();
        if (binding != null && !binding.stopped && !sameSshTarget) {
            throw new IllegalArgumentException("请先停用原备份账号上的自动备份计划，再更换备份账号");
        }
        if (binding != null && (!binding.stopped
                || sameSshTarget && matchesScheduleBinding(binding, initialization.getDatabase()))) {
            connection.setScheduleBinding(binding);
        }
        boolean reuseKey = prior.isVerified() && previousKey != null && sameSshTarget;
        Path candidate = reuseKey ? previousKey : knownHosts.resolveSibling("database-backup-" + UUID.randomUUID() + ".vault");
        long began = System.nanoTime();
        try {
            DatabaseBackupService.verifyConnection(input, runtime, candidate, connection, Instant::now);
            if (System.nanoTime() - began >= java.util.concurrent.TimeUnit.SECONDS.toNanos(75)) {
                throw new java.net.SocketTimeoutException("SSH 验证超时");
            }
            saveSettings(connection);
        } catch (Exception failure) {
            if (!reuseKey) {
                try { deleteManagedKeyFiles(candidate); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            }
            throw InitializationConnectionDiagnostics.backup(failure, password, initialization.getDatabase().getPassword());
        }
        close();
        if (!reuseKey && previousKey != null) deletePriorKey(previousKey);
        try {
            DatabaseBackupService.recordSettings(records, Instant.now(), connection.getHost(),
                    "验证数据库备份环境", "SUCCEEDED", "SSH、dexp 和备份目录验证通过", operator);
        } catch (IllegalStateException failure) {
            org.slf4j.LoggerFactory.getLogger(MaintenanceBackup.class).warn("备份验证已保存，执行记录写入失败");
        }
        return history();
    }

    private void saveSettings(ToolkitConfig.DatabaseBackup connection) throws IOException {
        ToolkitConfig profile = store.load();
        profile.setDatabaseBackup(connection);
        store.save(profile);
    }

    private boolean trustedHostConfigured() {
        return Files.isRegularFile(knownHosts) && Files.isReadable(knownHosts);
    }

    private Path managedKey(String previous) {
        if (previous == null) return null;
        Path prior = Paths.get(previous);
        if (!knownHosts.getParent().equals(prior.getParent())
                || !prior.getFileName().toString().matches("database-backup-[a-f0-9-]{36}\\.vault")) return null;
        return prior;
    }

    private void deletePriorKey(Path prior) {
        try { deleteManagedKeyFiles(prior); }
        catch (IOException failure) {
            org.slf4j.LoggerFactory.getLogger(MaintenanceBackup.class).warn("数据库备份旧密钥文件清理失败");
        }
    }

    private static void deleteManagedKeyFiles(Path key) throws IOException {
        Files.deleteIfExists(key);
        Files.deleteIfExists(key.resolveSibling(key.getFileName()+".key"));
        Files.deleteIfExists(key.resolveSibling(key.getFileName()+".lock"));
    }

    private static String absolutePath(JsonNode body, String field, String label) {
        String value = text(body, field);
        if (value == null || !value.startsWith("/") || value.matches(".*[\\p{Cntrl}].*")
                || value.matches(".*(?:/\\.\\.?)(?:/.*|$)")) {
            throw new IllegalArgumentException(label + "应为绝对路径");
        }
        return value;
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static Integer port(JsonNode body) {
        String port = text(body, "databasePort");
        if (port == null) return null;
        return number(body, "databasePort", "数据库端口无效");
    }

    private static int number(JsonNode body, String field, String error) {
        try { return Integer.parseInt(text(body, field)); }
        catch (NumberFormatException failure) { throw new IllegalArgumentException(error); }
    }

    private static String requiredText(JsonNode body, String field, String error) {
        String value = text(body, field);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(error);
        return value.trim();
    }

    @Override
    public void close() {
        if (service != null) service.close();
        service = null;
    }
}
