package com.hrtoolkit.console.platform.maintenance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PreviousPackageSnapshotTest {
    @TempDir Path root;

    @Test void snapshotsTheExactOldBinaryAndCleansThePrivateCopy() throws Exception {
        Path old = Files.write(root.resolve("previous"), new byte[]{2, 3, 5, 7});
        Path staging = Files.createDirectory(root.resolve("staging"));
        try (PreviousPackageSnapshot snapshot = PreviousPackageSnapshot.prepare(old, false, staging, () -> true)) {
            assertThat(snapshot.sizeBytes()).isEqualTo(4);
            StringBuilder expected = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(new byte[]{2, 3, 5, 7})) {
                expected.append(String.format("%02x", b & 255));
            }
            assertThat(snapshot.sha256()).isEqualTo(expected.toString());
            Files.write(old, new byte[]{6});
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            snapshot.transferTo(bytes, () -> true);
            assertThat(bytes.toByteArray()).containsExactly(2, 3, 5, 7);
        }
        assertThat(staging).isEmptyDirectory();
    }

    @Test void packagesTheRetainedTreeWithItsEmptyDirectoriesAndContents() throws Exception {
        Path old = Files.createDirectory(root.resolve("previous"));
        Files.createDirectory(old.resolve("empty"));
        Files.write(Files.createDirectory(old.resolve("assets")).resolve("main.js"), new byte[]{8, 9});
        Path staging = Files.createDirectory(root.resolve("staging"));
        try (PreviousPackageSnapshot snapshot = PreviousPackageSnapshot.prepare(old, true, staging, () -> true)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            snapshot.transferTo(bytes, () -> true);
            assertThat(snapshot.sizeBytes()).isEqualTo(bytes.size());
            java.util.Map<String, Integer> entries = new java.util.HashMap<>();
            try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                    entries.put(entry.getName(), zip.read());
                    zip.closeEntry();
                }
            }
            assertThat(entries).containsEntry("webapp/empty/", -1).containsEntry("webapp/assets/main.js", 8);
        }
        assertThat(staging).isEmptyDirectory();
    }

    @Test void startupRemovesOnlyRegularFilesWithGeneratedSnapshotNames() throws Exception {
        Path staging = Files.createDirectory(root.resolve("staging"));
        Path previous = Files.write(root.resolve("previous"), new byte[]{2, 3, 5});
        Path part = Files.createTempFile(staging, ".previous-package-", ".part");
        Path unrelated = Files.write(staging.resolve(".previous-package-retained.part"), new byte[]{7});
        Path reservedDirectory = Files.createDirectory(staging.resolve(".previous-package-42.part"));
        Path child = Files.write(reservedDirectory.resolve("keep"), new byte[]{8});

        PreviousPackageSnapshot.removeAbandoned(staging);
        PreviousPackageSnapshot.removeAbandoned(staging);

        assertThat(part).doesNotExist();
        assertThat(Files.readAllBytes(previous)).containsExactly(2, 3, 5);
        assertThat(Files.readAllBytes(unrelated)).containsExactly(7);
        assertThat(Files.readAllBytes(child)).containsExactly(8);
    }

    @Test void removesTheTemporaryFileWhenEligibilityEndsAndKeepsTheOriginal() throws Exception {
        Path old = Files.write(root.resolve("previous"), new byte[256 * 1024]);
        Path staging = Files.createDirectory(root.resolve("staging"));
        AtomicInteger checks = new AtomicInteger();
        assertThatThrownBy(() -> PreviousPackageSnapshot.prepare(old, false, staging,
                () -> checks.incrementAndGet() < 4)).isInstanceOf(IOException.class);
        assertThat(staging).isEmptyDirectory();
        assertThat(Files.size(old)).isEqualTo(256 * 1024);
    }
}
