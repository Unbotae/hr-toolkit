package com.hrtoolkit.console.platform.backupbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class BackupMailboxLinuxTest {
    private static final Path SETPRIV = Paths.get("/usr/bin/setpriv");
    private static final int GROUP = 61990;
    private static final int MAINTENANCE_UID = 61991;
    private static final int BACKUP_UID = 61992;
    private Path fixture;
    private Path mailbox;
    private Path classes;

    @AfterEach void cleanUp() throws IOException {
        if (fixture == null) return;
        try (Stream<Path> paths = Files.walk(fixture)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    @Test void enforcesRolesAndExchangesBoundedMessages() throws Exception {
        provision();
        assertThrows(IOException.class, () -> new BackupMailbox(mailbox, BackupMailbox.Side.BACKUP));
        run(BACKUP_UID, "initial");
        run(MAINTENANCE_UID, "post-request");
        run(BACKUP_UID, "respond");
        run(MAINTENANCE_UID, "read-response");
    }

    @Test void treatsTornFrameAsAbsentAndAllowsReplacement() throws Exception {
        provision();
        run(MAINTENANCE_UID, "post-request");
        Files.write(mailbox.resolve("response.slot"), new byte[]{72, 66, 77, 49, 0, 0, 0, 1, 42});
        run(BACKUP_UID, "worker-response-empty");
        run(BACKUP_UID, "respond");
        run(MAINTENANCE_UID, "read-response");
    }

    @Test void defersTheWorkerResponseLeaseWhileAReaderHoldsTheDurableFrame() throws Exception {
        provision();
        run(MAINTENANCE_UID, "post-request");
        run(BACKUP_UID, "respond");
        Process reader = start(MAINTENANCE_UID, "hold-response-reader");
        try {
            waitUntilReady(reader);
            run(BACKUP_UID, "worker-response-contended");
        } finally {
            release(reader);
        }
        run(BACKUP_UID, "worker-response-exchange");
        run(MAINTENANCE_UID, "read-replaced-response");
    }

    @Test void deniedHandoffLeavesTheExistingRequestIntact() throws Exception {
        provision();
        run(MAINTENANCE_UID, "post-request");
        run(MAINTENANCE_UID, "reject-ineligible-post");
        run(BACKUP_UID, "respond");
    }

    @Test void refusesSlotSymlinkHardlinkAndGroupWritePermissions() throws Exception {
        provision();
        Path reply = mailbox.resolve("response.slot");
        Files.setAttribute(reply, "unix:mode", 0660);
        run(BACKUP_UID, "reject-layout");
        Files.setAttribute(reply, "unix:mode", 0640);
        Path secondLink = fixture.resolve("extra-link");
        Files.createLink(secondLink, reply);
        run(BACKUP_UID, "reject-layout");
        Files.delete(secondLink);
        Files.delete(reply);
        Files.createSymbolicLink(reply, mailbox.resolve("request.slot"));
        run(BACKUP_UID, "reject-layout");
    }

    @Test void rejectsBindingMismatchAndTrailingContent() throws Exception {
        provision();
        run(BACKUP_UID, "binding");
        Files.write(mailbox.resolve("plan.binding"), (MailboxProbe.DIGEST + "\n\n").getBytes(StandardCharsets.US_ASCII));
        run(BACKUP_UID, "bad-binding");
    }

    @Test void protectsWorkerLockAcrossInstancesAndProcesses() throws Exception {
        provision();
        run(BACKUP_UID, "worker-reentry");
        Process holder = start(BACKUP_UID, "hold-worker");
        try {
            waitUntilReady(holder);
            run(BACKUP_UID, "worker-busy");
        } finally {
            release(holder);
        }
        run(BACKUP_UID, "worker-reentry");
    }

    @Test void returnsPromptlyWhileAnotherProcessHoldsASlot() throws Exception {
        provision();
        Process holder = start(MAINTENANCE_UID, "hold-request");
        try {
            waitUntilReady(holder);
            run(BACKUP_UID, "request-busy");
            run(MAINTENANCE_UID, "write-busy");
        } finally {
            release(holder);
        }
        run(MAINTENANCE_UID, "post-request");
    }

    private void provision() throws Exception {
        assumeTrue("Linux".equals(System.getProperty("os.name")));
        assumeTrue(Files.isExecutable(SETPRIV) && Files.isWritable(Paths.get("/run")));
        assumeTrue(Files.getAttribute(Paths.get("/proc/self"), "unix:uid").equals(0));
        fixture = Files.createTempDirectory(Paths.get("/run"), "hr-backup-mailbox-");
        Files.setAttribute(fixture, "unix:mode", 0755);
        mailbox = Files.createDirectory(fixture.resolve("mailbox"));
        permissions(mailbox, 0, 0750);
        permissions(Files.createFile(mailbox.resolve("request.slot")), MAINTENANCE_UID, 0640);
        permissions(Files.createFile(mailbox.resolve("response.slot")), BACKUP_UID, 0640);
        permissions(Files.createFile(mailbox.resolve("worker.lock")), BACKUP_UID, 0600);
        Path binding = Files.write(mailbox.resolve("plan.binding"),
                (MailboxProbe.DIGEST + "\n").getBytes(StandardCharsets.US_ASCII));
        permissions(binding, 0, 0640);
        classes = Files.createDirectory(fixture.resolve("classes"));
        Path compiledPackage = classes.resolve("com/hrtoolkit/console/platform/backupbridge");
        Files.createDirectories(compiledPackage);
        for (Path directory = compiledPackage; !directory.equals(fixture); directory = directory.getParent()) {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        copyClasses(BackupMailbox.class, "BackupMailbox*.class", compiledPackage);
        copyClasses(MailboxProbe.class, "MailboxProbe*.class", compiledPackage);
    }

    private static void permissions(Path path, int owner, int mode) throws IOException {
        Files.setAttribute(path, "unix:uid", owner);
        Files.setAttribute(path, "unix:gid", GROUP);
        Files.setAttribute(path, "unix:mode", mode);
    }

    private static void copyClasses(Class<?> type, String pattern, Path destination) throws Exception {
        Path classRoot = Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (DirectoryStream<Path> files = Files.newDirectoryStream(
                classRoot.resolve("com/hrtoolkit/console/platform/backupbridge"), pattern)) {
            for (Path source : files) {
                Path copied = Files.copy(source, destination.resolve(source.getFileName()));
                Files.setPosixFilePermissions(copied, PosixFilePermissions.fromString("rw-r--r--"));
            }
        }
    }

    private Process start(int uid, String action) throws IOException {
        return new ProcessBuilder(SETPRIV.toString(), "--reuid", Integer.toString(uid),
                "--regid", Integer.toString(GROUP), "--clear-groups",
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classes.toString(), MailboxProbe.class.getName(), mailbox.toString(),
                uid == BACKUP_UID ? "BACKUP" : "MAINTENANCE", action)
                .directory(fixture.toFile())
                .redirectErrorStream(true)
                .start();
    }

    private void run(int uid, String action) throws Exception {
        Process child = start(uid, action);
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS), "Mailbox probe timed out: " + action);
            try (BufferedReader output = new BufferedReader(
                    new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
                assertEquals(0, child.exitValue(), output.lines().reduce("", (all, line) -> all + "\n" + line));
            }
        } finally {
            child.destroyForcibly();
        }
    }

    private static void waitUntilReady(Process holder) throws Exception {
        CompletableFuture<String> ready = CompletableFuture.supplyAsync(() -> {
            try {
                return new BufferedReader(new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8))
                        .readLine();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        assertEquals("READY", ready.get(15, TimeUnit.SECONDS));
    }

    private static void release(Process holder) throws Exception {
        try {
            holder.getOutputStream().close();
            assertTrue(holder.waitFor(15, TimeUnit.SECONDS), "Mailbox holder did not exit");
            assertEquals(0, holder.exitValue());
        } finally {
            holder.destroyForcibly();
        }
    }
}
