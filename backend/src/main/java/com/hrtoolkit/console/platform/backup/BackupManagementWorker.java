package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.backupbridge.BackupMailbox;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/** Applies a bounded local management request using the backup identity. */
final class BackupManagementWorker {
    enum Operation { READ_PLAN, UPDATE_PLAN, LIST_HISTORY, DELETE_ARTIFACT }

    private BackupManagementWorker() { }

    static void poll(BackupMailbox mailbox, ScheduledBackupStore schedule, IndependentBackupPlan plan, Clock clock)
            throws IOException {
        mailbox.verifyBinding(BackupFiles.sha256(plan.mailboxIdentity().getBytes(StandardCharsets.UTF_8)));
        Optional<BackupMailbox.WorkerLease> available = mailbox.tryAcquireWorker();
        if (!available.isPresent()) return;
        try (BackupMailbox.WorkerLease ignored = available.get()) {
            Optional<byte[]> raw = mailbox.readRequest();
            if (!raw.isPresent()) return;
            Request request;
            try {
                request = parse(raw.get(), clock.instant());
            } catch (IllegalArgumentException | IOException malformed) {
                // No trustworthy request ID to answer and no action is permitted.
                return;
            }
            if (request.operation == Operation.DELETE_ARTIFACT) {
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
                "version", "requestId", "expiresAt", "operation", "update", "artifact"));
        JsonNode version = data.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() != 1) {
            throw new IllegalArgumentException("Invalid management protocol version");
        }
        String idText = IndependentBackupPlan.text(data, "requestId");
        UUID id = UUID.fromString(idText);
        if (!id.toString().equals(idText)) throw new IllegalArgumentException("Noncanonical management request ID");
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
        boolean deleting = operation == Operation.DELETE_ARTIFACT;
        if (data.has("update") != updating || data.has("artifact") != deleting) {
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
        BackupArtifact.Reference artifact = deleting ? BackupArtifact.Reference.parse(data.get("artifact")) : null;
        return new Request(id, expiry, operation, update, artifact, BackupFiles.sha256(payload));
    }

    static ObjectNode respond(Request request, ScheduledBackupStore schedule, IndependentBackupPlan plan, Clock clock) {
        ObjectNode response = reply(request, "OK");
        try {
            switch (request.operation) {
                case READ_PLAN:
                    response.set("plan", scheduleView(schedule.read()));
                    break;
                case UPDATE_PLAN:
                    BackupCommand.Update update = request.update;
                    if (update == null) return reply(request, "INVALID_ZONE");
                    response.set("plan", scheduleView(schedule.replaceForRequest(request.id, update.expectedRevision,
                            update.enabled, update.zone, update.time, () -> request.expiresAt.isAfter(clock.instant()))));
                    break;
                case LIST_HISTORY:
                    response.set("attempts", BackupCatalogue.list(plan));
                    response.put("limit", 30);
                    break;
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

    static ObjectNode scheduleView(ScheduledBackupStore.Snapshot schedule) {
        return IndependentBackupPlan.JSON.createObjectNode().put("revision", schedule.revision)
                .put("enabled", schedule.enabled).put("zone", schedule.zone.getId()).put("time", schedule.time.toString());
    }

    static ObjectNode reply(Request request, String status) {
        return IndependentBackupPlan.JSON.createObjectNode().put("version", 1).put("requestId", request.id.toString())
                .put("requestSha256", request.digest).put("status", status);
    }

    static boolean isCompletedReply(byte[] payload, Request request) {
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

        private Request(UUID id, Instant expiresAt, Operation operation, BackupCommand.Update update,
                        BackupArtifact.Reference artifact, String digest) {
            this.id = id;
            this.expiresAt = expiresAt;
            this.operation = operation;
            this.update = update;
            this.artifact = artifact;
            this.digest = digest;
        }
    }
}
