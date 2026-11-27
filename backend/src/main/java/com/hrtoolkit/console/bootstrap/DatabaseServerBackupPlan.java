package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.ByteArrayOutputStream;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

final class DatabaseServerBackupPlan {
    private static final ObjectMapper JSON = new ObjectMapper();

    private DatabaseServerBackupPlan() { }

    static void run(RuntimeOptions options, InputStream input, PrintStream output) throws IOException {
        Request request = readRequest(input);
        Path work = options.getWorkDir().toRealPath();
        Path config = options.getConfigPath();
        YamlConfigStore store = new YamlConfigStore(config);
        if ("history".equals(request.action)) {
            output.println(JSON.writeValueAsString(DatabaseBackupService.scheduledHistory(readCurrent(config, store), work)));
            return;
        }
        if ("artifact".equals(request.action)) {
            DatabaseBackupService.ScheduledArtifact artifact = DatabaseBackupService.scheduledArtifact(readCurrent(config, store),
                    work, request.id, request.log);
            Path file = artifact.getPath();
            try (java.nio.channels.FileChannel fileInput = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS)) {
                long size = fileInput.size();
                if (size != artifact.getSize()) throw new IOException("自动备份文件大小已变更");
                output.println(JSON.createObjectNode().put("name", file.getFileName().toString()).put("size", size));
                java.nio.ByteBuffer chunk = java.nio.ByteBuffer.allocate(64 * 1024);
                long remaining = size;
                while (remaining > 0) {
                    chunk.clear();
                    chunk.limit((int) Math.min(remaining, chunk.capacity()));
                    int read = fileInput.read(chunk);
                    if (read < 1) throw new IOException("自动备份文件读取中断");
                    output.write(chunk.array(), 0, read);
                    if (output.checkError()) throw new IOException("自动备份文件传输中断");
                    remaining -= read;
                }
            }
            return;
        }
        if (!"save".equals(request.action) && !"show".equals(request.action)) {
            throw new IllegalArgumentException("定时备份计划请求无效");
        }
        String marker = " # hr-toolkit-dm-backup:" + UUID.nameUUIDFromBytes(work.toString().getBytes(StandardCharsets.UTF_8));
        DatabaseBackupCron.Table cron = new DatabaseBackupCron.NativeTable(work);
        if ("show".equals(request.action)) {
            ToolkitConfig.BackupSchedule schedule = readCurrent(config, store).getDatabaseBackup().getSchedule();
            java.util.List<String> entries = DatabaseBackupCron.entries(cron.read(), marker);
            boolean installed = !entries.isEmpty()
                    && entries.equals(java.util.Collections.singletonList(cronEntry(work, marker, schedule)));
            printStatus(output, schedule, installed, schedule.isEnabled() ? installed : entries.isEmpty());
            return;
        }
        if (request.schedule == null) throw new IllegalArgumentException("定时备份计划缺失");
        if (request.schedule.publicationId != null && !request.schedule.publicationId.matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("计划发布编号无效");
        }
        try (RuntimeInstanceLock ignored = RuntimeInstanceLock.acquire(work)) {
            save(request, output, work, config, store, marker, cron);
        }
    }

    private static void save(Request request, PrintStream output, Path work, Path config, YamlConfigStore store,
                             String marker, DatabaseBackupCron.Table cron) throws IOException {
        if (request.schedule.enabled && Files.exists(work.resolve("database-backup/automatic-running.json"))) {
            throw new IllegalArgumentException("已有定时备份任务待核查");
        }
        Path cronLock = DatabaseBackupCron.accountHome().resolve(".hr-toolkit-backup-cron-publication");
        try {
            Files.createDirectory(cronLock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (FileAlreadyExistsException ignored) {
            // Sibling plans share this account's crontab publication lock.
        }
        DatabaseServerBackupTick.checkPrivateWorkDirectory(cronLock);
        try (RuntimeInstanceLock ignored = RuntimeInstanceLock.acquire(cronLock)) {
            ToolkitConfig current = readCurrent(config, store);
            ToolkitConfig.BackupSchedule previous = current.getDatabaseBackup().getSchedule();
            if (request.schedule.publicationId != null
                    && !Objects.equals(request.schedule.previousPublicationId, previous.getPublicationId())) {
                throw new IllegalArgumentException("数据库服务器上的计划已变更，请刷新后重新保存");
            }
            ToolkitConfig.BackupSchedule schedule = DatabaseBackupService.prepareSchedule(request.schedule, previous, Instant.now());
            if (schedule.isEnabled()) {
                schedule.setTimezone(ZoneId.systemDefault().getId());
                schedule.setLocale(publishingLocale());
                ToolkitConfig proposed = proposedConfig(request);
                if (sameSchedule(previous, schedule) && sameBinding(current, proposed)) schedule = previous;
                schedule.setPublicationId(request.schedule.publicationId);
                proposed.getDatabaseBackup().setSchedule(schedule);
                DatabaseBackupCron.manage(cron, marker, cronEntry(work, marker, schedule), () -> store.save(proposed));
            } else {
                // Persist the stop before removing its trigger. An interrupted removal leaves an inert trigger.
                schedule.setPublicationId(request.schedule.publicationId);
                schedule.setTimezone(previous.getTimezone());
                current.getDatabaseBackup().setSchedule(schedule);
                store.save(current);
                try { DatabaseBackupCron.manage(cron, marker, null, () -> { }); }
                catch (IOException failure) {
                    throw new IOException("备份计划已停止，系统定时条目需回读核查", failure);
                }
            }
            printStatus(output, schedule, schedule.isEnabled(), true);
        }
    }

    private static void printStatus(PrintStream output, ToolkitConfig.BackupSchedule schedule, boolean installed,
                                    boolean consistent) throws IOException {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("schedule", schedule);
        status.put("installed", installed);
        status.put("consistent", consistent);
        output.println(JSON.writeValueAsString(status));
    }

    private static ToolkitConfig readCurrent(Path config, YamlConfigStore store) throws IOException {
        if (!Files.exists(config, LinkOption.NOFOLLOW_LINKS)) return new ToolkitConfig();
        if (!Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(config).equals(PosixFilePermissions.fromString("rw-------"))) {
            throw new IllegalArgumentException("定时备份 plan.yml 应为当前账号的私有文件");
        }
        try { return store.load(); }
        catch (IOException invalid) { throw new IOException("定时备份 plan.yml 无法读取，请检查数据库服务器上的计划文件"); }
    }

    private static Request readRequest(InputStream input) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] bytes = new byte[4096];
        int read;
        while ((read = input.read(bytes)) >= 0) {
            if (data.size() + read > 32 * 1024) throw new IllegalArgumentException("定时备份计划内容过长");
            data.write(bytes, 0, read);
        }
        Request request;
        try { request = JSON.readValue(data.toByteArray(), Request.class); }
        catch (IOException invalid) { throw new IllegalArgumentException("定时备份计划格式错误"); }
        if (request == null) throw new IllegalArgumentException("定时备份计划缺失");
        return request;
    }

    private static ToolkitConfig proposedConfig(Request request) {
        ToolkitConfig.Database database = request.database;
        if (request.schedule == null || database == null || !valid(database.getHost())
                || !valid(database.getUsername()) || !valid(database.getPassword()) || database.getPort() < 1
                || database.getPort() > 65535) {
            throw new IllegalArgumentException("定时备份需使用已验证的数据库绑定");
        }
        Path tool = absolutePath(request.dexpPath);
        Path output = absolutePath(request.outputDirectory);
        if (!"dexp".equals(tool.getFileName().toString()) || !Files.isExecutable(tool)) {
            throw new IllegalArgumentException("无法执行已验证的达梦 dexp");
        }

        ToolkitConfig plan = new ToolkitConfig();
        plan.setInitializationState("READY");
        plan.getInitialization().setDatabaseType("DM");
        plan.getInitialization().setDatabaseVerified(true);
        plan.getInitialization().setDatabase(database);
        ToolkitConfig.DatabaseBackup backup = plan.getDatabaseBackup();
        backup.setVerified(true);
        backup.setDexpPath(tool.toString());
        backup.setLocalDirectory(output.toString());
        return plan;
    }

    private static boolean sameBinding(ToolkitConfig current, ToolkitConfig proposed) {
        ToolkitConfig.Database a = current.getInitialization().getDatabase();
        ToolkitConfig.Database b = proposed.getInitialization().getDatabase();
        ToolkitConfig.DatabaseBackup before = current.getDatabaseBackup();
        ToolkitConfig.DatabaseBackup after = proposed.getDatabaseBackup();
        return a.getPort() == b.getPort() && Objects.equals(a.getHost(), b.getHost())
                && Objects.equals(a.getUsername(), b.getUsername()) && Objects.equals(a.getDatabase(), b.getDatabase())
                && Objects.equals(before.getDexpPath(), after.getDexpPath())
                && Objects.equals(before.getLocalDirectory(), after.getLocalDirectory());
    }

    private static boolean sameSchedule(ToolkitConfig.BackupSchedule a, ToolkitConfig.BackupSchedule b) {
        return a.isEnabled() == b.isEnabled() && a.getHour() == b.getHour() && a.getWeekday() == b.getWeekday()
                && a.getRetentionCopies() == b.getRetentionCopies() && a.getRetentionDays() == b.getRetentionDays()
                && Objects.equals(a.getCycle(), b.getCycle()) && Objects.equals(a.getFileVersion(), b.getFileVersion())
                && Objects.equals(a.getTimezone(), b.getTimezone()) && Objects.equals(a.getLocale(), b.getLocale())
                && (!a.isEnabled() || a.getNextRunAt() != null);
    }

    private static Path absolutePath(String value) {
        if (!valid(value)) throw new IllegalArgumentException("定时备份路径无效");
        Path path = Paths.get(value);
        if (!path.isAbsolute() || path.getNameCount() == 0) throw new IllegalArgumentException("定时备份路径需为绝对路径");
        return path.normalize();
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

    static final class Request {
        public String action;
        public String id;
        public boolean log;
        public ToolkitConfig.Database database;
        public String dexpPath;
        public String outputDirectory;
        public DatabaseBackupService.ScheduleInput schedule;
    }
}
