package com.hrtoolkit.console.platform.maintenance;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaintenancePackageStoreTest {
    @TempDir Path directory;

    @Test void retentionPreservesTheNewestPresentCopiesForEveryApplicationPackageType() throws Exception {
        MaintenancePackageStore store = MaintenancePackageStore.openPrivate(directory.resolve("source-packages"));
        try (com.hrtoolkit.console.platform.store.ToolkitDatabase db =
                     com.hrtoolkit.console.platform.store.MaintenanceDatabase.open(directory.resolve("data"))) {
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);
            String stale = store.receive(new ByteArrayInputStream(new byte[]{1}), 1, () -> true);
            String shared = store.receive(new ByteArrayInputStream(new byte[]{2}), 1, () -> true);
            String newestWar = store.receive(new ByteArrayInputStream(new byte[]{3}), 1, () -> true);
            String uncatalogued = store.receive(new ByteArrayInputStream(new byte[]{4}), 1, () -> true);
            MaintenanceTaskRequest.Operation war = MaintenanceTaskRequest.Operation.WAR_PUBLISH;
            views.recordPackageVersion(war, stale, 1, "old.war");
            views.recordPackageVersion(war, shared, 1, "shared.war");
            views.recordPackageVersion(war, newestWar, 1, "current.war");
            views.recordPackageVersion(MaintenanceTaskRequest.Operation.INTERFACE_PUBLISH, shared, 1, "shared.jar");
            views.recordPackageVersion(war, String.join("", java.util.Collections.nCopies(64, "a")), 1, "missing.war");
            assertThat(views.prunePackageSources(store, 1).path("removed").asInt()).isEqualTo(1);
            assertThat(store.contains(stale, 1)).isFalse();
            assertThat(store.contains(shared, 1)).isTrue();
            assertThat(store.contains(newestWar, 1)).isTrue();
            assertThat(store.contains(uncatalogued, 1)).isTrue();
            assertThat(views.prunePackageSources(store, 1).path("removed").asInt()).isZero();
        }
    }

    @Test void dispatchedPackageBecomesAvailableOnlyAfterItsDigestAndLengthMatch() throws Exception {
        MaintenancePackageStore store = new MaintenancePackageStore(directory.toRealPath(), 8);
        String digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        byte[] correct = {97, 98, 99};
        assertThatThrownBy(() -> store.receiveVerified(new ByteArrayInputStream(new byte[]{97, 98, 100}),
                digest, correct.length, () -> true)).isInstanceOf(IOException.class).hasMessageContaining("digest");
        assertThatThrownBy(() -> store.receiveVerified(new ByteArrayInputStream(correct), digest, 4, () -> true))
                .isInstanceOf(IOException.class);
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        assertThatThrownBy(() -> store.receiveVerified(new ByteArrayInputStream(correct), digest,
                correct.length, () -> checks.incrementAndGet() < 4)).isInstanceOf(IOException.class);
        assertThat(count()).isZero();
        Path object = store.receiveVerified(new ByteArrayInputStream(correct), digest, correct.length, () -> true);
        assertThat(object).isEqualTo(directory.toRealPath().resolve(digest + ".pkg"));
        assertThat(Files.readAllBytes(object)).containsExactly(correct);
        assertThat(count()).isEqualTo(1);
    }

    @Test void completeBytesAreReusableAndDuplicateContentSharesOneObject() throws Exception {
        MaintenancePackageStore store = new MaintenancePackageStore(directory.toRealPath(), 8);
        byte[] bytes = {97, 98, 99};
        String digest = store.receive(new ByteArrayInputStream(bytes), bytes.length, () -> true);
        assertThat(digest).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(store.receive(new ByteArrayInputStream(bytes), bytes.length, () -> true)).isEqualTo(digest);
        try (java.io.InputStream input = store.open(digest)) {
            assertThat(input.read()).isEqualTo(97);
        }
        assertThat(count()).isEqualTo(1);
    }

    @Test void incompleteOversizedAndCancelledUploadsLeaveNoPendingFiles() throws Exception {
        MaintenancePackageStore store = new MaintenancePackageStore(directory.toRealPath(), 8);
        assertThatThrownBy(() -> store.receive(new ByteArrayInputStream(new byte[2]), 3, () -> true))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.receive(new ByteArrayInputStream(new byte[4]), 3, () -> true))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.receive(new ByteArrayInputStream(new byte[3]), 3, () -> false))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.open("../package")).isInstanceOf(IllegalArgumentException.class);
        assertThat(count()).isZero();
    }

    @Test void interruptedInputIsDiscardedAndTheNextUploadCanStart() throws Exception {
        MaintenancePackageStore store = new MaintenancePackageStore(directory.toRealPath(), 8);
        assertThatThrownBy(() -> store.receive(new java.io.InputStream() {
            @Override public int read() throws IOException { throw new IOException("Connection closed"); }
        }, 3, () -> true)).isInstanceOf(IOException.class);
        assertThat(count()).isZero();
        assertThat(store.receive(new ByteArrayInputStream(new byte[3]), 3, () -> true)).hasSize(64);
    }

    @Test void openingTheStoreDiscardsAbandonedTransfersButKeepsCompleteObjects() throws Exception {
        Path root = directory.toRealPath();
        MaintenancePackageStore store = new MaintenancePackageStore(root, 8);
        String digest = store.receive(new ByteArrayInputStream(new byte[]{9}), 1, () -> true);
        Path abandoned = Files.write(root.resolve(".upload-abandoned.part"), new byte[]{5});
        MaintenancePackageStore reopened = new MaintenancePackageStore(root, 8);
        assertThat(abandoned).doesNotExist();
        try (java.io.InputStream input = reopened.open(digest)) {
            assertThat(input.read()).isEqualTo(9);
        }
        assertThat(count()).isEqualTo(1);
    }

    @Test void concurrentReceiptsPublishOneCompleteObject() throws Exception {
        MaintenancePackageStore store = new MaintenancePackageStore(directory.toRealPath(), 8);
        java.util.concurrent.CyclicBarrier receiving = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<String> upload = () -> store.receive(new ByteArrayInputStream(new byte[]{1, 2, 3}) {
                @Override public synchronized int read(byte[] bytes, int start, int length) {
                    try {
                        receiving.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    } catch (java.util.concurrent.BrokenBarrierException | java.util.concurrent.TimeoutException failure) {
                        throw new IllegalStateException(failure);
                    }
                    return super.read(bytes, start, length);
                }
            }, 3, () -> true);
            java.util.concurrent.Future<String> first = threads.submit(upload);
            java.util.concurrent.Future<String> second = threads.submit(upload);
            assertThat(first.get(10, java.util.concurrent.TimeUnit.SECONDS))
                    .isEqualTo(second.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(count()).isEqualTo(1);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test void chunkedReceiptPublishesOnlyAfterFinishAndAbortsOnClose() throws Exception {
        MaintenancePackageStore store = new MaintenancePackageStore(directory.toRealPath(), 8);
        try (MaintenancePackageStore.Upload upload = store.begin(3, () -> true)) {
            upload.write(new byte[]{1, 2}, 0, 2);
        }
        assertThat(count()).isZero();
        try (MaintenancePackageStore.Upload upload = store.begin(3, () -> true)) {
            upload.write(new byte[]{1, 2}, 0, 2);
            assertThatThrownBy(upload::finish).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> upload.write(new byte[]{3}, 0, 1)).isInstanceOf(IOException.class);
        }
        assertThat(count()).isZero();
        try (MaintenancePackageStore.Upload upload = store.begin(3, () -> true)) {
            upload.write(new byte[]{1, 2}, 0, 2);
            upload.write(new byte[]{3}, 0, 1);
            assertThat(upload.finish()).isEqualTo("039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81");
        }
        assertThat(count()).isEqualTo(1);
    }

    @Test void revocationAndOversizedChunksAbortTheCurrentTransfer() throws Exception {
        MaintenancePackageStore store = new MaintenancePackageStore(directory.toRealPath(), 8);
        java.util.concurrent.atomic.AtomicBoolean eligible = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (MaintenancePackageStore.Upload upload = store.begin(2, eligible::get)) {
            upload.write(new byte[]{1}, 0, 1);
            eligible.set(false);
            assertThatThrownBy(() -> upload.write(new byte[]{2}, 0, 1)).isInstanceOf(IOException.class);
            assertThatThrownBy(upload::finish).isInstanceOf(IOException.class);
            assertThat(count()).isZero();
        }
        try (MaintenancePackageStore.Upload upload = store.begin(2, () -> true)) {
            assertThatThrownBy(() -> upload.write(new byte[3], 0, 3)).isInstanceOf(IOException.class);
            assertThat(count()).isZero();
        }
    }

    private long count() throws IOException {
        try (Stream<Path> files = Files.list(directory)) { return files.count(); }
    }
}
