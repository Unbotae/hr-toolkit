package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.backupbridge.BackupMailbox;
import com.hrtoolkit.console.platform.maintenance.BackupTaskPayload;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Exchanges one bounded request with the independent backup account through its provisioned mailbox. */
public final class NodeBackupMailbox {
    static final long MAX_REQUEST_NANOS = TimeUnit.SECONDS.toNanos(90);
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final ChannelOpener opener;
    private final Clock clock;

    public NodeBackupMailbox(Path directory, String binding) {
        this(() -> {
            BackupMailbox mailbox = new BackupMailbox(directory, BackupMailbox.Side.MAINTENANCE);
            mailbox.verifyBinding(binding);
            return new Channel() {
                @Override public boolean postRequest(byte[] bytes, BooleanSupplier authorize) throws IOException {
                    return mailbox.postRequest(bytes, authorize);
                }
                @Override public Optional<byte[]> readResponse() throws IOException {
                    return mailbox.readResponse();
                }
            };
        }, Clock.systemUTC());
    }

    NodeBackupMailbox(ChannelOpener opener, Clock clock) {
        this.opener = Objects.requireNonNull(opener);
        this.clock = Objects.requireNonNull(clock);
    }

    MaintenanceResult exchange(MaintenanceDispatch dispatch, BooleanSupplier authorizeHandoff,
                               BooleanSupplier leaseActive, LongSupplier hardRemaining) {
        Operation operation = dispatch.getOperation();
        if (!operation.isBackup()) throw new IllegalArgumentException("Expected a backup operation");
        boolean[] mayHaveWritten = {false};
        try {
            Channel channel = opener.open();
            long start = System.nanoTime();
            Instant now = clock.instant();
            long budget = Math.min(MAX_REQUEST_NANOS, hardRemaining.getAsLong());
            if (budget <= 0 || !leaseActive.getAsBoolean()) return unavailable(dispatch, false);
            Instant expiry = now.plusNanos(budget);
            ObjectNode parameters = dispatch.getUpdate();
            ObjectNode request = JSON.createObjectNode().put("version", 1).put("requestId", dispatch.getTaskId())
                    .put("expiresAt", expiry.toString()).put("operation", mailboxOperation(operation));
            if (parameters != null) {
                request.set(operation == Operation.BACKUP_ARTIFACT_DELETE ? "artifact" : "update", parameters);
            }
            byte[] bytes = JSON.writeValueAsBytes(request);
            String digest = sha256(bytes);
            LongSupplier remaining = () -> Math.min(budget - (System.nanoTime() - start), hardRemaining.getAsLong());
            if (!channel.postRequest(bytes, () -> {
                if (remaining.getAsLong() <= 0 || !expiry.isAfter(clock.instant()) || !authorizeHandoff.getAsBoolean()) {
                    return false;
                }
                mayHaveWritten[0] = true;
                return true;
            })) return unavailable(dispatch, mayHaveWritten[0]);

            while (remaining.getAsLong() > 0 && leaseActive.getAsBoolean()) {
                Optional<byte[]> raw = channel.readResponse();
                if (remaining.getAsLong() <= 0 || !leaseActive.getAsBoolean()) break;
                if (raw.isPresent()) {
                    JsonNode reply = JSON.readTree(raw.get());
                    if (reply != null && reply.isObject() && dispatch.getTaskId().equals(reply.path("requestId").textValue())
                            && digest.equals(reply.path("requestSha256").textValue())) {
                        return result(dispatch, reply);
                    }
                }
                long wait = Math.min(POLL_NANOS, remaining.getAsLong());
                if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
            // File paths and peer response content stay local.
        }
        return unavailable(dispatch, mayHaveWritten[0]);
    }

    private static MaintenanceResult result(MaintenanceDispatch dispatch, JsonNode reply) {
        Operation operation = dispatch.getOperation();
        JsonNode version = reply.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() != 1) {
            return unavailable(dispatch, true);
        }
        String status = reply.path("status").textValue();
        if ("INVALID_ZONE".equals(status) && operation == Operation.BACKUP_PLAN_UPDATE && reply.size() == 4) {
            return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                    Outcome.FAILED_SAFE, null, Reason.INVALID_ZONE);
        }
        if ("REVISION_CONFLICT".equals(status) && operation == Operation.BACKUP_PLAN_UPDATE && reply.size() == 5) {
            JsonNode revision = reply.path("currentRevision");
            if (revision.isIntegralNumber() && revision.canConvertToLong() && revision.longValue() >= 0) {
                return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                        Outcome.FAILED_SAFE, null, Reason.REVISION_CONFLICT);
            }
        }
        if (operation == Operation.BACKUP_ARTIFACT_DELETE && reply.size() == 4
                && ("ARTIFACT_UNAVAILABLE".equals(status) || "ARTIFACT_BUSY".equals(status))) {
            return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                    Outcome.FAILED_SAFE, null, Reason.valueOf(status));
        }
        if (!"OK".equals(status)) return unavailable(dispatch, true);
        ObjectNode data = ((ObjectNode) reply).deepCopy();
        data.remove(java.util.Arrays.asList("version", "requestId", "requestSha256", "status"));
        data = BackupTaskPayload.success(operation, data);
        if (operation == Operation.BACKUP_PLAN_UPDATE) {
            ObjectNode expected = dispatch.getUpdate();
            long revision = expected.remove("expectedRevision").longValue();
            expected.put("revision", revision + 1);
            if (!expected.equals(data.get("plan"))) return unavailable(dispatch, true);
        }
        if (operation == Operation.BACKUP_ARTIFACT_DELETE
                && !dispatch.getUpdate().path("attemptId").equals(data.path("attemptId"))) {
            return unavailable(dispatch, true);
        }
        return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                Outcome.SUCCEEDED, data, null);
    }

    static MaintenanceResult unavailable(MaintenanceDispatch dispatch, boolean mayHaveWritten) {
        Operation operation = dispatch.getOperation();
        Outcome outcome = mayHaveWritten && operation.isMutation() ? Outcome.UNKNOWN : Outcome.FAILED_SAFE;
        return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), operation, outcome, null, null);
    }

    private static String mailboxOperation(Operation operation) {
        switch (operation) {
            case BACKUP_PLAN_READ: return "READ_PLAN";
            case BACKUP_PLAN_UPDATE: return "UPDATE_PLAN";
            case BACKUP_HISTORY: return "LIST_HISTORY";
            case BACKUP_ARTIFACT_DELETE: return "DELETE_ARTIFACT";
            default: throw new IllegalArgumentException("Expected a backup operation");
        }
    }

    private static String sha256(byte[] input) {
        try {
            StringBuilder encoded = new StringBuilder(64);
            for (byte value : MessageDigest.getInstance("SHA-256").digest(input)) {
                encoded.append(Character.forDigit((value & 0xff) >>> 4, 16));
                encoded.append(Character.forDigit(value & 0xf, 16));
            }
            return encoded.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    interface ChannelOpener {
        Channel open() throws IOException;
    }

    interface Channel {
        boolean postRequest(byte[] bytes, BooleanSupplier authorize) throws IOException;
        Optional<byte[]> readResponse() throws IOException;
    }
}
