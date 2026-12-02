package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupView;
import com.hrtoolkit.console.features.database.backup.JschDmBackupRuntime;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.features.initialization.ApplicationConfigDetector;
import com.hrtoolkit.console.features.initialization.ConfigurationDriftService;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;

final class DatabaseServerBackupTick {
    private DatabaseServerBackupTick() { }

    static void checkPrivateWorkDirectory(Path workDirectory) throws IOException {
        if (!Files.isDirectory(workDirectory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(workDirectory).equals(PosixFilePermissions.fromString("rwx------"))
                || Files.isSymbolicLink(workDirectory.resolve(".instance.lock"))) {
            throw new IllegalArgumentException("定时备份工作目录应为当前账号的私有目录");
        }
    }

    static void run(RuntimeOptions options) throws IOException {
        if (!Files.isRegularFile(options.getConfigPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(options.getConfigPath()).equals(PosixFilePermissions.fromString("rw-------"))) {
            throw new IllegalArgumentException("定时备份 plan.vault 应为当前账号的私有文件");
        }
        YamlConfigStore store = new YamlConfigStore(options.getConfigPath());
        ToolkitConfig config = store.load();
        if (!config.getDatabaseBackup().getSchedule().isEnabled()) return;
        Path nodeWork = options.getWorkDir().getParent();
        String location = config.getDatabaseBackup().getSchedule().getSchedulerNodeConfig();
        Path nodeConfig = location == null ? nodeWork.resolve("node.vault") : java.nio.file.Paths.get(location);
        if (!Files.isRegularFile(nodeConfig, LinkOption.NOFOLLOW_LINKS)) throw new IOException("节点配置数据库不可读取");
        ToolkitConfig node = new YamlConfigStore(nodeConfig).load();
        ToolkitConfig.Initialization live = node.getInitialization();
        if (!ConfigurationDriftService.sameSavedDatabase(config.getInitialization().getDatabase(), live.getDatabase())) {
            DatabaseServerBackupPlan.stopOnDrift(nodeWork);
            return;
        }
        if (!"READY".equals(node.getInitializationState()) || !live.isDatabaseVerified() || live.isRevalidationPending()) return;
        if (!live.getModules().isEmpty()) {
            for (String key : new String[]{"DATABASE","BACKUP"}) {
                ToolkitConfig.ModuleState state = live.getModules().get(key);
                if (state == null || !"PASSED".equals(state.getStatus())) return;
            }
        }
        String appConfig = live.getApplicationConfigPath();
        if (appConfig == null || appConfig.trim().isEmpty()) throw new IOException("缺少已验证的应用配置路径");
        if (!ConfigurationDriftService.sameDatabase(config.getInitialization().getDatabase(),
                new ApplicationConfigDetector().detect(java.nio.file.Paths.get(appConfig)))) {
            DatabaseServerBackupPlan.stopOnDrift(nodeWork);
            return;
        }
        ToolkitConfig.DatabaseBackup settings = config.getDatabaseBackup();
        String pin = settings.getSshHostFingerprint();
        JschDmBackupRuntime runtime = pin == null ? new JschDmBackupRuntime(nodeWork.resolve("database-backup/secrets/known_hosts"))
                : JschDmBackupRuntime.pinned(pin, settings.getSshHostKeyType());
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(options.getWorkDir().resolve("records")));
        try (DatabaseBackupService backups = DatabaseBackupService.manualMaintenance(
                config, store, options.getWorkDir(), runtime,
                records, Runnable::run, Instant::now, null)) {
            DatabaseBackupView result = backups.runApplicationNodeSchedule();
            if (result.isRunning()) System.err.println("数据库备份任务待核查");
        }
    }
}
