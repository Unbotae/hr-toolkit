package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FrontendPackagePublicationTest {
    @TempDir Path directory;

    @Test void publishesThePreparedTreeAndKeepsTheOriginalWithItsPermissions() throws Exception {
        Path parent = parent();
        Path target = Files.createDirectory(parent.resolve("webapp"));
        Path old = Files.write(target.resolve("old.js"), new byte[]{1});
        Files.setPosixFilePermissions(old, PosixFilePermissions.fromString("rw-------"));
        UUID task = UUID.randomUUID();
        Path archive = archive(parent);
        Path history = publish(archive, target, task, () -> true);
        assertThat(Files.readAllBytes(history.resolve("old.js"))).containsExactly((byte) 1);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(history.resolve("old.js"))))
                .isEqualTo("rw-------");
        assertThat(Files.readAllBytes(target.resolve("new.js"))).containsExactly((byte) 2);
        assertThat(target.resolve("old.js")).doesNotExist();
        assertThatThrownBy(() -> publish(archive, target, task, () -> true)).isInstanceOf(IOException.class);
        assertThat(history.resolve("old.js")).exists();
        assertThat(FrontendPackagePublication.inspect(target, task))
                .isEqualTo(FrontendPackagePublication.SwitchState.APPLIED);
        FrontendPackagePublication publication = new FrontendPackagePublication(target, "0755", "0644", 4096);
        assertThat(publication.previousPackage(task)).contains(history);
        Path later = Files.createDirectory(parent.resolve("later"));
        Files.move(target, parent.resolve("earlier"));
        Files.move(later, target);
        assertThat(publication.previousPackage(task)).contains(history);
        Files.move(history, parent.resolve("retained-original"));
        Files.createDirectory(history);
        assertThat(publication.previousPackage(task)).isEmpty();
        assertThat(FrontendPackagePublication.inspect(target, task))
                .isEqualTo(FrontendPackagePublication.SwitchState.UNKNOWN);
    }

    @Test void deletesOnlyTheVerifiedRetainedTreeAndCanFinishAnInterruptedCleanup() throws Exception {
        Path parent = parent();
        Path live = Files.createDirectory(parent.resolve("webapp"));
        Path preserved = Files.write(parent.resolve("keep.txt"), new byte[]{3});
        Files.createSymbolicLink(live.resolve("outside"), preserved);
        Files.write(live.resolve("old.js"), new byte[]{1});
        UUID task = UUID.randomUUID();
        Path previous = publish(archive(parent), live, task, () -> true);
        FrontendPackagePublication publication = new FrontendPackagePublication(live, "0755", "0644", 4096);
        assertThat(publication.deletePreviousPackage(task, () -> false)).isFalse();
        assertThat(previous).exists();
        UUID otherTask = UUID.randomUUID();
        assertThat(publication.deletePreviousPackage(otherTask, () -> true)).isFalse();

        Path cleanup = previous.resolveSibling("previous-deleting");
        Files.move(previous, cleanup);
        assertThat(publication.previousPackage(task)).isEmpty();
        assertThat(publication.deletePreviousPackage(task, () -> true)).isTrue();
        assertThat(publication.deletePreviousPackage(task, () -> true)).isFalse();
        assertThat(cleanup).doesNotExist();
        assertThat(previous.resolveSibling("intent")).isRegularFile();
        assertThat(Files.readAllBytes(preserved)).containsExactly(3);
        assertThat(Files.readAllBytes(live.resolve("new.js"))).containsExactly(2);
    }

    @Test void deletesAnAvailablePreviousTreeAndPreservesTheCurrentRelease() throws Exception {
        Path parent = parent();
        Path live = Files.createDirectory(parent.resolve("webapp"));
        Files.write(live.resolve("old.js"), new byte[]{1});
        UUID task = UUID.randomUUID();
        Path previous = publish(archive(parent), live, task, () -> true);
        FrontendPackagePublication publication = new FrontendPackagePublication(live, "0755", "0644", 4096);
        assertThat(publication.deletePreviousPackage(task, () -> true)).isTrue();
        assertThat(previous).doesNotExist();
        assertThat(previous.resolveSibling("previous-deleting")).doesNotExist();
        assertThat(Files.readAllBytes(live.resolve("new.js"))).containsExactly(2);
    }

    @Test void rollsBackTheRetainedTreeWithoutConsumingIt() throws Exception {
        Path parent = parent();
        Path target = Files.createDirectory(parent.resolve("webapp"));
        Files.write(target.resolve("old.js"), new byte[]{1});
        Files.createDirectory(target.resolve("empty"));
        Files.createSymbolicLink(target.resolve("asset.js"), java.nio.file.Paths.get("old.js"));
        UUID original = UUID.randomUUID();
        UUID rollback = UUID.randomUUID();
        Path previous = publish(archive(parent), target, original, () -> true);
        FrontendPackagePublication publication = new FrontendPackagePublication(target, "0755", "0644", 4096);
        assertThatThrownBy(() -> publication.rollback(original, rollback, () -> false, () -> { }))
                .isInstanceOf(IOException.class);
        Path displaced = publication.rollback(original, rollback, () -> true, () -> { });
        assertThat(Files.readAllBytes(target.resolve("old.js"))).containsExactly(1);
        assertThat(Files.readSymbolicLink(target.resolve("asset.js")).toString()).isEqualTo("old.js");
        assertThat(target.resolve("empty")).isDirectory();
        assertThat(Files.readAllBytes(previous.resolve("old.js"))).containsExactly(1);
        assertThat(Files.readAllBytes(displaced.resolve("new.js"))).containsExactly(2);
        assertThat(publication.previousPackage(rollback)).contains(displaced);
        assertThat(FrontendPackagePublication.inspect(target, rollback))
                .isEqualTo(FrontendPackagePublication.SwitchState.APPLIED);
    }

    @Test void cancellationBeforeTheSwitchLeavesTheLiveDirectoryAndAllowsASeparateAttempt() throws Exception {
        Path parent = parent();
        Path target = Files.createDirectory(parent.resolve("webapp"));
        Path old = Files.write(target.resolve("old.js"), new byte[]{1});
        Path archive = archive(parent);
        UUID task = UUID.randomUUID();
        assertThatThrownBy(() -> publish(archive, target, task, () -> false)).isInstanceOf(IOException.class);
        assertThat(old).exists();
        try (java.util.stream.Stream<Path> paths = Files.list(parent)) {
            assertThat(paths.map(path -> path.getFileName().toString()))
                    .noneMatch(name -> name.startsWith(".hr-toolkit-stage-"));
        }
        assertThat(publish(archive, target, UUID.randomUUID(), () -> true).resolve("old.js")).exists();
    }

    @Test void reportsUnknownForMissingOrMalformedEvidence() throws Exception {
        Path parent = parent();
        Path target = Files.createDirectory(parent.resolve("webapp"));
        UUID task = UUID.randomUUID();
        assertThat(FrontendPackagePublication.inspect(target, task))
                .isEqualTo(FrontendPackagePublication.SwitchState.UNKNOWN);
        Path history = Files.createDirectory(parent.resolve(".hr-toolkit-version-" + task));
        Files.write(history.resolve("intent"), new byte[513]);
        assertThat(FrontendPackagePublication.inspect(target, task))
                .isEqualTo(FrontendPackagePublication.SwitchState.UNKNOWN);
    }

    private Path parent() throws IOException {
        assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null);
        return directory.toRealPath();
    }

    private static Path archive(Path parent) throws IOException {
        Path file = parent.resolve("package.zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new ZipEntry("webapp/new.js"));
            out.write(2);
        }
        return file;
    }

    private static Path publish(Path archive, Path target, UUID task, java.util.function.BooleanSupplier eligible)
            throws IOException {
        return FrontendPackagePublication.publish(archive, target, task, 4096,
                PosixFilePermissions.fromString("rwxr-xr-x"), PosixFilePermissions.fromString("rw-r--r--"), eligible);
    }
}
