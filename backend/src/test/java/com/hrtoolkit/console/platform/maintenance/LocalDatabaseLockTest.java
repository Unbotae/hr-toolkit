package com.hrtoolkit.console.platform.maintenance;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LocalDatabaseLockTest {
    private static final int PORT = 5236;
    private static final String SCHEMA = "GD";
    private static final int BACKUP_UID = 65534;

    @TempDir
    Path tempDir;
    private Path registry;
    private Path target;
    private Path state;
    private Path lockFile;

    @AfterEach
    void cleanRegistry() throws IOException {
        if (registry == null) return;
        try (Stream<Path> files = Files.walk(registry)) {
            Iterator<Path> paths = files.sorted(Comparator.reverseOrder()).iterator();
            while (paths.hasNext()) Files.delete(paths.next());
        }
    }

    @Test
    void mysqlBackupAndUpgradeShareOneCaseFoldedLockKeySeparateFromDameng() {
        LocalDatabaseLock.Engine mysql = LocalDatabaseLock.Engine.MYSQL;
        assertThat(LocalDatabaseLock.targetName(mysql, 3306, "Hr_Work"))
                .isEqualTo(LocalDatabaseLock.targetName(mysql, 3306, "hr_work"))
                .isEqualTo("mysql-3306-HR_WORK");
        assertThat(LocalDatabaseLock.targetName(mysql, 3307, "Hr_Work")).isNotEqualTo("mysql-3306-HR_WORK");
        assertThat(LocalDatabaseLock.targetName(LocalDatabaseLock.Engine.DM, 3306, "Hr_Work")).isEqualTo("dm-3306-HR_WORK");
        for (String invalid : new String[]{"--help", "../hr", "hr/work", "hr work", "x" + new String(new char[64]).replace('\0', 'a')}) {
            assertThatIllegalArgumentException().isThrownBy(() -> LocalDatabaseLock.targetName(mysql, 3306, invalid));
        }
    }
    @Test
    void rejectsAmbiguousRootsAndInvalidTargetNamesBeforeResolving() {
        assertThatIllegalArgumentException().isThrownBy(() -> new LocalDatabaseLock(Paths.get("registry")));
        assertThatIllegalArgumentException().isThrownBy(() -> new LocalDatabaseLock(tempDir.resolve("../registry")));

        LocalDatabaseLock lock = new LocalDatabaseLock(tempDir);
        assertThatIllegalArgumentException().isThrownBy(() -> lock.tryAcquire(0, SCHEMA));
        assertThatIllegalArgumentException().isThrownBy(() -> lock.tryAcquire(65536, SCHEMA));
        assertThatIllegalArgumentException().isThrownBy(() -> lock.tryAcquire(PORT, "../GD"));
        assertThatIllegalArgumentException().isThrownBy(() -> lock.tryAcquire(PORT, "GD "));
        assertThatIllegalArgumentException().isThrownBy(() -> lock.tryAcquire(PORT, "ß"));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void failsClosedOnAFileSystemWithoutUnixOwnership() {
        LocalDatabaseLock lock = new LocalDatabaseLock(tempDir);
        assertThatThrownBy(() -> lock.verifyTarget(PORT, SCHEMA)).isInstanceOf(IOException.class);
        assertThat(Files.exists(tempDir.resolve("dm-5236-GD"))).isFalse();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void excludesOtherJvmProcessesAfterSameJvmContentionAndReleasesOnClose() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        lock.verifyTarget(PORT, SCHEMA);

        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, "gd").get()) {
            assertThat(lease.pendingMarker()).isEqualTo(state.resolve("backup.pending.json"));
            assertThat(new LocalDatabaseLock(registry).tryAcquire(PORT, SCHEMA)).isEmpty();
            assertThat(runChild()).isEqualTo(2);
        }
        assertThat(runChild()).isEqualTo(0);
        assertThat(Files.isRegularFile(lockFile)).isTrue();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void preventsASecondAcquisitionFromBeingReleasedByClosingAnOldLease() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        LocalDatabaseLock.Lease first = lock.tryAcquire(PORT, SCHEMA).get();
        first.close();

        try (LocalDatabaseLock.Lease second = lock.tryAcquire(PORT, SCHEMA).get()) {
            first.close();
            assertThat(lock.tryAcquire(PORT, SCHEMA)).isEmpty();
            assertThat(runChild()).isEqualTo(2);
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void treatsEveryMarkerTypeAndAnUnavailableStateDirectoryAsPending() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, SCHEMA).get()) {
            Path marker = lease.pendingMarker();
            assertThat(lease.hasPending()).isFalse();

            Files.createFile(marker);
            assertThat(lease.hasPending()).isTrue();
            Files.delete(marker);
            assertThat(lease.hasPending()).isFalse();

            Files.createSymbolicLink(marker, Paths.get("missing"));
            assertThat(lease.hasPending()).isTrue();
            Files.delete(marker);
            Files.createDirectory(marker);
            assertThat(lease.hasPending()).isTrue();
            Files.delete(marker);
            Files.delete(state);
            assertThat(lease.hasPending()).isTrue();
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void blocksOtherOperationsAfterAnUpgradeReleasesItsProcessLockWithoutFinishing() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        Path upgrade = Files.createDirectory(target.resolve("upgrade-state"));
        Files.setAttribute(upgrade, "unix:uid", 65533);
        setMode(upgrade, 02750);

        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, SCHEMA).get()) {
            assertThat(lease.hasPending()).isFalse();
            Files.createFile(upgrade.resolve("upgrade.pending.json"));
        }
        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, SCHEMA).get()) {
            assertThat(lease.hasPending()).isTrue();
            Files.delete(upgrade.resolve("upgrade.pending.json"));
            assertThat(lease.hasPending()).isFalse();
            Files.delete(upgrade);
            assertThat(lease.hasPending()).isTrue();
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void recordsUpgradeBeforeWorkAndClearsOnlyAfterConfirmedCompletion() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        Path upgrade = Files.createDirectory(target.resolve("upgrade-state"));
        Files.setAttribute(upgrade, "unix:uid", 65533);
        setMode(upgrade, 0750);
        Path marker = upgrade.resolve("upgrade.pending.json");
        UUID task = UUID.randomUUID();

        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, SCHEMA).get()) {
            String result = lease.runUpgradeProcess(task, new ProcessBuilder("/bin/true").inheritIO(), exit -> {
                assertThat(exit).isZero();
                assertThat(lease.hasPending()).isTrue();
                assertThat(new String(Files.readAllBytes(marker), java.nio.charset.StandardCharsets.UTF_8))
                        .contains(task.toString());
                assertThat(lock.tryAcquire(PORT, SCHEMA)).isEmpty();
                return "durable result";
            });
            assertThat(result).isEqualTo("durable result");
            assertThat(lease.hasPending()).isFalse();

            assertThatThrownBy(() -> lease.runUpgradeProcess(task, new ProcessBuilder("/bin/false").inheritIO(), exit -> {
                assertThat(exit).isEqualTo(1);
                throw new IOException("No confirmed result");
            })).hasMessage("No confirmed result");
        }
        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, SCHEMA).get()) {
            assertThat(lease.hasPending()).isTrue();
            assertThatThrownBy(() -> lease.runUpgradeProcess(UUID.randomUUID(),
                    new ProcessBuilder("/bin/true").inheritIO(), exit -> {
                throw new AssertionError("Must not run");
            })).isInstanceOf(IOException.class);
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void interruptedWaitKeepsTheLeaseUntilTheChildExitsAndTheResultIsRecorded() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        Path upgrade = Files.createDirectory(target.resolve("upgrade-state"));
        Files.setAttribute(upgrade, "unix:uid", 65533);
        setMode(upgrade, 0750);
        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, SCHEMA).get()) {
            Thread.currentThread().interrupt();
            try {
                int result = lease.runUpgradeProcess(UUID.randomUUID(),
                        new ProcessBuilder("/bin/sleep", "0.3").inheritIO(), exit -> {
                    assertThat(Thread.currentThread().isInterrupted()).isFalse();
                    assertThat(lease.hasPending()).isTrue();
                    assertThat(lock.tryAcquire(PORT, SCHEMA)).isEmpty();
                    return exit;
                });
                assertThat(result).isZero();
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                assertThat(lease.hasPending()).isFalse();
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void discardsTheIntentWhenEligibilityExpiresBeforeProcessStart() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        Path upgrade = Files.createDirectory(target.resolve("upgrade-state"));
        Files.setAttribute(upgrade, "unix:uid", 65533);
        setMode(upgrade, 0750);
        Path childOutput = tempDir.resolve("child-output");
        AtomicInteger checks = new AtomicInteger();
        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, SCHEMA).get()) {
            assertThatThrownBy(() -> lease.runUpgradeProcess(UUID.randomUUID(),
                    new ProcessBuilder("/bin/echo", "started").inheritIO().redirectOutput(childOutput.toFile()),
                    () -> checks.incrementAndGet() == 1, exit -> exit))
                    .hasMessage("Database upgrade eligibility expired");
            assertThat(childOutput).doesNotExist();
            assertThat(lease.hasPending()).isFalse();
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void archivesOnlyTheMatchingUpgradeMarkerAndAllowsExactRetry() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        Path upgrade = Files.createDirectory(target.resolve("upgrade-state"));
        Files.setAttribute(upgrade, "unix:uid", 65533);
        setMode(upgrade, 0750);
        UUID task = UUID.randomUUID();
        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, SCHEMA).get()) {
            assertThatThrownBy(() -> lease.runUpgradeProcess(task, new ProcessBuilder("/bin/false").inheritIO(), exit -> {
                throw new IOException("Review required");
            })).hasMessage("Review required");
            assertThatThrownBy(() -> lease.archiveUpgradeMarker(UUID.randomUUID(), "review-1")).isInstanceOf(IOException.class);
            assertThat(lease.hasPending()).isTrue();
            lease.archiveUpgradeMarker(task, "review-1");
            assertThat(lease.hasPending()).isFalse();
            lease.archiveUpgradeMarker(task, "review-1");
            assertThatThrownBy(() -> lease.archiveUpgradeMarker(task, "review-2")).isInstanceOf(IOException.class);
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void recordsConfirmedExitEvenWhenOutputCaptureFailsAndKeepsTheHold() throws Exception {
        LocalDatabaseLock registry = provisionRegistry();
        Path upgrade = Files.createDirectory(target.resolve("upgrade-state"));
        Files.setAttribute(upgrade, "unix:uid", 65533);
        setMode(upgrade, 0750);
        AtomicInteger recorded = new AtomicInteger(-1);
        try (LocalDatabaseLock.Lease lease = registry.tryAcquire(PORT, SCHEMA).get()) {
            ProcessBuilder command = new ProcessBuilder("/bin/true")
                    .redirectInput(Paths.get("/dev/null").toFile()).redirectErrorStream(true);
            assertThatThrownBy(() -> lease.runUpgradeProcess(UUID.randomUUID(), command, () -> true,
                    () -> { }, stream -> { throw new IOException("Cannot capture output"); }, exit -> {
                        recorded.set(exit);
                        return exit;
                    })).hasMessage("Cannot capture output");
            assertThat(recorded).hasValue(0);
            assertThat(lease.hasPending()).isTrue();
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void consumesPipedOutputWhileHoldingTheUpgradeLease() throws Exception {
        LocalDatabaseLock registry = provisionRegistry();
        Path upgrade = Files.createDirectory(target.resolve("upgrade-state"));
        Files.setAttribute(upgrade, "unix:uid", 65533);
        setMode(upgrade, 0750);
        try (LocalDatabaseLock.Lease lease = registry.tryAcquire(PORT, SCHEMA).get()) {
            ProcessBuilder command = new ProcessBuilder("/bin/dd", "if=/dev/zero", "bs=65536", "count=4")
                    .redirectInput(Paths.get("/dev/null").toFile()).redirectErrorStream(true);
            int exit = lease.runUpgradeProcess(UUID.randomUUID(), command, () -> true, () -> { }, stream -> {
                assertThat(lease.hasPending()).isTrue();
                byte[] block = new byte[4096];
                long length = 0;
                int count;
                while ((count = stream.read(block)) != -1) length += count;
                assertThat(length).isGreaterThanOrEqualTo(262144);
            }, code -> code);
            assertThat(exit).isZero();
            assertThat(lease.hasPending()).isFalse();
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void rejectsUpgradeStateThatSharesTheBackupOwnerOrCannotBeTrusted() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        Path upgrade = Files.createDirectory(target.resolve("upgrade-state"));
        Files.setAttribute(upgrade, "unix:uid", BACKUP_UID);
        setMode(upgrade, 0750);
        assertThatThrownBy(() -> lock.verifyTarget(PORT, SCHEMA)).isInstanceOf(IOException.class);

        Files.delete(upgrade);
        Files.createSymbolicLink(upgrade, state);
        assertThatThrownBy(() -> lock.verifyTarget(PORT, SCHEMA)).isInstanceOf(IOException.class);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void rejectsWritableAndSymbolicRegistryComponents() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        setMode(registry, 0775);
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);
        setMode(registry, 0755);

        Path alias = Files.createSymbolicLink(registry.resolve("alias"), registry);
        assertThatThrownBy(() -> new LocalDatabaseLock(alias).tryAcquire(PORT, SCHEMA))
                .isInstanceOf(IOException.class);

        setMode(target, 0770);
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);
        setMode(target, 0750);
        Files.setAttribute(target, "unix:uid", BACKUP_UID);
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void validatesThePreProvisionedLockFileWithoutCreatingOrReplacingIt() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        Path extraLink = Files.createLink(target.resolve("extra"), lockFile);
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);
        Files.delete(extraLink);

        setMode(lockFile, 0666);
        assertThatThrownBy(() -> lock.verifyTarget(PORT, SCHEMA)).isInstanceOf(IOException.class);
        setMode(lockFile, 0660);
        Files.setAttribute(lockFile, "unix:gid", 65534);
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);

        Files.delete(lockFile);
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);
        assertThat(Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)).isFalse();
        Files.createSymbolicLink(lockFile, Paths.get("missing"));
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);
        assertThat(Files.isSymbolicLink(lockFile)).isTrue();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void requiresASeparateBackupOwnedStateDirectoryWithTheSharedGroup() throws Exception {
        LocalDatabaseLock lock = provisionRegistry();
        setMode(state, 0770);
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);
        setMode(state, 0750);
        Files.setAttribute(state, "unix:gid", 65534);
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);
        Files.setAttribute(state, "unix:gid", 0);
        Files.setAttribute(state, "unix:uid", 0);
        assertThatThrownBy(() -> lock.tryAcquire(PORT, SCHEMA)).isInstanceOf(IOException.class);

        Files.setAttribute(state, "unix:uid", BACKUP_UID);
        setMode(state, 02750);
        lock.verifyTarget(PORT, SCHEMA);
    }

    private LocalDatabaseLock provisionRegistry() throws IOException {
        Path parent = Paths.get(System.getProperty("hrtoolkit.test.lockProvisioningParent", "/var/lib"));
        assumeTrue(Files.isWritable(parent), "Provisioning fixture requires a trusted writable test parent");
        registry = Files.createTempDirectory(parent, "hrtoolkit-lock-test-");
        assumeTrue(Files.getAttribute(registry, "unix:uid").equals(0), "Provisioning fixture requires root");
        setMode(registry, 0755);
        target = Files.createDirectory(registry.resolve("dm-5236-GD"));
        Files.setAttribute(target, "unix:gid", 0);
        setMode(target, 0750);
        state = Files.createDirectory(target.resolve("state"));
        Files.setAttribute(state, "unix:uid", BACKUP_UID);
        Files.setAttribute(state, "unix:gid", 0);
        setMode(state, 0750);
        lockFile = Files.createFile(target.resolve("operation.lock"));
        Files.setAttribute(lockFile, "unix:gid", 0);
        setMode(lockFile, 0660);
        return new LocalDatabaseLock(registry);
    }

    private static void setMode(Path path, int mode) throws IOException {
        Files.setAttribute(path, "unix:mode", mode, LinkOption.NOFOLLOW_LINKS);
    }

    private int runChild() throws Exception {
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                Child.class.getName(), registry.toString()).inheritIO().start();
        try {
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            return child.exitValue();
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    public static class Child {
        public static void main(String[] args) throws IOException {
            LocalDatabaseLock lock = new LocalDatabaseLock(Paths.get(args[0]));
            try (LocalDatabaseLock.Lease lease = lock.tryAcquire(PORT, SCHEMA).orElse(null)) {
                if (lease == null) System.exit(2);
            }
        }
    }
}
