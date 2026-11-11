package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.backupbridge.BackupMailbox;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/** Applies a bounded local management request using the backup identity. */
final class BackupManagementWorker {
    enum Operation { READ_PLAN, UPDATE_PLAN, LIST_HISTORY }

    private BackupManagementWorker() { }

    static void poll(BackupMailbox mailbox, ScheduledBackupStore schedule, IndependentBackupPlan plan, Clock clock)
            throws IOException {
        mailbox.verifyBinding(digest(plan.mailboxIdentity().getBytes(StandardCharsets.UTF_8)));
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
            Optional<byte[]> previous = mailbox.readResponse();
            if (previous.isPresent() && isCompletedReply(previous.get(), request)) return;
            if (!request.expiresAt.isAfter(clock.instant())) return;
            ObjectNode response = respond(request, schedule, plan, clock);
            mailbox.postResponse(IndependentBackupPlan.JSON.writeValueAsBytes(response));
        }
    }

    static Request parse(byte[] payload, Instant now) throws IOException {
        if (payload.length == 0 || payload.length > 8192) throw new IllegalArgumentException("Invalid request size");
        String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
        JsonNode data = IndependentBackupPlan.object(json, Arrays.asList(
                "version", "requestId", "expiresAt", "operation", "update"));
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
        if (data.has("update") != updating) throw new IllegalArgumentException("Unexpected management request payload");
        BackupCommand.Update update = null;
        if (updating) {
            try {
                update = BackupCommand.parseManagementUpdate(data.get("update"));
            } catch (BackupCommand.InvalidZoneException unavailableZone) {
                // The request has an identifiable update and can receive a bound refusal before any schedule access.
            }
        }
        return new Request(id, expiry, operation, update, digest(payload));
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
            return reply.path("version").isIntegralNumber() && reply.path("version").canConvertToInt()
                    && reply.path("version").intValue() == 1
                    && request.id.toString().equals(reply.path("requestId").textValue())
                    && request.digest.equals(reply.path("requestSha256").textValue())
                    && ("OK".equals(status) || (request.operation == Operation.UPDATE_PLAN
                        && ("REVISION_CONFLICT".equals(status) || ("INVALID_ZONE".equals(status) && reply.size() == 4))));
        } catch (IOException malformed) {
            return false;
        }
    }

    private static String digest(byte[] input) {
        byte[] hash;
        try {
            hash = MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
        StringBuilder encoded = new StringBuilder(64);
        for (byte value : hash) {
            encoded.append(Character.forDigit((value & 0xf0) >>> 4, 16));
            encoded.append(Character.forDigit(value & 0xf, 16));
        }
        return encoded.toString();
    }

    static final class Request {
        final UUID id;
        final Instant expiresAt;
        final Operation operation;
        final BackupCommand.Update update;
        final String digest;

        private Request(UUID id, Instant expiresAt, Operation operation, BackupCommand.Update update, String digest) {
            this.id = id;
            this.expiresAt = expiresAt;
            this.operation = operation;
            this.update = update;
            this.digest = digest;
        }
    }
}
