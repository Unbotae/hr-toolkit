package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.LocalDatabaseLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class IndependentBackupRunner {
    enum Outcome { ARTIFACT_UNVERIFIED, FAILED, BUSY, RECOVERY_REQUIRED, NOT_DUE }

    private enum NativeExit {
        EXITED, TIMEOUT, INTERRUPTED, STDIN_CLOSE_FAILED, UNCONFIRMED, INTERRUPTED_UNCONFIRMED
    }

    @FunctionalInterface
    interface Launcher {
        Process start(ProcessBuilder builder) throws IOException;
    }

    @FunctionalInterface
    interface Permit {
        boolean claim() throws IOException;
    }

    @FunctionalInterface
    interface Retention {
        Integer copies() throws IOException;
    }

    private static final String NATIVE_CONFIG = "dexp.conf";
    private static final String NATIVE_PARAMETERS = "dexp.par";
    private static final String MYSQL_CONFIG = "mysqldump.cnf";
    private static final String NATIVE_LOG = "dexp.log";
    private static final String PROCESS_LOG = "process.log";
    private static final String ARTIFACT = "backup.dmp";
    private static final int STOP_WAIT_SECONDS = 5;
    private final Clock clock;
    private final Launcher launcher;

    IndependentBackupRunner(Clock clock, Launcher launcher) {
        this.clock = clock;
        this.launcher = launcher;
    }

    Outcome run(IndependentBackupPlan plan, LocalDatabaseLock registry, Permit permit, Retention retention, ObjectNode dmOptions) throws IOException {
        return run(plan, registry, permit, retention, dmOptions, UUID.randomUUID(), null);
    }

    Outcome runRequested(IndependentBackupPlan plan, LocalDatabaseLock registry, Permit permit, UUID requestId,
                         String requestDigest) throws IOException {
        if (!plan.managedOneTime || requestId == null || requestDigest == null || !requestDigest.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Expected an identified one-time export");
        }
        return run(plan, registry, permit, () -> null, null, requestId, requestDigest);
    }

    private Outcome run(IndependentBackupPlan plan, LocalDatabaseLock registry, Permit permit, Retention retention,
                        ObjectNode dmOptions, UUID attemptId, String requestDigest) throws IOException {
        Optional<LocalDatabaseLock.Lease> acquired = registry.tryAcquire(plan.engine, plan.port, plan.schema);
        if (!acquired.isPresent()) return Outcome.BUSY;
        try (LocalDatabaseLock.Lease lease = acquired.get()) {
            Path oldPending = plan.backupRoot.resolve("locks").resolve(plan.targetName() + ".pending.json");
            if (lease.hasPending() || !Files.notExists(oldPending, LinkOption.NOFOLLOW_LINKS)) {
                return Outcome.RECOVERY_REQUIRED;
            }
            return runLocked(plan, lease.pendingMarker(), permit, retention, dmOptions, attemptId.toString(), requestDigest);
        }
    }

    Outcome runLocked(IndependentBackupPlan plan, Path pending, Permit permit) throws IOException {
        return runLocked(plan, pending, permit, () -> plan.retentionCopies, null, UUID.randomUUID().toString(), null);
    }

    private Outcome runLocked(IndependentBackupPlan plan, Path pending, Permit permit, Retention retention,
                              ObjectNode dmOptions, String attemptId, String requestDigest) throws IOException {
        UserPrincipal owner = BackupFiles.requireDirectory(plan.backupRoot, null);
        BackupFiles.requireEffectiveOwner(plan.backupRoot);
        BackupFiles.requireEffectiveOwner(pending.getParent());
        requireExecutable(plan.executable);
        JsonNode credential = IndependentBackupPlan.object(
                BackupFiles.readPrivateFile(plan.credential, owner), plan.mysql()
                        ? Arrays.asList("username", "password") : Arrays.asList("username", "password", "encryptionPassword"));
        String username = IndependentBackupPlan.text(credential, "username");
        String password = IndependentBackupPlan.text(credential, "password");
        String config = plan.mysql() ? mysqlConnectionConfig(username, password, plan.port)
                : connectionConfig(username, password, plan.port);

        String parameters = dmPrivateParameters(plan, credential);

        Path tasks = BackupFiles.ensureDirectory(plan.backupRoot.resolve("tasks"), owner);
        Path task = BackupFiles.ensureDirectory(tasks.resolve(plan.taskId), owner);
        bindTaskToTarget(task, owner, plan.publicationTarget());
        Path unverified = BackupFiles.ensureDirectory(task.resolve("unverified"), owner);
        Path failed = BackupFiles.ensureDirectory(task.resolve("failed"), owner);
        Path attempt = task.resolve(".attempt-" + attemptId);
        if (requestDigest != null) {
            if (!Files.notExists(attempt, LinkOption.NOFOLLOW_LINKS)) return Outcome.RECOVERY_REQUIRED;
            Outcome recorded = BackupCatalogue.requestedOutcome(plan, owner, attemptId, unverified, failed, requestDigest);
            if (recorded != null) return recorded;
        }
        ObjectNode options = dmOptions == null ? plan.dmDefaults() : dmOptions;
        List<String> command = plan.mysql() ? mysqlCommand(plan, attempt) : dmCommand(plan, attempt, options);
        BackupFiles.ensureDirectory(attempt, owner);
        BackupFiles.createPrivateFile(attempt.resolve(PROCESS_LOG), new byte[0]);
        BackupFiles.syncDirectory(attempt);

        ObjectNode status = IndependentBackupPlan.JSON.createObjectNode();
        status.put("version", 1);
        status.put("taskId", plan.taskId);
        status.put("attemptId", attemptId);
        status.put("schema", plan.schema);
        status.put("port", plan.port);
        if (plan.mysql()) status.put("databaseType", plan.engine.name());
        status.put("maxRuntimeSeconds", plan.maxRuntimeSeconds);
        if (!plan.mysql()) {
            if (options.has("fileVersion")) status.set("fileVersion", options.get("fileVersion"));
            if (options.path("compress").asBoolean()) status.put("compress", true);
            if (options.has("compressionLevel")) status.set("compressionLevel", options.get("compressionLevel"));
            if (options.path("lowLoad").asBoolean()) status.put("lowLoad", true);
        }
        if (plan.partial()) status.put("partial", true);
        if (plan.managedOneTime) status.put("oneTimeExport", true);
        if (requestDigest != null) status.put("requestSha256", requestDigest);
        if (plan.filterCondition != null) status.put("filtered", true);
        if (plan.encryptionAlgorithm != null) status.put("encryptionAlgorithm", plan.encryptionAlgorithm);
        status.put("startedAt", clock.instant().toString());
        status.put("state", "PENDING");
        ObjectNode pendingStatus = status.deepCopy().put("attemptDirectory", attempt.toString());
        BackupFiles.createPrivateFile(pending, IndependentBackupPlan.JSON.writeValueAsBytes(pendingStatus));
        BackupFiles.syncDirectory(pending.getParent());

        boolean claimed;
        try {
            claimed = permit.claim();
        } catch (IOException claimFailure) {
            return publish(status, pending, attempt, failed.resolve(attemptId), Outcome.FAILED,
                    "SCHEDULE_CLAIM_UNCONFIRMED");
        }
        if (!claimed) {
            Files.delete(attempt.resolve(PROCESS_LOG));
            Files.delete(attempt);
            BackupFiles.syncDirectory(attempt.getParent());
            Files.delete(pending);
            BackupFiles.syncDirectory(pending.getParent());
            return Outcome.NOT_DUE;
        }

        Path configFile = attempt.resolve(plan.mysql() ? MYSQL_CONFIG : NATIVE_CONFIG);
        try {
            BackupFiles.createPrivateFile(configFile, config.getBytes(StandardCharsets.UTF_8));
            if (!parameters.isEmpty()) {
                BackupFiles.createPrivateFile(attempt.resolve(NATIVE_PARAMETERS), parameters.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException setupFailure) {
            removeNativeParameters(plan, attempt);
            Files.deleteIfExists(configFile);
            return publish(status, pending, attempt, failed.resolve(attemptId), Outcome.FAILED, plan.nativeReason("SETUP_FAILED"));
        }
        Process process;
        try {
            process = launcher.start(processBuilder(command, plan, attempt));
        } catch (IOException startupFailure) {
            removeNativeParameters(plan, attempt);
            Files.delete(configFile);
            return publish(status, pending, attempt, failed.resolve(attemptId), Outcome.FAILED, plan.nativeReason("START_FAILED"));
        }

        NativeExit nativeExit = awaitExit(process, plan.maxRuntimeSeconds);
        try {
            if (nativeExit == NativeExit.UNCONFIRMED || nativeExit == NativeExit.INTERRUPTED_UNCONFIRMED) {
                return Outcome.RECOVERY_REQUIRED;
            }
            return finish(plan, status, pending, attempt, failed.resolve(attemptId), unverified.resolve(attemptId),
                    owner, process.exitValue(), nativeExit, retention);
        } catch (IOException cleanupFailure) {
            // The pending marker remains when cleanup or publication could not be confirmed.
            return Outcome.RECOVERY_REQUIRED;
        } finally {
            if (nativeExit == NativeExit.INTERRUPTED || nativeExit == NativeExit.INTERRUPTED_UNCONFIRMED) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Outcome finish(IndependentBackupPlan plan, ObjectNode status, Path pending, Path attempt, Path failed, Path unverified,
                           UserPrincipal owner, int exitCode, NativeExit nativeExit, Retention retention) throws IOException {
        removeNativeParameters(plan, attempt);
        Files.delete(attempt.resolve(plan.mysql() ? MYSQL_CONFIG : NATIVE_CONFIG));
        status.put("nativeExitCode", exitCode);
        protectLogs(attempt, owner);
        if (plan.volumeSize != null) DamengVolumeArchive.protectLogs(attempt, owner);
        Path artifact = attempt.resolve(plan.artifactName());
        if (plan.volumeSize != null && exitCode == 0 && nativeExit == NativeExit.EXITED) {
            DamengVolumeArchive.create(attempt, artifact, owner);
        }
        BackupFiles.FileIdentity identity = Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)
                ? BackupFiles.protectAndIdentifyArtifact(artifact, owner) : null;
        if (nativeExit != NativeExit.EXITED) {
            return publish(status, pending, attempt, failed, Outcome.FAILED, plan.nativeReason(nativeExit.name()));
        }
        if (exitCode != 0 || identity == null || identity.size == 0) {
            return publish(status, pending, attempt, failed, Outcome.FAILED,
                    exitCode != 0 ? plan.nativeReason("EXIT_NONZERO") : "ARTIFACT_MISSING_OR_EMPTY");
        }
        if (plan.volumeSize != null) status.put("artifactFormat", "ZIP");
        status.put("artifact", plan.artifactName());
        status.put("sizeBytes", identity.size).set("artifactIdentity", identity.published.json());
        Outcome outcome = publish(status, pending, attempt, unverified, Outcome.ARTIFACT_UNVERIFIED,
                plan.nativeReason("EXIT_ZERO"));
        try {
            if (!plan.oneTimeExport()) BackupCatalogue.prune(plan, unverified.getFileName().toString(), retention.copies());
        } catch (IOException failure) {
            // Retention can be retried on a later export. The new backup is already durable.
            System.err.println("Backup published; automatic retention could not finish.");
        }
        return outcome;
    }

    private static String dmPrivateParameters(IndependentBackupPlan plan, JsonNode credential) {
        StringBuilder parameters = new StringBuilder();
        if (plan.filterCondition != null) {
            parameters.append("QUERY=").append(plan.includeTables.get(0)).append(":\"")
                    .append(plan.filterCondition).append("\"\n");
        }
        if (plan.encryptionAlgorithm != null) {
            String password = IndependentBackupPlan.text(credential, "encryptionPassword");
            if (!password.matches("(?=.*[A-Z])(?=.*[a-z])(?=.*[0-9])[A-Za-z0-9_-]{8,48}")) {
                throw new IllegalArgumentException("Invalid backup encryption password");
            }
            parameters.append("ENCRYPT_PASSWORD=").append(password).append('\n');
        }
        return parameters.toString();
    }

    private static boolean needsNativeParameters(IndependentBackupPlan plan) {
        return plan.filterCondition != null || plan.encryptionAlgorithm != null;
    }

    private static void removeNativeParameters(IndependentBackupPlan plan, Path attempt) throws IOException {
        if (needsNativeParameters(plan)) Files.deleteIfExists(attempt.resolve(NATIVE_PARAMETERS));
    }

    private static NativeExit awaitExit(Process process, int maxRuntimeSeconds) {
        try {
            process.getOutputStream().close();
        } catch (IOException stdinFailure) {
            return stop(process, NativeExit.STDIN_CLOSE_FAILED);
        }
        try {
            if (process.waitFor(maxRuntimeSeconds, TimeUnit.SECONDS)) return NativeExit.EXITED;
        } catch (InterruptedException interrupted) {
            return stop(process, NativeExit.INTERRUPTED);
        }
        return stop(process, NativeExit.TIMEOUT);
    }

    private static NativeExit stop(Process process, NativeExit reason) {
        try {
            process.destroy();
            try {
                if (process.waitFor(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) return reason;
            } catch (InterruptedException interrupted) {
                reason = NativeExit.INTERRUPTED;
            }
            process.destroyForcibly();
            try {
                if (process.waitFor(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) return reason;
            } catch (InterruptedException interrupted) {
                reason = NativeExit.INTERRUPTED;
            }
        } catch (SecurityException | UnsupportedOperationException stopFailure) {
            // The process exit has not been observed.
        }
        return reason == NativeExit.INTERRUPTED ? NativeExit.INTERRUPTED_UNCONFIRMED : NativeExit.UNCONFIRMED;
    }

    private Outcome publish(ObjectNode status, Path pending, Path attempt, Path destination,
                            Outcome outcome, String reason) throws IOException {
        status.put("finishedAt", clock.instant().toString());
        status.put("state", outcome.name());
        status.put("reason", reason);
        BackupFiles.createPrivateFile(attempt.resolve("status.json"), IndependentBackupPlan.JSON.writeValueAsBytes(status));
        BackupFiles.syncDirectory(attempt);
        Files.move(attempt, destination, StandardCopyOption.ATOMIC_MOVE);
        BackupFiles.syncDirectory(destination.getParent());
        BackupFiles.syncDirectory(attempt.getParent());
        Files.delete(pending);
        BackupFiles.syncDirectory(pending.getParent());
        return outcome;
    }

    private static void protectLogs(Path attempt, UserPrincipal owner) throws IOException {
        BackupFiles.protectAndSyncFile(attempt.resolve(PROCESS_LOG), owner);
        Path nativeLog = attempt.resolve(NATIVE_LOG);
        if (Files.exists(nativeLog, LinkOption.NOFOLLOW_LINKS)) BackupFiles.protectAndSyncFile(nativeLog, owner);
    }

    private static void bindTaskToTarget(Path task, UserPrincipal owner, String target) throws IOException {
        Path identity = task.resolve("target.identity");
        try {
            BackupFiles.createPrivateFile(identity, target.getBytes(StandardCharsets.UTF_8));
            BackupFiles.syncDirectory(task);
        } catch (FileAlreadyExistsException existing) {
            if (!target.equals(BackupFiles.readPrivateFile(identity, owner))) {
                throw new IOException("Task ID is bound to a different database target");
            }
        }
    }

    private static void requireExecutable(Path executable) throws IOException {
        BackupFiles.requireRegularFile(executable, null);
        Set<PosixFilePermission> mode = Files.getPosixFilePermissions(executable, LinkOption.NOFOLLOW_LINKS);
        if (!Files.isExecutable(executable) || mode.contains(PosixFilePermission.GROUP_WRITE)
                || mode.contains(PosixFilePermission.OTHERS_WRITE)) {
            throw new IOException("Expected a trusted native export executable");
        }
    }

    static List<String> dmCommand(IndependentBackupPlan plan, Path attempt) {
        return dmCommand(plan, attempt, plan.dmDefaults());
    }

    private static List<String> dmCommand(IndependentBackupPlan plan, Path attempt, ObjectNode options) {
        String scope = "SCHEMAS=" + plan.schema;
        if (!plan.includeTables.isEmpty()) {
            List<String> qualified = new ArrayList<>();
            for (String table : plan.includeTables) qualified.add(plan.schema + "." + table);
            scope = "TABLES=" + String.join(",", qualified);
        }
        List<String> args = dmArguments(plan.executable, attempt, scope, options.has("fileVersion") ? options.path("fileVersion").intValue() : null,
                plan.volumeSize != null);
        if (plan.volumeSize != null) {
            args.add("FILESIZE=" + plan.volumeSize);
            args.add("FILENUM=99");
        }
        if (!plan.excludeTables.isEmpty()) args.add("EXCLUDE=TABLES:" + String.join(",", plan.excludeTables));
        if (plan.structureOnly) args.add("ROWS=N");
        if (plan.encryptionAlgorithm != null) {
            args.add("ENCRYPT=Y");
            args.add("ENCRYPT_NAME=" + plan.encryptionAlgorithm);
        }
        if (needsNativeParameters(plan)) args.add("PARFILE=" + attempt.resolve(NATIVE_PARAMETERS));
        if (options.path("compress").asBoolean()) args.add("COMPRESS=Y");
        if (options.has("compressionLevel")) args.add("COMPRESS_LEVEL=" + options.path("compressionLevel").intValue());
        if (options.path("lowLoad").asBoolean()) args.add("TABLE_POOL=1");
        return args;
    }

    static List<String> command(Path executable, Path attempt, String schema, Integer fileVersion) {
        return dmArguments(executable, attempt, "SCHEMAS=" + IndependentBackupPlan.identifier(schema), fileVersion, false);
    }

    private static List<String> dmArguments(Path executable, Path attempt, String scope, Integer fileVersion, boolean split) {
        String configPath = attempt.resolve(NATIVE_CONFIG).toString();
        if (configPath.getBytes(StandardCharsets.UTF_8).length > 256) {
            throw new IllegalArgumentException("Native export path exceeds dexp length limit");
        }
        List<String> args = new ArrayList<>(Arrays.asList(executable.toString(), "CONFIG_FILE=" + configPath,
                "FILE=" + (split ? "backup_%U.dmp" : ARTIFACT), "DIRECTORY=" + (split ? "." : attempt.toString()),
                "LOG=" + (split ? "dexp_%U.log" : NATIVE_LOG),
                scope, "DUMMY=N", "PARALLEL=1", "TABLE_PARALLEL=1"));
        if (fileVersion != null) args.add("FILE_VERSION=" + fileVersion);
        return args;
    }

    static String connectionConfig(String username, String password, int port) {
        IndependentBackupPlan.identifier(username);
        if (!password.matches("[ -~]{1,128}") || password.indexOf('(') >= 0 || password.indexOf(')') >= 0) {
            throw new IllegalArgumentException("Unsupported character or length in backup credential");
        }
        String encoded = password.matches("[a-zA-Z0-9_]+") ? password : "\"" + password.replace("\"", "\"\"") + "\"";
        return "DUMP_CONN_STR=(" + username + "/" + encoded + "@127.0.0.1:" + port + ")\n";
    }

    static List<String> mysqlCommand(IndependentBackupPlan plan, Path attempt) {
        return Arrays.asList(plan.executable.toString(), "--defaults-file=" + attempt.resolve(MYSQL_CONFIG),
                "--single-transaction", "--quick", "--skip-lock-tables", "--no-tablespaces", "--set-gtid-purged=OFF",
                "--default-character-set=utf8mb4", "--hex-blob", "--routines", "--events", "--triggers",
                "--result-file=" + attempt.resolve(plan.artifactName()), "--", plan.schema);
    }

    static String mysqlConnectionConfig(String username, String password, int port) {
        return "[mysqldump]\nprotocol=TCP\nhost=127.0.0.1\nport=" + port + "\nuser=" + mysqlOption(username)
                + "\npassword=" + mysqlOption(password) + "\n";
    }

    private static String mysqlOption(String value) {
        if (value.isEmpty() || value.length() > 256 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Unsupported character or length in backup credential");
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static ProcessBuilder processBuilder(List<String> command, IndependentBackupPlan plan, Path attempt) {
        ProcessBuilder builder = new ProcessBuilder(command).directory(attempt.toFile())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(attempt.resolve(PROCESS_LOG).toFile()));
        Map<String, String> environment = builder.environment();
        environment.clear();
        environment.put("LC_ALL", "C");
        if (plan.mysql()) environment.put("HOME", attempt.toString());
        else environment.put("LD_LIBRARY_PATH", plan.executable.getParent().toString());
        return builder;
    }
}
