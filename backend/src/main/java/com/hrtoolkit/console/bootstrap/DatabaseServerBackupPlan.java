package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;
import java.util.UUID;

final class DatabaseServerBackupPlan {
    private static final ObjectMapper JSON = new ObjectMapper();

    private DatabaseServerBackupPlan() { }

    static void run(RuntimeOptions options, InputStream input, PrintStream output) {
        throw new IllegalArgumentException("请在应用节点安装定时备份计划");
    }

    interface Entry { String line(ToolkitConfig.BackupSchedule schedule) throws IOException; }

    static com.fasterxml.jackson.databind.JsonNode local(Path work, Path nodeConfig, ToolkitConfig node,
                                                         DatabaseBackupService.ScheduleInput change) throws IOException {
        Path config = work.resolve("plan.vault");
        if (change == null && !Files.exists(config, LinkOption.NOFOLLOW_LINKS)) {
            return status(new ToolkitConfig.BackupSchedule(), false, true);
        }
        ensurePrivateDirectory(work);
        String marker = " # hr-toolkit-node-backup:" + UUID.nameUUIDFromBytes(work.toRealPath().toString().getBytes(StandardCharsets.UTF_8));
        DatabaseBackupCron.Table cron = new DatabaseBackupCron.NativeTable(work);
        Entry entry = schedule -> cronEntry(work, marker, schedule);
        if (change == null) {
            ToolkitConfig.BackupSchedule schedule = snapshot(work).getDatabaseBackup().getSchedule();
            java.util.List<String> lines = DatabaseBackupCron.entries(cron.read(), marker);
            boolean installed = !lines.isEmpty() && lines.equals(java.util.Collections.singletonList(entry.line(schedule)));
            return status(schedule, installed, schedule.isEnabled() ? installed : lines.isEmpty());
        }
        Path lock = DatabaseBackupCron.accountHome().resolve(".hr-toolkit-backup-cron-publication");
        ensurePrivateDirectory(lock);
        try (RuntimeInstanceLock account = RuntimeInstanceLock.acquire(lock)) {
            return publish(work, nodeConfig, node, change, cron, marker, entry);
        }
    }

    private static void ensurePrivateDirectory(Path directory) throws IOException {
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (FileAlreadyExistsException exists) {
            // Existing directories must meet the same constraints.
        }
        DatabaseServerBackupTick.checkPrivateWorkDirectory(directory);
    }

    static boolean stopOnDrift(Path nodeWork) throws IOException {
        Path work = nodeWork.resolve("automatic-backup");
        Path file = work.resolve("plan.vault");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        ToolkitConfig.DatabaseBackup prior = snapshot(work).getDatabaseBackup();
        if (!prior.getSchedule().isEnabled()) return prior.getScheduleBinding()!=null && prior.getScheduleBinding().stopped;
        String marker = " # hr-toolkit-node-backup:" + UUID.nameUUIDFromBytes(work.toRealPath().toString().getBytes(StandardCharsets.UTF_8));
        // A disabled vault makes every tick inert, including an already installed crontab entry.
        boolean stopped = disableGeneration(work, prior.getSchedule().getPublicationId());
        if (!stopped) return false;
        try {
            Path lock = DatabaseBackupCron.accountHome().resolve(".hr-toolkit-backup-cron-publication");
            ensurePrivateDirectory(lock);
            try (RuntimeInstanceLock account = RuntimeInstanceLock.acquire(lock)) {
                if (!snapshot(work).getDatabaseBackup().getSchedule().isEnabled())
                    DatabaseBackupCron.manage(new DatabaseBackupCron.NativeTable(work), marker, null, () -> {});
            }
        } catch (IOException | RuntimeException cleanup) {
            org.slf4j.LoggerFactory.getLogger(DatabaseServerBackupPlan.class).warn("旧计划已停，应用节点的 cron 条目需复查");
        }
        return true;
    }

    static boolean disableGeneration(Path work, String publication) throws IOException {
        YamlConfigStore store = new YamlConfigStore(work.resolve("plan.vault"));
        ToolkitConfig current = store.load();
        ToolkitConfig.BackupSchedule schedule = current.getDatabaseBackup().getSchedule();
        if (!schedule.isEnabled() || !Objects.equals(schedule.getPublicationId(),publication)) return false;
        schedule.setEnabled(false);
        // Leave progress untouched. A running export may finish but cannot re-enable this generation.
        ToolkitConfig.BackupScheduleBinding reason = new ToolkitConfig.BackupScheduleBinding();
        reason.stopped=true;
        current.getDatabaseBackup().setScheduleBinding(reason);
        store.save(current);
        return true;
    }

    static ToolkitConfig snapshot(Path work) throws IOException {
        Path file = work.resolve("plan.vault");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return new ToolkitConfig();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("计划配置文件无效");
        return new YamlConfigStore(file).load();
    }

    static com.fasterxml.jackson.databind.JsonNode publish(Path work, Path nodeConfig, ToolkitConfig node, DatabaseBackupService.ScheduleInput change,
                                                           DatabaseBackupCron.Table cron, String marker, Entry entry) throws IOException {
        com.hrtoolkit.console.features.database.backup.RemoteDatabaseBackupPlan.checkChange(change);
        Path file = work.resolve("plan.vault");
        YamlConfigStore store = new YamlConfigStore(file);
        ToolkitConfig current = Files.exists(file, LinkOption.NOFOLLOW_LINKS) ? store.load() : new ToolkitConfig();
        ToolkitConfig.BackupSchedule previous = current.getDatabaseBackup().getSchedule();
        if (!Objects.equals(change.previousPublicationId, previous.getPublicationId()))
            throw new IllegalArgumentException("应用节点的计划已变更，请刷新后再保存");
        if (change.enabled && Files.exists(work.resolve("database-backup/automatic-running.json")))
            throw new IllegalArgumentException("已有定时备份任务正在运行或待核查");
        ToolkitConfig.BackupSchedule schedule = DatabaseBackupService.prepareSchedule(change, previous, Instant.now());
        schedule.setPublicationId(change.publicationId);
        schedule.setSupersededPublicationId(previous.getPublicationId());
        schedule.setSchedulerNodeConfig(nodeConfig.toAbsolutePath().normalize().toString());
        if (change.enabled) {
            schedule.setTimezone(ZoneId.systemDefault().getId());
            schedule.setLocale(publishingLocale());
            current.getInitialization().setDatabase(node.getInitialization().getDatabase());
            current.getInitialization().setDatabaseVerified(node.getInitialization().isDatabaseVerified());
            current.getInitialization().setDatabaseType(node.getInitialization().getDatabaseType());
            current.getInitialization().setApplicationConfigPath(node.getInitialization().getApplicationConfigPath());
            current.setInitializationState(node.getInitializationState());
            current.setDatabaseBackup(JSON.convertValue(node.getDatabaseBackup(), ToolkitConfig.DatabaseBackup.class));
            current.getDatabaseBackup().setScheduleBinding(null);
            current.getDatabaseBackup().setSchedule(schedule);
            DatabaseBackupCron.manage(cron, marker, entry.line(schedule), () -> store.save(current));
        } else {
            current.getDatabaseBackup().setScheduleBinding(null);
            current.getDatabaseBackup().setSchedule(schedule);
            store.save(current);
            DatabaseBackupCron.manage(cron, marker, null, () -> {});
        }
        return status(schedule, change.enabled, true);
    }

    private static com.fasterxml.jackson.databind.JsonNode status(ToolkitConfig.BackupSchedule schedule, boolean installed, boolean consistent) {
        return JSON.createObjectNode().put("installed", installed).put("consistent", consistent).set("schedule", JSON.valueToTree(schedule));
    }

    private static boolean valid(String value) {
        return value != null && !value.trim().isEmpty() && value.chars().noneMatch(Character::isISOControl);
    }

    private static String cronEntry(Path work, String marker, ToolkitConfig.BackupSchedule schedule) throws IOException {
        Path javaBinary = Paths.get(System.getProperty("java.home"), "bin", "java").toRealPath();
        Path jar;
        try {
            jar = Paths.get(DatabaseServerBackupPlan.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        } catch (URISyntaxException invalid) {
            throw new IOException("无法识别定时备份运行包");
        }
        if (!Files.isRegularFile(jar)) throw new IOException("定时备份必须从发布包安装");
        Path env = Paths.get("/usr/bin/env");
        if (!Files.isExecutable(env)) env = Paths.get("/bin/env");
        if (!Files.isExecutable(env)) throw new IOException("无法使用系统 env 启动定时备份");
        String zone = schedule.getTimezone() == null ? ZoneId.systemDefault().getId() : schedule.getTimezone();
        String locale = schedule.getLocale() == null ? publishingLocale() : schedule.getLocale();
        String command = "* * * * * " + env + " " + cronArgument("LC_ALL=" + locale) + " "
                + cronArgument(javaBinary.toString()) + " -Dfile.encoding=UTF-8 "
                + cronArgument("-Duser.timezone=" + zone) + " -jar "
                + cronArgument(jar.toString()) + " --role=database-backup-tick " + cronArgument("--work-dir=" + work) + marker;
        // Cron text is represented losslessly as ISO-8859-1 while editing the existing table.
        java.nio.charset.Charset filesystem = java.nio.charset.Charset.forName(System.getProperty("sun.jnu.encoding", "UTF-8"));
        return new String(command.getBytes(filesystem), StandardCharsets.ISO_8859_1);
    }

    private static String publishingLocale() {
        String locale = System.getenv("LC_ALL");
        if (locale == null || locale.isEmpty()) locale = System.getenv("LC_CTYPE");
        if (locale == null || locale.isEmpty()) locale = System.getenv("LANG");
        return locale != null && locale.matches("[A-Za-z0-9_.@-]+") ? locale : "C";
    }

    private static String cronArgument(String value) {
        if (!valid(value)) throw new IllegalArgumentException("定时备份启动路径包含控制字符");
        return "'" + value.replace("'", "'\"'\"'").replace("%", "'\\%'") + "'";
    }

}
