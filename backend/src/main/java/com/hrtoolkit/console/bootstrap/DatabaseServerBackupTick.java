package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupView;
import com.hrtoolkit.console.features.database.backup.LocalDmBackupRuntime;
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
            throw new IllegalArgumentException("定时备份 plan.yml 应为当前账号的私有文件");
        }
        YamlConfigStore store = new YamlConfigStore(options.getConfigPath());
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(options.getWorkDir().resolve("records")));
        try (DatabaseBackupService backups = DatabaseBackupService.manualMaintenance(
                store.load(), store, options.getWorkDir(), new LocalDmBackupRuntime(options.getWorkDir()),
                records, Runnable::run, Instant::now, null)) {
            DatabaseBackupView result = backups.runDatabaseServerSchedule();
            if (result.isRunning()) System.err.println("数据库备份任务待核查");
        }
    }
}
