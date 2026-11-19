package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.backupbridge.BackupDownloadFrames;
import com.hrtoolkit.console.platform.backupbridge.BackupMailbox;
import com.hrtoolkit.console.platform.backupbridge.LocalBackupStream;
import com.hrtoolkit.console.platform.maintenance.BackupRecoveryEvidence;
import com.hrtoolkit.console.platform.maintenance.BackupTaskPayload;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final AtomicBoolean busy = new AtomicBoolean();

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
                @Override public DownloadListener listenForDownload(byte[] digest, long deadline, BooleanSupplier eligible)
                        throws IOException {
                    LocalBackupStream.Receiver receiver = mailbox.listenForDownload(digest, deadline, eligible);
                    return new DownloadListener() {
                        @Override public void relay(OutputStream destination, long size) throws IOException {
                            try (LocalBackupStream stream = receiver.accept()) {
                                BackupDownloadFrames.relay(stream.input(), destination, size, digest, eligible);
                            }
                        }

                        @Override public void close() { receiver.close(); }
                    };
                }
                @Override public Optional<byte[]> readRequestForVerification() throws IOException {
                    return mailbox.readRequestForVerification();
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
        if (!operation.isBackup() || operation == Operation.BACKUP_ARTIFACT_DOWNLOAD) {
            throw new IllegalArgumentException("Expected a JSON backup operation");
        }
        if (!busy.compareAndSet(false, true)) return unavailable(dispatch, false);
        boolean[] mayHaveWritten = {false};
        try {
            Channel channel = opener.open();
            long start = System.nanoTime();
            Instant now = clock.instant();
            long budget = Math.min(MAX_REQUEST_NANOS, hardRemaining.getAsLong());
            if (budget <= 0 || !leaseActive.getAsBoolean()) return unavailable(dispatch, false);
            Instant expiry = now.plusNanos(budget);
            byte[] bytes = requestBytes(dispatch, expiry);
            String digest = BackupRecoveryEvidence.digest(bytes);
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
                    if (matchesReply(reply, dispatch, digest)) {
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
        } finally {
            busy.set(false);
        }
        return unavailable(dispatch, mayHaveWritten[0]);
    }

    /** Streams a trusted history entry using a sink that enforces its own I/O deadline. */
    void download(String requestId, JsonNode reference, long size, OutputStream destination,
                  BooleanSupplier authorizeHandoff, BooleanSupplier leaseActive, LongSupplier hardRemaining)
            throws IOException {
        if (!UUID.fromString(requestId).toString().equals(requestId) || size <= 0) {
            throw new IllegalArgumentException("Invalid backup download request");
        }
        ObjectNode artifact = BackupTaskPayload.artifact(reference);
        Objects.requireNonNull(destination);
        if (!busy.compareAndSet(false, true)) throw new IOException("Backup mailbox is busy");
        try {
            long start = System.nanoTime();
            long budget = Math.min(MAX_REQUEST_NANOS, hardRemaining.getAsLong());
            if (budget <= 0 || !leaseActive.getAsBoolean()) throw new IOException("Backup download expired");
            Instant expiry = clock.instant().plusNanos(budget);
            long deadline = start + budget;
            BooleanSupplier active = () -> deadline - System.nanoTime() > 0 && hardRemaining.getAsLong() > 0
                    && expiry.isAfter(clock.instant()) && leaseActive.getAsBoolean();
            ObjectNode request = JSON.createObjectNode().put("version", 1).put("requestId", requestId)
                    .put("expiresAt", expiry.toString()).put("operation", "DOWNLOAD_ARTIFACT");
            request.set("artifact", artifact);
            byte[] bytes = JSON.writeValueAsBytes(request);
            byte[] digest;
            try {
                digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            } catch (java.security.NoSuchAlgorithmException unavailable) {
                throw new IllegalStateException("SHA-256 is unavailable", unavailable);
            }
            Channel channel = opener.open();
            try (DownloadListener listener = channel.listenForDownload(digest, deadline, active)) {
                if (!channel.postRequest(bytes, () -> active.getAsBoolean() && authorizeHandoff.getAsBoolean())) {
                    throw new IOException("Backup download handoff refused");
                }
                listener.relay(destination, size);
            }
        } finally {
            busy.set(false);
        }
    }

    /** The caller holds the stopped node's work-directory lock and matched the accepted scope. */
    public Optional<ObjectNode> verifyExpiredMutation(MaintenanceDispatch dispatch) throws IOException {
        if (!dispatch.getOperation().isMutation()) return Optional.empty();
        Channel channel = opener.open();
        Optional<byte[]> request = channel.readRequestForVerification();
        if (!request.isPresent()) return Optional.empty();
        try {
            JsonNode saved = JSON.readTree(request.get());
            if (saved == null || !saved.path("expiresAt").isTextual()) return Optional.empty();
            Instant expiry = Instant.parse(saved.path("expiresAt").textValue());
            if (expiry.isAfter(clock.instant()) || !MessageDigest.isEqual(request.get(), requestBytes(dispatch, expiry))) {
                return Optional.empty();
            }
            Optional<byte[]> rawReply = channel.readResponse();
            if (!rawReply.isPresent()) return Optional.empty();
            JsonNode reply = JSON.readTree(rawReply.get());
            String digest = BackupRecoveryEvidence.digest(request.get());
            if (!matchesReply(reply, dispatch, digest)) return Optional.empty();
            MaintenanceResult terminal = result(dispatch, reply);
            if (terminal.getOutcome() != Outcome.SUCCEEDED) return Optional.empty();
            return Optional.of(BackupRecoveryEvidence.fromNode(dispatch, expiry, digest, terminal));
        } catch (IllegalArgumentException | DateTimeException | com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return Optional.empty();
        }
    }

    private static byte[] requestBytes(MaintenanceDispatch dispatch, Instant expiry) {
        return BackupTaskPayload.mailboxRequest(dispatch.getOperation(), dispatch.getTaskId(), expiry, dispatch.getUpdate())
                .toString().getBytes(StandardCharsets.UTF_8);
    }

    private static boolean matchesReply(JsonNode reply, MaintenanceDispatch dispatch, String digest) {
        return reply != null && reply.isObject() && dispatch.getTaskId().equals(reply.path("requestId").textValue())
                && digest.equals(reply.path("requestSha256").textValue());
    }

    private static MaintenanceResult result(MaintenanceDispatch dispatch, JsonNode reply) {
        Operation operation = dispatch.getOperation();
        JsonNode version = reply.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() != 1) {
            return unavailable(dispatch, true);
        }
        String status = reply.path("status").textValue();
        if (operation.isBackupExport()) return exportResult(dispatch, reply, status);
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
            ObjectNode actual = ((ObjectNode) data.get("plan")).deepCopy();
            if (!expected.has("retentionCopies")) actual.remove("retentionCopies");
            if (!expected.has("dmOptions")) actual.remove("dmOptions");
            if (!expected.equals(actual)) return unavailable(dispatch, true);
        }
        if (operation == Operation.BACKUP_ARTIFACT_DELETE
                && !dispatch.getUpdate().path("attemptId").equals(data.path("attemptId"))) {
            return unavailable(dispatch, true);
        }
        return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                Outcome.SUCCEEDED, data, null);
    }

    private static MaintenanceResult exportResult(MaintenanceDispatch dispatch, JsonNode reply, String status) {
        Operation operation = dispatch.getOperation();
        ObjectNode data = JSON.createObjectNode().put("exportState", status);
        data.set("attemptId", reply.path("attemptId"));
        if (reply.size() != 5 || !BackupTaskPayload.matchesExport(operation, dispatch.getTaskId(), dispatch.getUpdate(), data)) {
            return unavailable(dispatch, true);
        }
        if (operation == Operation.BACKUP_EXPORT_START && ("TARGET_BUSY".equals(status) || "UNAVAILABLE".equals(status))) {
            return unavailable(dispatch, false);
        }
        return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                Outcome.SUCCEEDED, BackupTaskPayload.success(operation, data), null);
    }

    static MaintenanceResult unavailable(MaintenanceDispatch dispatch, boolean mayHaveWritten) {
        Operation operation = dispatch.getOperation();
        Outcome outcome = mayHaveWritten && operation.isMutation() ? Outcome.UNKNOWN : Outcome.FAILED_SAFE;
        return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), operation, outcome, null, null);
    }

    interface ChannelOpener {
        Channel open() throws IOException;
    }

    interface DownloadListener extends Closeable {
        void relay(OutputStream destination, long size) throws IOException;
    }

    interface Channel {
        default DownloadListener listenForDownload(byte[] digest, long deadline, BooleanSupplier eligible)
                throws IOException {
            throw new IOException("Backup download listener unavailable");
        }
        boolean postRequest(byte[] bytes, BooleanSupplier authorize) throws IOException;
        Optional<byte[]> readResponse() throws IOException;
        default Optional<byte[]> readRequestForVerification() throws IOException { return Optional.empty(); }
    }
}
