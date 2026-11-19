package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.backupbridge.BackupMailbox;
import com.hrtoolkit.console.platform.backupbridge.DamengExportScope;
import com.hrtoolkit.console.platform.backupbridge.LocalBackupStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Applies a bounded local management request using the backup identity. */
final class BackupManagementWorker {
    enum Operation { READ_PLAN, UPDATE_PLAN, LIST_HISTORY, DELETE_ARTIFACT, DOWNLOAD_ARTIFACT, START_EXPORT, READ_EXPORT }

    @FunctionalInterface
    interface ExportExecutor {
        IndependentBackupRunner.Outcome run(Request request, IndependentBackupRunner.Permit permit) throws IOException;
    }

    private BackupManagementWorker() { }

    static void poll(BackupMailbox mailbox, ScheduledBackupStore schedule, IndependentBackupPlan plan, Clock clock,
                     ExportExecutor exporter)
            throws IOException {
        mailbox.verifyBinding(BackupFiles.sha256(plan.mailboxIdentity().getBytes(StandardCharsets.UTF_8)));
        Optional<BackupMailbox.WorkerLease> available = mailbox.tryAcquireWorker();
        if (!available.isPresent()) return;
        try (BackupMailbox.WorkerLease worker = available.get()) {
            Optional<byte[]> raw = mailbox.readRequest();
            if (!raw.isPresent()) return;
            Request request;
            try {
                request = parse(raw.get(), clock.instant());
            } catch (IllegalArgumentException | IOException malformed) {
                // No trustworthy request ID to answer and no action is permitted.
                return;
            }
            if (request.operation == Operation.DOWNLOAD_ARTIFACT) {
                download(mailbox, request, raw.get(), plan, clock);
            } else if (request.operation == Operation.START_EXPORT) {
                startExport(mailbox, worker, request, raw.get(), clock, exporter);
            } else if (request.operation == Operation.DELETE_ARTIFACT) {
                try (BackupMailbox.WorkerResponseLease response = mailbox.tryAcquireWorkerResponse().orElse(null)) {
                    if (response == null) return;
                    byte[] reply = nextReply(request, response.read(), schedule, plan, clock);
                    if (reply != null) response.post(reply);
                }
            } else {
                byte[] reply = nextReply(request, mailbox.readResponse(), schedule, plan, clock);
                if (reply != null) mailbox.postResponse(reply);
            }
        }
    }

    private static void startExport(BackupMailbox mailbox, BackupMailbox.WorkerLease worker, Request request,
                                    byte[] payload, Clock clock, ExportExecutor exporter) throws IOException {
        Optional<byte[]> previous = mailbox.readResponse();
        if (previous.isPresent() && isCompletedReply(previous.get(), request)) return;
        boolean[] accepted = {false};
        String status;
        try {
            if (exporter == null) {
                status = "UNAVAILABLE";
            } else {
                IndependentBackupRunner.Outcome outcome = exporter.run(request, () -> {
                    if (!stillRequested(mailbox, request, payload, clock)) return false;
                    try (BackupMailbox.WorkerResponseLease response = mailbox.tryAcquireWorkerResponse().orElse(null)) {
                        if (response == null || !stillRequested(mailbox, request, payload, clock)) return false;
                        response.post(exportReply(request, "ACCEPTED", request.id));
                        accepted[0] = true;
                    }
                    worker.close();
                    return true;
                });
                switch (outcome) {
                    case ARTIFACT_UNVERIFIED:
                    case FAILED: status = "ACCEPTED"; break;
                    case BUSY: status = "TARGET_BUSY"; break;
                    case RECOVERY_REQUIRED: status = "UNCONFIRMED"; break;
                    default: status = "UNAVAILABLE";
                }
            }
        } catch (IllegalArgumentException invalid) {
            status = "UNAVAILABLE";
        } catch (IOException uncertain) {
            status = "UNCONFIRMED";
        }
        if (!accepted[0] && stillRequested(mailbox, request, payload, clock)) {
            mailbox.postResponse(exportReply(request, status, request.id));
        }
    }

    private static boolean stillRequested(BackupMailbox mailbox, Request request, byte[] payload, Clock clock)
            throws IOException {
        return request.expiresAt.isAfter(clock.instant())
                && mailbox.readRequest().filter(current -> Arrays.equals(payload, current)).isPresent();
    }

    private static byte[] exportReply(Request request, String status, UUID attemptId) throws IOException {
        return IndependentBackupPlan.JSON.writeValueAsBytes(reply(request, status).put("attemptId", attemptId.toString()));
    }

    private static void download(BackupMailbox mailbox, Request request, byte[] payload,
                                 IndependentBackupPlan plan, Clock clock) {
        Duration remaining = Duration.between(clock.instant(), request.expiresAt);
        if (remaining.isNegative() || remaining.isZero()) return;
        Duration maximum = Duration.ofSeconds(180);
        long deadline = System.nanoTime() + (remaining.compareTo(maximum) > 0 ? maximum : remaining).toNanos();
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(payload);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
        BooleanSupplier currentRequest = () -> {
            if (!request.expiresAt.isAfter(clock.instant()) || deadline - System.nanoTime() <= 0) return false;
            try {
                return mailbox.readRequest().filter(bytes -> Arrays.equals(payload, bytes)).isPresent();
            } catch (IOException unavailable) {
                return false;
            }
        };
        BooleanSupplier eligible = new BooleanSupplier() {
            private long checkedAt;
            private boolean current;
            private boolean checked;

            @Override public boolean getAsBoolean() {
                long now = System.nanoTime();
                if (!request.expiresAt.isAfter(clock.instant()) || deadline - now <= 0) return false;
                if (checked && !current) return false;
                if (!checked || now - checkedAt >= 50_000_000L) {
                    checked = true;
                    checkedAt = now;
                    current = currentRequest.getAsBoolean();
                }
                return current;
            }
        };
        try (LocalBackupStream socket = mailbox.connectDownload(digest, deadline, eligible)) {
            if (request.artifact.mysql != plan.mysql()) return;
            try (BackupArtifact.Download artifact = BackupArtifact.openDownload(plan, request.artifact, currentRequest)) {
                artifact.transferFramedTo(socket.output(), digest);
            }
        } catch (IOException unavailable) {
            // A closed stream without the success frame is the refusal or interrupted-transfer result.
        }
    }

    private static byte[] nextReply(Request request, Optional<byte[]> previous, ScheduledBackupStore schedule,
                                    IndependentBackupPlan plan, Clock clock) throws IOException {
        if ((previous.isPresent() && isCompletedReply(previous.get(), request))
                || !request.expiresAt.isAfter(clock.instant())) return null;
        return IndependentBackupPlan.JSON.writeValueAsBytes(respond(request, schedule, plan, clock));
    }

    static Request parse(byte[] payload, Instant now) throws IOException {
        if (payload.length == 0 || payload.length > 8192) throw new IllegalArgumentException("Invalid request size");
        String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
        JsonNode data = IndependentBackupPlan.object(json, Arrays.asList(
                "version", "requestId", "expiresAt", "operation", "update", "artifact", "options", "attemptId"));
        JsonNode version = data.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() != 1) {
            throw new IllegalArgumentException("Invalid management protocol version");
        }
        UUID id = canonicalId(data, "requestId");
        String expiryText = IndependentBackupPlan.text(data, "expiresAt");
        Instant expiry;
        try {
            expiry = Instant.parse(expiryText);
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("Invalid management request expiry");
        }
        if (!expiry.toString().equals(expiryText) || !expiry.isAfter(now) || expiry.isAfter(now.plusSeconds(180))) {
            throw new IllegalArgumentException("Management request is outside the allowed time window");
        }
        Operation operation = Operation.valueOf(IndependentBackupPlan.text(data, "operation"));
        boolean updating = operation == Operation.UPDATE_PLAN;
        boolean usesArtifact = operation == Operation.DELETE_ARTIFACT || operation == Operation.DOWNLOAD_ARTIFACT;
        boolean starting = operation == Operation.START_EXPORT;
        boolean readingExport = operation == Operation.READ_EXPORT;
        if (data.has("update") != updating || data.has("artifact") != usesArtifact
                || data.has("options") != starting || data.has("attemptId") != readingExport) {
            throw new IllegalArgumentException("Unexpected management request payload");
        }
        BackupCommand.Update update = null;
        if (updating) {
            try {
                update = BackupCommand.parseManagementUpdate(data.get("update"));
            } catch (BackupCommand.InvalidZoneException unavailableZone) {
                // The request has an identifiable update and can receive a bound refusal before any schedule access.
            }
        }
        BackupArtifact.Reference artifact = usesArtifact ? BackupArtifact.Reference.parse(data.get("artifact")) : null;
        ObjectNode options = starting ? DamengExportScope.normalizeOptions(data.get("options")) : null;
        return new Request(id, expiry, operation, update, artifact, BackupFiles.sha256(payload), options,
                readingExport ? canonicalId(data, "attemptId") : null);
    }

    private static UUID canonicalId(JsonNode request, String field) {
        String text = IndependentBackupPlan.text(request, field);
        UUID id = UUID.fromString(text);
        if (!id.toString().equals(text)) throw new IllegalArgumentException("Noncanonical management request ID");
        return id;
    }

    static ObjectNode respond(Request request, ScheduledBackupStore schedule, IndependentBackupPlan plan, Clock clock) {
        ObjectNode response = reply(request, "OK");
        try {
            switch (request.operation) {
                case READ_PLAN:
                    response.set("plan", scheduleView(schedule.read(), plan));
                    break;
                case UPDATE_PLAN:
                    BackupCommand.Update update = request.update;
                    if (update == null) return reply(request, "INVALID_ZONE");
                    if ((update.enabled && plan.oneTimeExport()) || (update.dmOptions != null && !plan.supportsScheduleOptions())) {
                        return reply(request, "UNAVAILABLE");
                    }
                    response.set("plan", scheduleView(schedule.replace(request.id, update,
                            () -> request.expiresAt.isAfter(clock.instant())), plan));
                    break;
                case LIST_HISTORY:
                    response.set("attempts", BackupCatalogue.list(plan));
                    response.put("limit", 30);
                    break;
                case READ_EXPORT:
                    String attemptId = request.exportAttempt.toString();
                    return reply(request, BackupCatalogue.exportStatus(plan, attemptId)).put("attemptId", attemptId);
                case DELETE_ARTIFACT:
                    BackupArtifact.Deletion deletion = BackupArtifact.delete(plan, request.artifact,
                            () -> request.expiresAt.isAfter(clock.instant()));
                    if (deletion != BackupArtifact.Deletion.REMOVED) return reply(request, deletion.name());
                    response.put("attemptId", request.artifact.attemptId).put("removed", true);
                    break;
                default: throw new AssertionError(request.operation);
            }
            return response;
        } catch (ScheduledBackupStore.RevisionConflictException conflict) {
            return reply(request, "REVISION_CONFLICT").put("currentRevision", conflict.actualRevision);
        } catch (IllegalArgumentException | IOException unavailable) {
            return reply(request, "UNAVAILABLE");
        }
    }

    static ObjectNode scheduleView(ScheduledBackupStore.Snapshot schedule, IndependentBackupPlan plan) {
        ObjectNode result = IndependentBackupPlan.JSON.createObjectNode().put("revision", schedule.revision)
                .put("enabled", schedule.enabled).put("zone", schedule.zone.getId()).put("time", schedule.time.toString());
        Integer retention = schedule.retentionCopies == null ? plan.retentionCopies : schedule.retentionCopies;
        if (plan.supportsScheduleOptions()) result.set("dmOptions", schedule.dmOptions == null ? plan.dmDefaults() : schedule.dmOptions);
        if (retention != null) result.put("retentionCopies", retention);
        return result;
    }

    static ObjectNode reply(Request request, String status) {
        return IndependentBackupPlan.JSON.createObjectNode().put("version", 1).put("requestId", request.id.toString())
                .put("requestSha256", request.digest).put("status", status);
    }

    static boolean isCompletedReply(byte[] payload, Request request) {
        if (request.operation == Operation.DOWNLOAD_ARTIFACT) return false;
        try {
            JsonNode reply = IndependentBackupPlan.JSON.readTree(payload);
            if (reply == null || !reply.isObject()) return false;
            String status = reply.path("status").asText();
            if (!reply.path("version").isIntegralNumber() || !reply.path("version").canConvertToInt()
                    || reply.path("version").intValue() != 1
                    || !request.id.toString().equals(reply.path("requestId").textValue())
                    || !request.digest.equals(reply.path("requestSha256").textValue())) return false;
            if (request.operation == Operation.DELETE_ARTIFACT) {
                if ("OK".equals(status)) {
                    return reply.size() == 6 && request.artifact.attemptId.equals(reply.path("attemptId").textValue())
                            && reply.path("removed").booleanValue();
                }
                // A durable uncertainty reply may follow mutation and must not allow the same request to run again.
                return reply.size() == 4 && ("ARTIFACT_UNAVAILABLE".equals(status) || "ARTIFACT_BUSY".equals(status)
                        || "UNAVAILABLE".equals(status));
            }
            if (request.operation == Operation.START_EXPORT || request.operation == Operation.READ_EXPORT) {
                boolean start = request.operation == Operation.START_EXPORT;
                UUID expected = start ? request.id : request.exportAttempt;
                return reply.size() == 5 && expected.toString().equals(reply.path("attemptId").textValue())
                        && (start ? Arrays.asList("ACCEPTED", "TARGET_BUSY", "UNCONFIRMED", "UNAVAILABLE").contains(status)
                                  : Arrays.asList("EXPORTED", "FAILED").contains(status));
            }
            return "OK".equals(status) || (request.operation == Operation.UPDATE_PLAN
                    && ("REVISION_CONFLICT".equals(status) || ("INVALID_ZONE".equals(status) && reply.size() == 4)));
        } catch (IOException malformed) {
            return false;
        }
    }

    static final class Request {
        final UUID id;
        final Instant expiresAt;
        final Operation operation;
        final BackupCommand.Update update;
        final BackupArtifact.Reference artifact;
        final String digest;
        final ObjectNode exportOptions;
        final UUID exportAttempt;

        private Request(UUID id, Instant expiresAt, Operation operation, BackupCommand.Update update,
                        BackupArtifact.Reference artifact, String digest, ObjectNode exportOptions, UUID exportAttempt) {
            this.id = id;
            this.expiresAt = expiresAt;
            this.operation = operation;
            this.update = update;
            this.artifact = artifact;
            this.digest = digest;
            this.exportOptions = exportOptions;
            this.exportAttempt = exportAttempt;
        }
    }
}
