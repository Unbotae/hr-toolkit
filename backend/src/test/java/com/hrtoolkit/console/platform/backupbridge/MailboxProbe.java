package com.hrtoolkit.console.platform.backupbridge;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

final class MailboxProbe {
    static final String DIGEST = "38b9bedbb8477bfe0a14096076c234bbdb847e48134c603678556e0f46b8444b";

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args[0]);
        BackupMailbox.Side side = BackupMailbox.Side.valueOf(args[1]);
        String action = args[2];
        if ("reject-layout".equals(action)) {
            expectFailure(() -> new BackupMailbox(root, side));
            return;
        }
        BackupMailbox mailbox = new BackupMailbox(root, side);
        switch (action) {
            case "initial":
                mailbox.verifyBinding(DIGEST);
                require(!mailbox.readRequest().isPresent() && !mailbox.readResponse().isPresent());
                expectFailure(() -> mailbox.postRequest(new byte[1]));
                break;
            case "post-request":
                expectFailure(() -> mailbox.readRequest());
                expectFailure(() -> mailbox.postResponse(new byte[1]));
                expectFailure(() -> mailbox.tryAcquireWorker());
                expectFailure(() -> mailbox.postRequest(new byte[8193]));
                mailbox.postRequest(bytes(8192));
                break;
            case "reject-ineligible-post":
                require(!mailbox.postRequest(bytes(5), () -> false));
                break;
            case "respond":
                require(Arrays.equals(bytes(8192), mailbox.readRequest().get()));
                require(!mailbox.readResponse().isPresent());
                expectFailure(() -> mailbox.postResponse(new byte[65537]));
                mailbox.postResponse(bytes(65536));
                require(Arrays.equals(bytes(65536), mailbox.readResponse().get()));
                break;
            case "read-response":
                require(Arrays.equals(bytes(65536), mailbox.readResponse().get()));
                break;
            case "hold-response-reader":
                try (FileChannel channel = FileChannel.open(root.resolve("response.slot"), StandardOpenOption.READ);
                        FileLock lock = channel.tryLock(0, Long.MAX_VALUE, true)) {
                    require(lock != null);
                    hold();
                }
                break;
            case "worker-response-contended":
                require(Arrays.equals(bytes(65536), mailbox.readResponse().get()));
                require(!mailbox.tryAcquireWorkerResponse().isPresent());
                break;
            case "worker-response-empty":
                try (BackupMailbox.WorkerResponseLease lease = mailbox.tryAcquireWorkerResponse().get()) {
                    require(!lease.read().isPresent());
                }
                break;
            case "worker-response-exchange":
                try (BackupMailbox.WorkerResponseLease lease = mailbox.tryAcquireWorkerResponse().get()) {
                    require(Arrays.equals(bytes(65536), lease.read().get()));
                    expectFailure(() -> lease.post(new byte[65537]));
                    require(Arrays.equals(bytes(65536), lease.read().get()));
                    lease.post(bytes(31));
                    require(Arrays.equals(bytes(31), lease.read().get()));
                }
                break;
            case "read-replaced-response":
                require(Arrays.equals(bytes(31), mailbox.readResponse().get()));
                break;
            case "binding":
                mailbox.verifyBinding(DIGEST);
                expectFailure(() -> mailbox.verifyBinding(DIGEST.replace('3', '4')));
                break;
            case "bad-binding":
                expectFailure(() -> mailbox.verifyBinding(DIGEST));
                break;
            case "worker-reentry":
                try (BackupMailbox.WorkerLease lease = mailbox.tryAcquireWorker().get()) {
                    require(!new BackupMailbox(root, side).tryAcquireWorker().isPresent());
                }
                try (BackupMailbox.WorkerLease lease = mailbox.tryAcquireWorker().get()) {
                    require(lease != null);
                }
                break;
            case "hold-worker":
                try (BackupMailbox.WorkerLease lease = mailbox.tryAcquireWorker().get()) {
                    hold();
                }
                break;
            case "worker-busy":
                require(!mailbox.tryAcquireWorker().isPresent());
                break;
            case "hold-request":
                try (FileChannel channel = FileChannel.open(root.resolve("request.slot"), StandardOpenOption.WRITE);
                        FileLock lock = channel.tryLock()) {
                    require(lock != null);
                    hold();
                }
                break;
            case "request-busy":
                require(!mailbox.readRequest().isPresent());
                break;
            case "write-busy":
                expectFailure(() -> mailbox.postRequest(bytes(1)));
                break;
            default:
                throw new AssertionError(action);
        }
    }

    private static byte[] bytes(int length) {
        byte[] payload = new byte[length];
        Arrays.fill(payload, (byte) 0xa5);
        return payload;
    }

    private static void hold() throws IOException {
        System.out.println("READY");
        System.out.flush();
        System.in.read();
    }

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected mailbox result");
    }

    private static void expectFailure(IoOperation operation) throws IOException {
        try {
            operation.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected mailbox operation to fail");
    }

    interface IoOperation {
        void run() throws IOException;
    }
}
