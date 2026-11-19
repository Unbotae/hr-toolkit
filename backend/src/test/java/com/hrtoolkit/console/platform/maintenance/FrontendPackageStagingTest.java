package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FrontendPackageStagingTest {
    @TempDir Path directory;

    @Test void expiredWindowStopsBeforeOpeningTheArchive() {
        assertThatThrownBy(() -> FrontendPackageStaging.prepare(directory.resolve("missing.zip"), directory, 20,
                PosixFilePermissions.fromString("rwxr-xr-x"), PosixFilePermissions.fromString("rw-r--r--"),
                () -> false)).isInstanceOf(IOException.class).hasMessage("Publication eligibility expired");
    }

    @Test void cancellationDuringExtractionRemovesTheStagingTree() throws Exception {
        assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null);
        Path archive = zip("first", "second");
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        assertThatThrownBy(() -> FrontendPackageStaging.prepare(archive, directory, 20,
                PosixFilePermissions.fromString("rwxr-xr-x"), PosixFilePermissions.fromString("rw-r--r--"),
                () -> checks.incrementAndGet() < 5)).isInstanceOf(IOException.class).hasMessage("Publication eligibility expired");
        try (java.util.stream.Stream<Path> paths = Files.list(directory)) {
            assertThat(paths).containsExactly(archive);
        }
    }

    @Test void extractsPackageWithoutBusinessMarkersAndAppliesExplicitModes() throws Exception {
        assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null);
        Path live = Files.createDirectory(directory.resolve("webapp"));
        Files.write(live.resolve("old"), new byte[]{1});
        Path stage = FrontendPackageStaging.prepare(zip("webapp/assets/file"), directory, 20,
                PosixFilePermissions.fromString("rwxr-x---"), PosixFilePermissions.fromString("rw-r-----"), () -> true);
        assertThat(Files.readAllBytes(stage.resolve("assets/file"))).containsExactly((byte) 1);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(stage.resolve("assets")))).isEqualTo("rwxr-x---");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(stage.resolve("assets/file")))).isEqualTo("rw-r-----");
        assertThat(Files.exists(live.resolve("old"))).isTrue();
    }

    @Test void preservesChineseFilenamesFromBothUtf8AndWindowsArchives() throws Exception {
        assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null);
        String asset = "assets/登录.js";
        for (Charset charset : java.util.Arrays.asList(StandardCharsets.UTF_8, Charset.forName("GBK"))) {
            Path archive = zip(charset, "webapp/" + asset);
            Path stage = FrontendPackageStaging.prepare(archive, directory, 20,
                    PosixFilePermissions.fromString("rwxr-xr-x"), PosixFilePermissions.fromString("rw-r--r--"), () -> true);
            assertThat(Files.readAllBytes(stage.resolve(asset))).containsExactly((byte) 1);
        }
    }

    @Test void refusesTraversalAndExpandedLimitWithoutLeavingStaging() throws Exception {
        assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null);
        assertThatThrownBy(() -> prepare(zip("webapp/../outside"), 20)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> prepare(zip("file"), 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> prepare(zip("first", "second"), 1)).isInstanceOf(IOException.class);
        try (java.util.stream.Stream<Path> paths = Files.list(directory)) {
            assertThat(paths.map(path -> path.getFileName().toString())).allMatch(name -> name.endsWith(".zip"));
        }
    }

    private void prepare(Path zip, long limit) throws IOException {
        FrontendPackageStaging.prepare(zip, directory, limit, PosixFilePermissions.fromString("rwxr-xr-x"),
                PosixFilePermissions.fromString("rw-r--r--"), () -> true);
    }

    private Path zip(String... names) throws IOException {
        return zip(StandardCharsets.UTF_8, names);
    }

    private Path zip(Charset charset, String... names) throws IOException {
        Path file = Files.createTempFile(directory, "package", ".zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file), charset)) {
            for (String name : names) {
                out.putNextEntry(new ZipEntry(name));
                out.write(1);
                out.closeEntry();
            }
        }
        return file;
    }
}
