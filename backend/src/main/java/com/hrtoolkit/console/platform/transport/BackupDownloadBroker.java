package com.hrtoolkit.console.platform.transport;

import com.hrtoolkit.console.platform.backupbridge.BackupDownloadFrames;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Matches one authenticated node stream to a pending download. The transport bounds and closes its I/O. */
final class BackupDownloadBroker implements AutoCloseable {
    private static final int MAX_PENDING = 32;
    private final Map<String, Transfer> pending = new HashMap<>();
    private boolean closed;

    synchronized Transfer reserve(MaintenanceDispatch dispatch, OutputStream destination, long deadline,
                                  BooleanSupplier authorized) throws IOException {
        if (dispatch.getOperation() != Operation.BACKUP_ARTIFACT_DOWNLOAD) {
            throw new IllegalArgumentException("Expected a backup download dispatch");
        }
        String id = dispatch.getDispatchId();
        if (closed || pending.size() >= MAX_PENDING || pending.containsKey(id)
                || deadline - System.nanoTime() <= 0) throw new IOException("Backup download reservation unavailable");
        Transfer transfer = new Transfer(dispatch, Objects.requireNonNull(destination), deadline,
                Objects.requireNonNull(authorized));
        pending.put(id, transfer);
        return transfer;
    }

    void receive(String authenticatedNodeId, String dispatchId, InputStream source, BooleanSupplier leaseActive)
            throws IOException {
        Transfer transfer;
        synchronized (this) {
            transfer = pending.get(dispatchId);
        }
        if (transfer == null || !transfer.dispatch.getExecutorNodeId().equals(authenticatedNodeId)
                || !leaseActive.getAsBoolean() || !transfer.eligible()
                || !transfer.claimed.compareAndSet(false, true)) {
            throw new IOException("Backup download stream refused");
        }
        boolean complete = false;
        try {
            BackupDownloadFrames.relay(source, transfer.destination,
                    transfer.dispatch.getUpdate().path("sizeBytes").longValue(), digest(transfer.dispatch),
                    () -> transfer.eligible() && leaseActive.getAsBoolean());
            complete = true;
        } finally {
            transfer.finished.complete(complete);
        }
    }

    static byte[] digest(MaintenanceDispatch dispatch) {
        // Lease sequence may renew during a transfer. Its continuity is checked independently by the transport.
        String identity = String.join("\n", "hr-toolkit-node-download-v1", dispatch.getTaskId(), dispatch.getDispatchId(),
                dispatch.getExecutorNodeId(), Long.toString(dispatch.getExecutorRevision()), dispatch.getExecutorTargetId(),
                dispatch.getResourceId(), dispatch.getCenterEpoch(), dispatch.getScopeFingerprint(),
                dispatch.getUpdate().toString());
        try {
            return MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    @Override public void close() {
        List<Transfer> outstanding;
        synchronized (this) {
            closed = true;
            outstanding = new ArrayList<>(pending.values());
            pending.clear();
        }
        outstanding.forEach(Transfer::cancel);
    }

    final class Transfer implements AutoCloseable {
        private final MaintenanceDispatch dispatch;
        private final OutputStream destination;
        private final long deadline;
        private final BooleanSupplier authorized;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final CompletableFuture<Boolean> finished = new CompletableFuture<>();

        private Transfer(MaintenanceDispatch dispatch, OutputStream destination, long deadline,
                         BooleanSupplier authorized) {
            this.dispatch = dispatch;
            this.destination = destination;
            this.deadline = deadline;
            this.authorized = authorized;
        }

        CompletableFuture<Boolean> completion() { return finished.thenApply(value -> value); }

        private boolean eligible() {
            return !cancelled.get() && deadline - System.nanoTime() > 0 && authorized.getAsBoolean();
        }

        private void cancel() {
            cancelled.set(true);
            finished.complete(false);
        }

        @Override public void close() {
            synchronized (BackupDownloadBroker.this) {
                pending.remove(dispatch.getDispatchId(), this);
            }
            cancel();
        }
    }
}
