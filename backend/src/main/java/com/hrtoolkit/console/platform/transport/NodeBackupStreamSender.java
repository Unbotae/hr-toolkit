package com.hrtoolkit.console.platform.transport;

import com.hrtoolkit.console.platform.backupbridge.BackupDownloadFrames;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Maintenance-only node sender for backup file streams. */
final class NodeBackupStreamSender implements AutoCloseable {
    private final NodeConnector connector;
    private final URL origin;
    private final String nodeId;
    private final String bearerToken;
    private final SSLSocketFactory pinnedSockets;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<SSLSocket> active = new AtomicReference<>();
    private final ScheduledThreadPoolExecutor watchdogExecutor = new ScheduledThreadPoolExecutor(1, work -> {
        Thread thread = new Thread(work, "node-backup-stream-timeout");
        thread.setDaemon(true);
        return thread;
    });

    NodeBackupStreamSender(NodeConnector connector) {
        this.connector = connector;
        this.origin = connector.machineOrigin();
        this.nodeId = connector.nodeId();
        this.bearerToken = connector.machineAuthorization();
        this.pinnedSockets = connector.machineSockets();
        watchdogExecutor.setRemoveOnCancelPolicy(true);
    }

    @FunctionalInterface
    interface BackupProducer {
        boolean writeTo(OutputStream stream) throws IOException, java.sql.SQLException;
    }

    /** Uses the pinned machine origin and a bounded, cancellable connection for a single accepted dispatch. */
    boolean send(MaintenanceDispatch dispatch, LongSupplier remainingNanos, BackupProducer producer)
            throws java.sql.SQLException {
        NodeConnector.LeaseReceipt expected = connector.currentLeaseReceipt().orElse(null);
        if (expected == null || dispatch.getOperation() != Operation.BACKUP_ARTIFACT_DOWNLOAD
                || !nodeId.equals(dispatch.getExecutorNodeId()) || !expected.centerEpoch.equals(dispatch.getCenterEpoch())
                || dispatch.getLeaseGeneration() != expected.lease.getGeneration()) return false;
        return send(dispatch.getDispatchId(), dispatch.getUpdate().path("sizeBytes").longValue(),
                BackupDownloadBroker.digest(dispatch), expected, remainingNanos, producer);
    }

    boolean sendPreviousPackage(String requestId, long size, byte[] sha256, NodeConnector.LeaseReceipt expected,
                                LongSupplier remainingNanos, BackupProducer producer) throws java.sql.SQLException {
        return send(requestId, size, BackupDownloadBroker.previousPackageDigest(requestId, sha256),
                expected, remainingNanos, producer);
    }

    private boolean send(String requestId, long size, byte[] requestDigest, NodeConnector.LeaseReceipt expected,
                         LongSupplier remainingNanos, BackupProducer producer) throws java.sql.SQLException {
        long budget = Math.min(TimeUnit.SECONDS.toNanos(90), remainingNanos.getAsLong());
        if (expected == null || expected.serverLeaseId == null || budget <= 0
                || !nodeId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || closed.get()) return false;
        long deadline = System.nanoTime() + budget;
        BooleanSupplier eligible = () -> !closed.get() && deadline - System.nanoTime() > 0 && remainingNanos.getAsLong() > 0
                && connector.isContinuous(expected);
        try (SSLSocket socket = (SSLSocket) pinnedSockets.createSocket()) {
            if (!active.compareAndSet(null, socket)) return false;
            try {
                if (!eligible.getAsBoolean()) return false;
                return upload(socket, requestId, size, requestDigest, expected, producer, eligible);
            } finally {
                active.compareAndSet(socket, null);
            }
        } catch (IOException | java.util.concurrent.RejectedExecutionException unavailable) {
            return false;
        }
    }

    private boolean upload(SSLSocket socket, String requestId, long size, byte[] requestDigest,
                           NodeConnector.LeaseReceipt expected, BackupProducer producer, BooleanSupplier eligible)
            throws IOException, java.sql.SQLException {
        java.util.concurrent.ScheduledFuture<?> watchdog = watchdogExecutor.scheduleWithFixedDelay(() -> {
            if (!eligible.getAsBoolean()) closeSocket(socket);
        }, 0, 100, TimeUnit.MILLISECONDS);
        try {
            int port = origin.getPort() < 0 ? origin.getDefaultPort() : origin.getPort();
            socket.connect(new InetSocketAddress(origin.getHost(), port), NodeConnector.IO_TIMEOUT_MILLIS);
            socket.setEnabledProtocols(new String[]{"TLSv1.2"});
            socket.setSoTimeout(NodeConnector.IO_TIMEOUT_MILLIS);
            socket.startHandshake();
            if (!eligible.getAsBoolean()) return false;
            OutputStream wire = new BufferedOutputStream(socket.getOutputStream(), 8192);
            String headers = "POST " + MachineBackupStream.PATH + " HTTP/1.1\r\nHost: "
                    + origin.getAuthority() + "\r\nConnection: close\r\nTransfer-Encoding: chunked"
                    + "\r\nAuthorization: " + bearerToken + "\r\nX-HR-Node: " + nodeId
                    + "\r\nX-HR-Center-Epoch: " + expected.centerEpoch + "\r\nX-HR-Lease: " + expected.serverLeaseId
                    + "\r\nX-HR-Dispatch: " + requestId + "\r\n\r\n";
            wire.write(headers.getBytes(StandardCharsets.US_ASCII));
            wire.flush();
            OutputStream chunks = new OutputStream() {
                @Override public void write(int value) throws IOException {
                    write(new byte[]{(byte) value}, 0, 1);
                }

                @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (length == 0) return;
                    wire.write((Integer.toHexString(length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                    wire.write(bytes, offset, length);
                    wire.write('\r');
                    wire.write('\n');
                }

                @Override public void flush() throws IOException { wire.flush(); }
            };
            BackupDownloadFrames.Writer frames = new BackupDownloadFrames.Writer(chunks, size, requestDigest, eligible);
            if (!producer.writeTo(frames) || !eligible.getAsBoolean()) return false;
            frames.finish();
            wire.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            wire.flush();
            InputStream response = new BufferedInputStream(socket.getInputStream());
            byte[] success = "HTTP/1.1 200 ".getBytes(StandardCharsets.US_ASCII);
            for (byte value : success) if (response.read() != (value & 0xff)) return false;
            return eligible.getAsBoolean();
        } finally {
            watchdog.cancel(false);
        }
    }

    @Override public void close() {
        closed.set(true);
        SSLSocket socket = active.get();
        if (socket != null) closeSocket(socket);
        watchdogExecutor.shutdownNow();
    }

    private static void closeSocket(SSLSocket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }
}
