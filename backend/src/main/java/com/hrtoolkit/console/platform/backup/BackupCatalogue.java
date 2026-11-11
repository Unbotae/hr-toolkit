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
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

final class BackupCatalogue {
    private static final int RESULT_LIMIT = 30;
    private static final int SCAN_LIMIT = 4096;
    private static final String ARTIFACT = "backup.dmp";
    private static final Pattern ATTEMPT_ID = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Set<String> FAILURE_REASONS = new HashSet<>(Arrays.asList(
            "SCHEDULE_CLAIM_UNCONFIRMED", "DEXP_SETUP_FAILED", "DEXP_START_FAILED", "DEXP_TIMEOUT",
            "DEXP_INTERRUPTED", "DEXP_STDIN_CLOSE_FAILED", "DEXP_EXIT_NONZERO", "ARTIFACT_MISSING_OR_EMPTY"));

    private BackupCatalogue() { }

    static ArrayNode list(IndependentBackupPlan plan) throws IOException {
        ArrayNode result = IndependentBackupPlan.JSON.createArrayNode();
        UserPrincipal owner = BackupFiles.requireDirectory(plan.backupRoot, null);
        BackupFiles.requireEffectiveOwner(plan.backupRoot);
        Path tasks = plan.backupRoot.resolve("tasks");
        Path task = tasks.resolve(plan.taskId);
        if (!directoryIfPresent(tasks, owner) || !directoryIfPresent(task, owner)) return result;

        Map<String, Entry> entries = new HashMap<>();
        int scanned = 0;
        for (Bucket bucket : Bucket.values()) {
            Path directory = task.resolve(bucket.directory);
            if (!directoryIfPresent(directory, owner)) continue;
            try (DirectoryStream<Path> attempts = Files.newDirectoryStream(directory)) {
                for (Path attempt : attempts) {
                    if (++scanned > SCAN_LIMIT) throw new IOException("Backup catalogue scan limit exceeded");
                    String attemptId = attempt.getFileName().toString();
                    if (!ATTEMPT_ID.matcher(attemptId).matches()) continue;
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
        entries.values().stream().filter(Objects::nonNull)
                .sorted(Comparator.comparing((Entry entry) -> entry.finished).reversed()
                        .thenComparing(entry -> entry.summary.get("attemptId").textValue()))
                .limit(RESULT_LIMIT).forEach(entry -> result.add(entry.summary));
        return result;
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
            JsonNode status = IndependentBackupPlan.JSON.readTree(
                    BackupFiles.readPrivateFile(attempt.resolve("status.json"), owner));
            if (status == null || !status.isObject() || !integerEquals(status, "version", 1)
                    || !integerEquals(status, "port", plan.port)
                    || !plan.taskId.equals(IndependentBackupPlan.text(status, "taskId"))
                    || !plan.schema.equals(IndependentBackupPlan.text(status, "schema"))
                    || !attemptId.equals(IndependentBackupPlan.text(status, "attemptId"))
                    || !bucket.state.name().equals(IndependentBackupPlan.text(status, "state"))) return null;

            String reason = IndependentBackupPlan.text(status, "reason");
            Instant started = Instant.parse(IndependentBackupPlan.text(status, "startedAt"));
            Instant finished = Instant.parse(IndependentBackupPlan.text(status, "finishedAt"));
            if (finished.isBefore(started)) return null;
            ObjectNode summary = IndependentBackupPlan.JSON.createObjectNode().put("attemptId", attemptId)
                    .put("state", bucket.state.name()).put("startedAt", started.toString())
                    .put("finishedAt", finished.toString()).put("reason", reason);
            if (bucket == Bucket.UNVERIFIED) {
                if (!"DEXP_EXIT_ZERO".equals(reason)
                        || !ARTIFACT.equals(IndependentBackupPlan.text(status, "artifact"))) return null;
                JsonNode size = status.path("sizeBytes");
                if (!size.isIntegralNumber() || !size.canConvertToLong() || size.longValue() <= 0) return null;
                Path artifact = attempt.resolve(ARTIFACT);
                BackupFiles.requirePrivateFile(artifact, owner);
                if (BackupFiles.attributes(artifact).size() != size.longValue()) return null;
                summary.put("sizeBytes", size.longValue());
            } else if (!FAILURE_REASONS.contains(reason) || status.has("artifact") || status.has("sizeBytes")) {
                return null;
            }
            return new Entry(finished, summary);
        } catch (IOException | IllegalArgumentException | DateTimeParseException invalid) {
            // A missing, invalid or unsafe attempt is excluded from the public catalogue.
            return null;
        }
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

    private static final class Entry {
        final Instant finished;
        final ObjectNode summary;

        Entry(Instant finished, ObjectNode summary) {
            this.finished = finished;
            this.summary = summary;
        }
    }
}
