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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Matches one authenticated node stream to a pending download. The transport bounds and closes its I/O. */
public final class BackupDownloadBroker implements AutoCloseable {
    private static final int MAX_PENDING = 32;
    private final Map<String, Transfer> pending = new HashMap<>();
    private final Map<String, WaitingDownload> waiting = new HashMap<>();
    private boolean closed;

    public synchronized WaitingDownload awaitDispatch(String taskId, OutputStream destination, long deadline,
                                                       BooleanSupplier authorized) throws IOException {
        if (closed || waiting.size() + pending.size() + waiting.size() >= MAX_PENDING || waiting.containsKey(taskId)
                || deadline - System.nanoTime() <= 0) throw new IOException("Backup download receiver unavailable");
        WaitingDownload download = new WaitingDownload(taskId, Objects.requireNonNull(destination), deadline,
                Objects.requireNonNull(authorized));
        waiting.put(taskId, download);
        return download;
    }

    public synchronized boolean isWaiting(String taskId) {
        WaitingDownload download = waiting.get(taskId);
        return download != null && download.eligible();
    }

    public synchronized boolean bind(MaintenanceDispatch dispatch) {
        if (dispatch.getOperation() != Operation.BACKUP_ARTIFACT_DOWNLOAD) return false;
        WaitingDownload download = waiting.get(dispatch.getTaskId());
        if (download == null || !download.eligible()) return false;
        if (download.bound != null) {
            return download.bound.id.equals(dispatch.getDispatchId())
                    && MessageDigest.isEqual(download.bound.requestDigest, digest(dispatch));
        }
        if (pending.containsKey(dispatch.getDispatchId())) return false;
        Transfer transfer = new Transfer(dispatch, download.destination, download.deadline,
                download::eligible, download.finished);
        pending.put(dispatch.getDispatchId(), transfer);
        download.bound = transfer;
        return true;
    }

    public synchronized boolean activate(String taskId, String dispatchId) {
        WaitingDownload download = waiting.get(taskId);
        Transfer stream = pending.get(dispatchId);
        if (download == null || stream == null || download.bound != stream || !download.eligible()) return false;
        stream.armed = true;
        return true;
    }

    synchronized Transfer reserve(MaintenanceDispatch dispatch, OutputStream destination, long deadline,
                                  BooleanSupplier authorized) throws IOException {
        if (dispatch.getOperation() != Operation.BACKUP_ARTIFACT_DOWNLOAD) {
            throw new IllegalArgumentException("Expected a backup download dispatch");
        }
        String id = dispatch.getDispatchId();
        if (closed || pending.size() + waiting.size() >= MAX_PENDING || pending.containsKey(id)
                || deadline - System.nanoTime() <= 0) throw new IOException("Backup download reservation unavailable");
        Transfer transfer = new Transfer(dispatch, Objects.requireNonNull(destination), deadline,
                Objects.requireNonNull(authorized), new CompletableFuture<>());
        transfer.armed = true;
        pending.put(id, transfer);
        return transfer;
    }

    /** The caller must bind authorization to the current relationship and continuous node lease. */
    public synchronized Transfer reservePreviousPackage(String requestId, String nodeId, long size, byte[] sha256,
                                                         OutputStream destination, long deadline,
                                                         BooleanSupplier authorized) throws IOException {
        byte[] expectedSha256 = sha256.clone();
        byte[] requestDigest = previousPackageDigest(requestId, expectedSha256);
        if (nodeId == null || nodeId.isEmpty() || size <= 0) {
            throw new IllegalArgumentException("Expected a node and positive retained package length");
        }
        if (closed || pending.size() + waiting.size() >= MAX_PENDING || pending.containsKey(requestId)
                || deadline - System.nanoTime() <= 0) throw new IOException("Retained package download unavailable");
        Transfer transfer = new Transfer(requestId, nodeId, size, requestDigest, expectedSha256,
                destination, deadline, authorized, new CompletableFuture<>());
        transfer.armed = true;
        pending.put(requestId, transfer);
        return transfer;
    }

    static byte[] previousPackageDigest(String requestId, byte[] sha256) {
        if (!UUID.fromString(requestId).toString().equals(requestId) || sha256.length != 32) {
            throw new IllegalArgumentException("Expected a retained package request ID and SHA-256");
        }
        MessageDigest digest = sha256();
        digest.update("hr-toolkit-previous-package-v1\n".getBytes(StandardCharsets.UTF_8));
        digest.update(requestId.getBytes(StandardCharsets.US_ASCII));
        return digest.digest(sha256);
    }

    public void receive(String authenticatedNodeId, String dispatchId, InputStream source, BooleanSupplier leaseActive)
            throws IOException {
        Transfer transfer;
        synchronized (this) {
            transfer = pending.get(dispatchId);
        }
        if (transfer == null || !transfer.armed || !transfer.nodeId.equals(authenticatedNodeId)
                || !leaseActive.getAsBoolean() || !transfer.eligible()
                || !transfer.claimed.compareAndSet(false, true)) {
            throw new IOException("Backup download stream refused");
        }
        boolean complete = false;
        try {
            BackupDownloadFrames.relay(source, transfer.destination,
                    transfer.size, transfer.requestDigest, transfer.expectedContentSha256,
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
        return sha256().digest(identity.getBytes(StandardCharsets.UTF_8));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    @Override public void close() {
        List<Transfer> outstanding;
        List<WaitingDownload> waitingDownloads;
        synchronized (this) {
            closed = true;
            outstanding = new ArrayList<>(pending.values());
            pending.clear();
            waitingDownloads = new ArrayList<>(waiting.values());
            waiting.clear();
        }
        outstanding.forEach(Transfer::cancel);
        waitingDownloads.forEach(WaitingDownload::cancel);
    }

    public final class WaitingDownload implements AutoCloseable {
        private final String taskId;
        private final OutputStream destination;
        private final long deadline;
        private final BooleanSupplier authorized;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final CompletableFuture<Boolean> finished = new CompletableFuture<>();
        private Transfer bound;

        private WaitingDownload(String taskId, OutputStream destination, long deadline, BooleanSupplier authorized) {
            this.taskId = taskId;
            this.destination = destination;
            this.deadline = deadline;
            this.authorized = authorized;
        }

        public CompletableFuture<Boolean> completion() { return finished.thenApply(value -> value); }

        private boolean eligible() {
            return !cancelled.get() && !finished.isDone() && deadline - System.nanoTime() > 0 && authorized.getAsBoolean();
        }

        private void cancel() {
            cancelled.set(true);
            finished.complete(false);
        }

        @Override public void close() {
            Transfer stream;
            synchronized (BackupDownloadBroker.this) {
                waiting.remove(taskId, this);
                stream = bound;
            }
            cancel();
            if (stream != null) stream.close();
        }
    }

    public final class Transfer implements AutoCloseable {
        private final String id;
        private final String nodeId;
        private final long size;
        private final byte[] requestDigest;
        private final byte[] expectedContentSha256;
        private final OutputStream destination;
        private final long deadline;
        private final BooleanSupplier authorized;
        private volatile boolean armed;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final CompletableFuture<Boolean> finished;

        private Transfer(MaintenanceDispatch dispatch, OutputStream destination, long deadline,
                         BooleanSupplier authorized, CompletableFuture<Boolean> finished) {
            this(dispatch.getDispatchId(), dispatch.getExecutorNodeId(),
                    dispatch.getUpdate().path("sizeBytes").longValue(), digest(dispatch), null,
                    destination, deadline, authorized, finished);
        }

        private Transfer(String id, String nodeId, long size, byte[] requestDigest, byte[] expectedContentSha256,
                         OutputStream destination, long deadline, BooleanSupplier authorized,
                         CompletableFuture<Boolean> finished) {
            this.id = id;
            this.nodeId = nodeId;
            this.size = size;
            this.requestDigest = requestDigest;
            this.expectedContentSha256 = expectedContentSha256;
            this.destination = Objects.requireNonNull(destination);
            this.deadline = deadline;
            this.authorized = Objects.requireNonNull(authorized);
            this.finished = finished;
        }

        public CompletableFuture<Boolean> completion() { return finished.thenApply(value -> value); }

        private boolean eligible() {
            return !cancelled.get() && deadline - System.nanoTime() > 0 && authorized.getAsBoolean();
        }

        private void cancel() {
            cancelled.set(true);
            finished.complete(false);
        }

        @Override public void close() {
            synchronized (BackupDownloadBroker.this) {
                pending.remove(id, this);
            }
            cancel();
        }
    }
}
