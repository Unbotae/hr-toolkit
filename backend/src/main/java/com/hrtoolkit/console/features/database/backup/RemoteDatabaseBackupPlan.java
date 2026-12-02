package com.hrtoolkit.console.features.database.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpProgressMonitor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Calls the fixed database backup plan entry point for the verified database scope. */
public final class RemoteDatabaseBackupPlan {
    public static final int DOWNLOAD_TIMEOUT = 480_000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int SHORT_TIMEOUT = 10_000;
    private final JschDmBackupRuntime transport;

    public RemoteDatabaseBackupPlan(JschDmBackupRuntime transport) {
        this.transport = transport;
    }

    public JsonNode query(ToolkitConfig.DatabaseBackup connection, ToolkitConfig.Database database,
                          DatabaseBackupService.ScheduleInput change) throws IOException {
        return request(connection, database, change, false);
    }

    public JsonNode history(ToolkitConfig.DatabaseBackup connection, ToolkitConfig.Database database) throws IOException {
        return request(connection, database, null, true);
    }

    private JsonNode request(ToolkitConfig.DatabaseBackup connection, ToolkitConfig.Database database,
                             DatabaseBackupService.ScheduleInput change, boolean history) throws IOException {
        long began = System.nanoTime();
        if (change != null) checkChange(change);
        Session session = null;
        boolean submitted = false;
        try {
            session = transport.keySession(connection);
            session.setTimeout(20_000);
            String scope = scope(database);
            String directory = verifiedPlanDirectory(session, scope, null);
            String runner = directory + "/runner.jar";
            boolean exists = "present".equals(command(session, "if test -f " + shell(runner) + "; then printf present; fi"));
            if (!exists && change == null && !"present".equals(command(session,
                    "if test -e " + shell(directory + "/plan.yml") + "; then printf present; fi"))) {
                if (history) {
                    if ("present".equals(command(session, "if test -e " + shell(directory + "/database-backup/records.json")
                            + "; then printf present; fi"))) throw new IOException("数据库服务器上的计划运行包缺失");
                    return JSON.valueToTree(new DatabaseBackupService.ScheduledHistory(java.util.Collections.emptyList(), false, false));
                }
                ObjectNode missing = JSON.createObjectNode();
                missing.set("schedule", JSON.valueToTree(new ToolkitConfig.BackupSchedule()));
                return missing.put("installed", false).put("consistent", !hasCronEntry(session, directory));
            }
            if (!exists && change == null) throw new IOException("数据库服务器上的计划运行包缺失");
            if (change != null) ensureBundle(session, directory, runner, began);
            String entry = history ? readBundle(session, directory, began, () -> true) : runner;

            ObjectNode request = JSON.createObjectNode();
            request.put("action", history ? "history" : change == null ? "show" : "save");
            if (change != null) {
                request.set("schedule", JSON.valueToTree(change));
                if (change.enabled) {
                    request.set("database", JSON.valueToTree(database));
                    request.put("dexpPath", connection.getDexpPath());
                    String output = connection.getRemoteDirectory().replaceAll("/+$", "") + "/.hr-toolkit-automatic/" + scope;
                    request.put("outputDirectory", output);
                }
            }
            if (System.nanoTime() - began > TimeUnit.SECONDS.toNanos(70)) {
                throw new IOException("计划传输超时，请刷新后重试");
            }
            submitted = change != null;
            JschDmBackupRuntime.ExecResult result = JschDmBackupRuntime.execStdout(session, runnerCommand(directory, entry),
                    30_000, new ByteArrayInputStream(JSON.writeValueAsBytes(request)));
            if (result.exitCode != 0) throw new IOException("数据库服务器未返回计划确认");
            JsonNode status = JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(result.output.trim());
            if (history) {
                if (status == null || !status.path("records").isArray() || !status.path("limited").isBoolean()
                        || !status.path("activeMarker").isBoolean()) throw new IOException("数据库服务器自动备份记录回读无效");
            } else validateStatus(status, change);
            return status;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (submitted) throw new IOException("计划结果未确认，请刷新后核对数据库服务器上的计划");
            throw new IOException(history ? "无法读取数据库服务器上的自动备份记录" : "无法读取或准备数据库服务器定时备份计划");
        } finally {
            if (session != null) session.disconnect();
        }
    }

    public Path download(ToolkitConfig.DatabaseBackup connection, ToolkitConfig.Database database,
                         String id, boolean log, Path receiver) throws IOException {
        Session session = null;
        ChannelExec channel = null;
        boolean complete = false;
        long began = System.nanoTime();
        long deadline = began + TimeUnit.MILLISECONDS.toNanos(DOWNLOAD_TIMEOUT);
        BooleanSupplier receiving = () -> ScheduledBackupSpool.receiving(receiver);
        try {
            if (!receiving.getAsBoolean()) throw new IOException("自动备份接收已取消");
            session = transport.keySession(connection);
            session.setTimeout(20_000);
            String directory = verifiedPlanDirectory(session, scope(database), receiving);
            String entry = readBundle(session, directory, began, receiving);
            if (!receiving.getAsBoolean()) throw new IOException("自动备份接收已取消");
            ObjectNode request = JSON.createObjectNode().put("action", "artifact").put("id", id).put("log", log);
            channel = (ChannelExec) session.openChannel("exec");
            channel.setCommand(runnerCommand(directory, entry));
            channel.setInputStream(new ByteArrayInputStream(JSON.writeValueAsBytes(request)));
            try (InputStream input = channel.getInputStream()) {
                channel.connect(SHORT_TIMEOUT);
                ByteArrayOutputStream header = new ByteArrayOutputStream();
                for (int count = 0; count < 1024; count++) {
                    if (available(input, channel, deadline, receiver) == 0) throw new IOException("自动备份文件头缺失");
                    int next = input.read();
                    if (next == '\n') break;
                    if (next < 0 || count == 1023) throw new IOException("自动备份文件头无效");
                    header.write(next);
                }
                JsonNode metadata = JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(header.toByteArray());
                if (metadata == null || !metadata.path("size").canConvertToLong() || !metadata.path("size").isIntegralNumber()) {
                    throw new IOException("自动备份文件大小无效");
                }
                String name = metadata.path("name").asText();
                long length = metadata.path("size").asLong();
                if (!name.matches("[A-Za-z0-9_][A-Za-z0-9._-]{0,235}\\." + (log ? "log" : "dmp"))
                        || length < 0 || !log && length == 0) throw new IOException("自动备份文件信息无效");
                if (Files.getFileStore(receiver).getUsableSpace() < length) {
                    throw new IllegalArgumentException("节点空间不足，无法接收备份文件");
                }
                Path received = receiver.resolve(name);
                try (OutputStream output = Files.newOutputStream(received, java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (long remaining = length; remaining > 0;) {
                        int available = available(input, channel, deadline, receiver);
                        if (available == 0) throw new IOException("自动备份文件传输中断");
                        int count = input.read(buffer, 0, (int) Math.min(remaining, Math.min(available, buffer.length)));
                        if (count < 1) throw new IOException("自动备份文件传输中断");
                        output.write(buffer, 0, count);
                        remaining -= count;
                    }
                }
                if (available(input, channel, deadline, receiver) != 0 || channel.getExitStatus() != 0) {
                    throw new IOException("数据库服务器未确认备份文件传输完成");
                }
                complete = true;
                return received;
            }
        } catch (IllegalArgumentException failure) {
            throw failure;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IOException("数据库服务器备份文件不可用或传输中断，请刷新后重试");
        } finally {
            if (channel != null) channel.disconnect();
            if (session != null) session.disconnect();
            if (!complete) ScheduledBackupSpool.discard(receiver);
        }
    }

    private static int available(InputStream input, ChannelExec channel, long deadline, Path receiver) throws Exception {
        while (true) {
            if (!ScheduledBackupSpool.receiving(receiver)) throw new IOException("自动备份接收已取消");
            if (System.nanoTime() - deadline >= 0) throw new java.net.SocketTimeoutException("自动备份下载超时");
            int bytes = input.available();
            if (bytes > 0 || channel.isClosed()) return bytes;
            Thread.sleep(20L);
        }
    }

    private static String verifiedPlanDirectory(Session session, String scope, BooleanSupplier receiving) throws Exception {
        String home = command(session, "account_home=$(getent passwd \"$(id -u)\" | cut -d: -f6); "
                + "test -n \"$account_home\" && cd -P \"$account_home\" && pwd -P", receiving);
        if (!home.startsWith("/") || home.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("数据库服务器备份账号目录无效");
        }
        String parent = home + "/.hr-toolkit-dm-schedules";
        String directory = parent + "/" + scope;
        command(session, "test ! -L " + shell(parent) + " && test ! -L " + shell(directory)
                + " && test ! -L " + shell(directory + "/runner.jar"), receiving);
        return directory;
    }

    private static String runnerCommand(String directory, String bundle) {
        return "command -v java >/dev/null && exec java -Dfile.encoding=UTF-8 -jar " + shell(bundle)
                + " --role=database-backup-plan " + shell("--work-dir=" + directory);
    }

    public static void checkChange(DatabaseBackupService.ScheduleInput change) {
        if (change.publicationId == null || !change.publicationId.matches("[0-9a-f]{32}")
                || change.previousPublicationId != null && !change.previousPublicationId.matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("计划发布编号无效，请刷新后重新保存");
        }
        DatabaseBackupService.prepareSchedule(change, new ToolkitConfig.BackupSchedule(), Instant.now());
    }

    private static boolean hasCronEntry(Session session, String directory) throws Exception {
        String marker = " # hr-toolkit-dm-backup:" + UUID.nameUUIDFromBytes(directory.getBytes(StandardCharsets.UTF_8));
        String check = "table=$(LC_ALL=C crontab -l 2>&1) || case \"$table\" in 'no crontab for '*) exit 0;; *) exit 1;; esac; "
                + "if printf '%s\\n' \"$table\" | awk -v marker=" + shell(marker)
                + " '$0 !~ /^[[:space:]]*#/ && substr($0, length($0)-length(marker)+1) == marker { found=1 } END { exit !found }'; "
                + "then printf present; fi";
        return "present".equals(command(session, check));
    }

    private static void validateStatus(JsonNode status, DatabaseBackupService.ScheduleInput change) throws IOException {
        JsonNode schedule = status == null ? null : status.path("schedule");
        if (schedule == null || !schedule.isObject() || !status.path("installed").isBoolean()
                || !status.path("consistent").isBoolean() || !schedule.path("enabled").isBoolean()
                || !schedule.path("cycle").isTextual() || !schedule.path("hour").isIntegralNumber()
                || !schedule.path("weekday").isIntegralNumber() || !schedule.path("retentionCopies").isIntegralNumber()
                || !schedule.path("retentionDays").isIntegralNumber()
                || !(schedule.path("fileVersion").isTextual() || schedule.path("fileVersion").isNull())
                || !timestamp(schedule.path("nextRunAt")) || !timestamp(schedule.path("lastRunAt"))
                || !(schedule.path("publicationId").isNull() || schedule.path("publicationId").asText().matches("[0-9a-f]{32}"))) {
            throw new IOException("数据库服务器计划回读无效");
        }
        if (change == null) return;
        JsonNode expected = JSON.valueToTree(DatabaseBackupService.prepareSchedule(
                change, new ToolkitConfig.BackupSchedule(), Instant.now()));
        if (!status.path("consistent").asBoolean() || status.path("installed").asBoolean() != change.enabled
                || !change.publicationId.equals(schedule.path("publicationId").asText())) {
            throw new IOException("数据库服务器定时条目回读不一致");
        }
        for (String field : new String[]{"enabled", "cycle", "hour", "weekday", "retentionCopies", "retentionDays", "fileVersion"}) {
            if (!schedule.path(field).equals(expected.path(field))) throw new IOException("数据库服务器计划回读不一致");
        }
    }

    private static boolean timestamp(JsonNode value) {
        if (value.isNull()) return true;
        if (!value.isTextual()) return false;
        try {
            Instant.parse(value.asText());
            return true;
        } catch (java.time.format.DateTimeParseException invalid) {
            return false;
        }
    }

    private static String scope(ToolkitConfig.Database database) {
        return "port-" + database.getPort() + "-" + UUID.nameUUIDFromBytes(
                database.getUsername().trim().toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    private static Path runtimeBundle() throws Exception {
        Path bundle = Paths.get(RemoteDatabaseBackupPlan.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (!Files.isRegularFile(bundle)) throw new IOException("数据库备份计划需要正式运行包");
        return bundle;
    }

    private static void ensureBundle(Session session, String directory, String runner, long began) throws Exception {
        Path bundle = runtimeBundle();
        String sha = sha256(bundle);
        String parent = directory.substring(0, directory.lastIndexOf('/'));
        command(session, "set -e; umask 077; mkdir -p " + shell(directory) + "; chmod 700 " + shell(parent)
                + " " + shell(directory) + "; command -v java >/dev/null; command -v sha256sum >/dev/null");
        if (sha.equals(installedDigest(session, runner, null))) return;
        String candidate = directory + "/.runner-" + UUID.randomUUID() + ".part";
        try {
            ChannelSftp upload = (ChannelSftp) session.openChannel("sftp");
            try (InputStream input = Files.newInputStream(bundle)) {
                upload.connect(SHORT_TIMEOUT);
                upload.put(input, candidate, new SftpProgressMonitor() {
                    @Override public void init(int direction, String source, String destination, long max) { }
                    @Override public boolean count(long bytes) {
                        return System.nanoTime() - began < TimeUnit.SECONDS.toNanos(60);
                    }
                    @Override public void end() { }
                }, ChannelSftp.OVERWRITE);
            } finally {
                upload.disconnect();
            }
            command(session, promoteBundle(candidate, runner, sha));
        } finally {
            try { command(session, "rm -f " + shell(candidate)); }
            catch (Exception ignored) { }
        }
    }

    private static String readBundle(Session session, String directory, long began, BooleanSupplier receiving) throws Exception {
        String runner = directory + "/runner.jar";
        String installed = installedDigest(session, runner, receiving);
        if (!installed.matches("[a-f0-9]{64}")) throw new IOException("数据库服务器上的计划运行包缺失");
        Path bundle = runtimeBundle();
        String sha = sha256(bundle);

        // A reader is pinned to this release even while another request publishes a new cron runner.
        String parent = directory.substring(0, directory.lastIndexOf('/'));
        String readers = parent + "/.readers";
        String reader = readers + "/reader-" + sha + ".jar";
        if (!receiving.getAsBoolean()) throw new IOException("自动备份接收已取消");
        command(session, "set -e; umask 077; " + requirePrivateDirectory(parent) + "; test ! -L " + shell(readers)
                + "; mkdir -p " + shell(readers) + "; " + requirePrivateDirectory(readers)
                // Uploads expire in one minute. Sweep only this reader's abandoned staging files.
                + "; find " + shell(readers) + " -maxdepth 1 -type f -name '.reader-????????-????-????-????-????????????.part'"
                + " -mmin +10 -exec rm -f -- {} +", receiving);
        if (sha.equals(installedDigest(session, reader, receiving))) return reader;
        String candidate = readers + "/.reader-" + UUID.randomUUID() + ".part";
        String stage = "set -e; umask 077; trap " + shell("rm -f -- " + shell(candidate))
                + " EXIT; trap 'exit 1' HUP INT TERM; ";
        String promote = promoteBundle(candidate, reader, sha);
        try {
            if (!receiving.getAsBoolean()) throw new IOException("自动备份接收已取消");
            if (sha.equals(installed)) {
                JschDmBackupRuntime.ExecResult copied = JschDmBackupRuntime.execStdout(session,
                        stage + "test ! -L " + shell(runner) + "; cp " + shell(runner) + " " + shell(candidate) + "; " + promote,
                        SHORT_TIMEOUT, null, receiving);
                if (copied.exitCode == 0) return reader;
            }
            try (InputStream input = Files.newInputStream(bundle)) {
                long remaining = 60_000 - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
                if (remaining <= 0 || !receiving.getAsBoolean()) throw new IOException("自动备份读取程序传输已取消或超时");
                JschDmBackupRuntime.ExecResult uploaded = JschDmBackupRuntime.execStdout(session,
                        stage + "cat > " + shell(candidate) + "; " + promote, (int) remaining, input, receiving);
                if (uploaded.exitCode != 0) throw new IOException("数据库服务器未确认自动备份读取程序已就绪");
            }
        } catch (Exception failure) {
            try { command(session, "rm -f -- " + shell(candidate)); }
            catch (Exception ignored) { }
            throw failure;
        }
        return reader;
    }

    private static String requirePrivateDirectory(String directory) {
        return "test ! -L " + shell(directory) + "; test -d " + shell(directory)
                + "; test \"$(stat -c %u:%a " + shell(directory) + ")\" = \"$(id -u):700\"";
    }

    private static String installedDigest(Session session, String path, BooleanSupplier receiving) throws Exception {
        return command(session, "set -e; test ! -L " + shell(path) + "; if test -e " + shell(path)
                + "; then test -f " + shell(path) + "; " + digestCommand(path) + "; fi", receiving);
    }

    private static String promoteBundle(String candidate, String destination, String sha) {
        return "set -e; chmod 600 " + shell(candidate) + "; test \"$(" + digestCommand(candidate) + ")\" = "
                + shell(sha) + "; test ! -L " + shell(destination) + "; test ! -d " + shell(destination)
                + "; mv -f " + shell(candidate) + " " + shell(destination);
    }

    private static String digestCommand(String path) {
        return "sha256sum " + shell(path) + " | cut -c 1-64";
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = Files.newInputStream(path)) {
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        StringBuilder text = new StringBuilder(64);
        for (byte value : digest.digest()) text.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return text.toString();
    }

    private static String command(Session session, String command) throws Exception {
        return command(session, command, null);
    }

    private static String command(Session session, String command, BooleanSupplier receiving) throws Exception {
        if (receiving != null && !receiving.getAsBoolean()) throw new IOException("自动备份接收已取消");
        JschDmBackupRuntime.ExecResult result = JschDmBackupRuntime.execStdout(session, command, SHORT_TIMEOUT, null, receiving);
        if (result.exitCode != 0) throw new IOException("数据库服务器拒绝定时计划文件操作");
        return result.output.trim();
    }

    private static String shell(String value) { return DmBackupCommandBuilder.shell(value); }
}
