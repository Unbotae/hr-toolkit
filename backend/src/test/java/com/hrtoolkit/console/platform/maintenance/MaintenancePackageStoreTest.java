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

    private long count() throws IOException {
        try (Stream<Path> files = Files.list(directory)) { return files.count(); }
    }
}
