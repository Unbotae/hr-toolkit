package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class BackupCatalogue {
    private static final int RESULT_LIMIT = 30;
    private static final int SCAN_LIMIT = 4096;
    private static final Pattern ATTEMPT_ID = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Set<String> FAILURE_REASONS = new HashSet<>(Arrays.asList(
            "SCHEDULE_CLAIM_UNCONFIRMED", "DEXP_SETUP_FAILED", "DEXP_START_FAILED", "DEXP_TIMEOUT",
            "DEXP_INTERRUPTED", "DEXP_STDIN_CLOSE_FAILED", "DEXP_EXIT_NONZERO", "ARTIFACT_MISSING_OR_EMPTY"));

    private BackupCatalogue() { }

    static ArrayNode list(IndependentBackupPlan plan) throws IOException {
        ArrayNode result = IndependentBackupPlan.JSON.createArrayNode();
        entries(plan).limit(RESULT_LIMIT).forEach(entry -> result.add(entry.summary));
        return result;
    }

    static void prune(IndependentBackupPlan plan, String publishedAttempt, Integer retentionCopies) throws IOException {
        if (retentionCopies == null || retentionCopies == 0) return;
        List<Entry> available = entries(plan)
                .filter(entry -> !entry.oneTimeExport)
                .filter(entry -> "AVAILABLE".equals(entry.summary.path("artifactState").asText()))
                .collect(Collectors.toList());
        if (available.stream().noneMatch(entry -> publishedAttempt.equals(entry.summary.path("attemptId").asText()))) {
            throw new IOException("New backup is unavailable for retention");
        }
        int keep = retentionCopies - 1;
        for (Entry entry : available) {
            ObjectNode summary = entry.summary;
            String id = summary.path("attemptId").asText();
            if (id.equals(publishedAttempt)) continue;
            if (keep > 0) {
                keep--;
                continue;
            }
            ObjectNode reference = IndependentBackupPlan.JSON.createObjectNode().put("attemptId", id)
                    .put("artifactToken", summary.path("artifactToken").asText());
            if (plan.mysql()) reference.put("databaseType", "MYSQL");
            BackupArtifact.delete(plan, BackupArtifact.Reference.parse(reference), () -> true);
        }
    }

    private static Stream<Entry> entries(IndependentBackupPlan plan) throws IOException {
        UserPrincipal owner = requireOwner(plan);
        Path tasks = plan.backupRoot.resolve("tasks");
        Path task = tasks.resolve(plan.taskId);
        if (!directoryIfPresent(tasks, owner) || !directoryIfPresent(task, owner)) return Stream.empty();

        Map<String, Entry> entries = new HashMap<>();
        int scanned = 0;
        for (Bucket bucket : Bucket.values()) {
            Path directory = task.resolve(bucket.directory);
            if (!directoryIfPresent(directory, owner)) continue;
            try (DirectoryStream<Path> attempts = Files.newDirectoryStream(directory)) {
                for (Path attempt : attempts) {
                    if (++scanned > SCAN_LIMIT) throw new IOException("Backup catalogue scan limit exceeded");
                    String attemptId = attempt.getFileName().toString();
                    if (!isAttemptId(attemptId)) continue;
                    Entry entry = readAttempt(plan, owner, bucket, attempt, attemptId);
                    if (entry != null) {
                        // A terminal publication has a unique attempt ID across both buckets.
                        entries.put(attemptId, entries.containsKey(attemptId) ? null : entry);
                    }
                }
            } catch (DirectoryIteratorException failure) {
                throw new IOException("Backup catalogue scan failed", failure.getCause());
            }
        }
        return entries.values().stream().filter(Objects::nonNull)
                .sorted(Comparator.comparing((Entry entry) -> entry.finished).reversed()
                        .thenComparing(entry -> entry.summary.get("attemptId").textValue()));
    }

    static boolean isAttemptId(String attemptId) {
        return ATTEMPT_ID.matcher(attemptId).matches();
    }

    static IndependentBackupRunner.Outcome requestedOutcome(IndependentBackupPlan plan, UserPrincipal owner,
                                                              String attemptId, Path unverified, Path failed,
                                                              String digest) throws IOException {
        Path success = unverified.resolve(attemptId);
        Path failure = failed.resolve(attemptId);
        boolean hasSuccess = !Files.notExists(success, LinkOption.NOFOLLOW_LINKS);
        boolean hasFailure = !Files.notExists(failure, LinkOption.NOFOLLOW_LINKS);
        if (!hasSuccess && !hasFailure) return null;
        if (hasSuccess && hasFailure) return IndependentBackupRunner.Outcome.RECOVERY_REQUIRED;
        Path attempt = hasSuccess ? success : failure;
        Bucket bucket = hasSuccess ? Bucket.UNVERIFIED : Bucket.FAILED;
        BackupFiles.requireDirectory(attempt, owner);
        Entry entry = readStatus(plan, owner, bucket, attempt, attemptId);
        if (entry == null || !entry.oneTimeExport) return IndependentBackupRunner.Outcome.RECOVERY_REQUIRED;
        if (!digest.equals(entry.requestDigest)) throw new IllegalArgumentException("Backup request ID was already used");
        return bucket.state;
    }

    static String exportStatus(IndependentBackupPlan plan, String attemptId) throws IOException {
        UserPrincipal owner = requireOwner(plan);
        Path tasks = plan.backupRoot.resolve("tasks");
        Path task = tasks.resolve(plan.taskId);
        if (!plan.supportsScheduleOptions() || !isAttemptId(attemptId)
                || !directoryIfPresent(tasks, owner) || !directoryIfPresent(task, owner)) return "UNCONFIRMED";
        Entry found = null;
        for (Bucket bucket : Bucket.values()) {
            Path directory = task.resolve(bucket.directory);
            Path attempt = directory.resolve(attemptId);
            if (!directoryIfPresent(directory, owner) || !directoryIfPresent(attempt, owner)) continue;
            if (found != null) return "UNCONFIRMED";
            found = readStatus(plan, owner, bucket, attempt, attemptId);
            if (found == null || !found.oneTimeExport || found.requestDigest == null) return "UNCONFIRMED";
        }
        if (found == null) return "UNCONFIRMED";
        return "ARTIFACT_UNVERIFIED".equals(found.summary.path("state").asText()) ? "EXPORTED" : "FAILED";
    }

    static UserPrincipal requireOwner(IndependentBackupPlan plan) throws IOException {
        UserPrincipal owner = BackupFiles.requireDirectory(plan.backupRoot, null);
        BackupFiles.requireEffectiveOwner(plan.backupRoot);
        return owner;
    }

    static Path requireUnverifiedAttempt(IndependentBackupPlan plan, UserPrincipal owner, String attemptId)
            throws IOException {
        if (!isAttemptId(attemptId)) throw new IOException("Invalid backup attempt");
        Path tasks = plan.backupRoot.resolve("tasks");
        Path task = tasks.resolve(plan.taskId);
        Path unverified = task.resolve(Bucket.UNVERIFIED.directory);
        Path failed = task.resolve(Bucket.FAILED.directory);
        Path attempt = unverified.resolve(attemptId);
        for (Path directory : Arrays.asList(tasks, task, unverified, attempt)) {
            BackupFiles.requireDirectory(directory, owner);
        }
        if (directoryIfPresent(failed, owner) && !Files.notExists(failed.resolve(attemptId), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Ambiguous backup attempt");
        }
        return attempt;
    }

    static Entry requireUnverifiedStatus(IndependentBackupPlan plan, UserPrincipal owner, Path attempt) throws IOException {
        try {
            Entry entry = readStatus(plan, owner, Bucket.UNVERIFIED, attempt, attempt.getFileName().toString());
            if (entry != null) return entry;
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            throw new IOException("Invalid backup publication", invalid);
        }
        throw new IOException("Invalid backup publication");
    }

    private static boolean directoryIfPresent(Path directory, UserPrincipal owner) throws IOException {
        try {
            BackupFiles.requireDirectory(directory, owner);
            return true;
        } catch (NoSuchFileException missing) {
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return false;
            throw missing;
        }
    }

    private static Entry readAttempt(IndependentBackupPlan plan, UserPrincipal owner, Bucket bucket,
                                     Path attempt, String attemptId) {
        try {
            BackupFiles.requireDirectory(attempt, owner);
            Entry entry = readStatus(plan, owner, bucket, attempt, attemptId);
            if (entry != null && bucket == Bucket.UNVERIFIED) {
                if (entry.artifactIdentity == null) {
                    // Older publications remain visible without granting a reference to an unbound file.
                    BackupFiles.FileIdentity legacy = BackupFiles.privateFileIdentity(attempt.resolve(entry.artifactName), owner);
                    if (legacy.size != entry.summary.path("sizeBytes").longValue()) return null;
                } else {
                    BackupArtifact.inspect(plan, owner, attempt, entry).addTo(entry.summary);
                }
            }
            return entry;
        } catch (IOException | IllegalArgumentException | DateTimeParseException invalid) {
            // A missing, invalid or unsafe attempt is excluded from the public catalogue.
            return null;
        }
    }

    private static Entry readStatus(IndependentBackupPlan plan, UserPrincipal owner, Bucket bucket,
                                    Path attempt, String attemptId) throws IOException {
        Path file = attempt.resolve("status.json");
        BackupFiles.FileIdentity identity = BackupFiles.privateFileIdentity(file, owner);
        JsonNode status = IndependentBackupPlan.JSON.readTree(BackupFiles.readPrivateFile(file, owner));
        if (!identity.version.equals(BackupFiles.privateFileIdentity(file, owner).version)
                || status == null || !status.isObject() || !integerEquals(status, "version", 1)
                || !integerEquals(status, "port", plan.port)
                || !status.path("databaseType").asText("DM").equals(plan.engine.name())
                || !plan.taskId.equals(IndependentBackupPlan.text(status, "taskId"))
                || !plan.schema.equals(IndependentBackupPlan.text(status, "schema"))
                || !attemptId.equals(IndependentBackupPlan.text(status, "attemptId"))
                || !bucket.state.name().equals(IndependentBackupPlan.text(status, "state"))) return null;

        boolean oneTime = status.has("oneTimeExport");
        if (oneTime && (!status.path("oneTimeExport").isBoolean() || !status.path("oneTimeExport").booleanValue()
                || (!plan.supportsScheduleOptions() && !plan.managedOneTime))) return null;
        String requestDigest = status.has("requestSha256") ? IndependentBackupPlan.text(status, "requestSha256") : null;
        if (requestDigest != null && (!oneTime || !requestDigest.matches("[a-f0-9]{64}"))) return null;
        String reason = IndependentBackupPlan.text(status, "reason");
        Instant started = Instant.parse(IndependentBackupPlan.text(status, "startedAt"));
        Instant finished = Instant.parse(IndependentBackupPlan.text(status, "finishedAt"));
        if (finished.isBefore(started)) return null;
        ObjectNode summary = IndependentBackupPlan.JSON.createObjectNode().put("attemptId", attemptId)
                .put("state", bucket.state.name()).put("startedAt", started.toString())
                .put("finishedAt", finished.toString()).put("reason", reason);
        if (plan.mysql()) summary.put("databaseType", plan.engine.name());
        boolean zip = oneTime ? status.has("artifactFormat") : plan.volumeSize != null;
        String artifactName = oneTime ? (zip ? "backup.zip" : "backup.dmp") : plan.artifactName();
        if (bucket == Bucket.UNVERIFIED && zip) {
            if (!"ZIP".equals(status.path("artifactFormat").asText())) return null;
            summary.put("artifactFormat", "ZIP");
        }
        BackupFiles.PublishedIdentity artifactIdentity = null;
        if (bucket == Bucket.UNVERIFIED) {
            if (!plan.nativeReason("EXIT_ZERO").equals(reason) || !integerEquals(status, "nativeExitCode", 0)
                    || !artifactName.equals(IndependentBackupPlan.text(status, "artifact"))) return null;
            JsonNode size = status.path("sizeBytes");
            if (!size.isIntegralNumber() || !size.canConvertToLong() || size.longValue() <= 0) return null;
            summary.put("sizeBytes", size.longValue());
            if (status.has("artifactIdentity")) {
                artifactIdentity = BackupFiles.PublishedIdentity.parse(status.get("artifactIdentity"), size.longValue());
            } else if (plan.mysql() || oneTime) {
                return null;
            }
        } else if (!knownFailure(plan, reason) || status.has("artifact") || status.has("sizeBytes")) {
            return null;
        }
        return new Entry(finished, summary, identity.version, artifactIdentity, artifactName, oneTime, requestDigest);
    }

    private static boolean knownFailure(IndependentBackupPlan plan, String reason) {
        boolean mysqlReason = reason.startsWith("MYSQLDUMP_");
        if (mysqlReason != plan.mysql() && (mysqlReason || reason.startsWith("DEXP_"))) return false;
        return FAILURE_REASONS.contains(mysqlReason ? "DEXP_" + reason.substring("MYSQLDUMP_".length()) : reason);
    }
    private static boolean integerEquals(JsonNode status, String field, int expected) {
        JsonNode value = status.path(field);
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() == expected;
    }

    private enum Bucket {
        UNVERIFIED("unverified", IndependentBackupRunner.Outcome.ARTIFACT_UNVERIFIED),
        FAILED("failed", IndependentBackupRunner.Outcome.FAILED);

        final String directory;
        final IndependentBackupRunner.Outcome state;

        Bucket(String directory, IndependentBackupRunner.Outcome state) {
            this.directory = directory;
            this.state = state;
        }
    }

    static final class Entry {
        final Instant finished;
        final ObjectNode summary;
        final String statusVersion;
        final BackupFiles.PublishedIdentity artifactIdentity;
        final String artifactName;
        final boolean oneTimeExport;
        final String requestDigest;

        Entry(Instant finished, ObjectNode summary, String statusVersion, BackupFiles.PublishedIdentity artifactIdentity,
              String artifactName, boolean oneTimeExport, String requestDigest) {
            this.finished = finished;
            this.summary = summary;
            this.statusVersion = statusVersion;
            this.artifactIdentity = artifactIdentity;
            this.artifactName = artifactName;
            this.oneTimeExport = oneTimeExport;
            this.requestDigest = requestDigest;
        }
    }
}
