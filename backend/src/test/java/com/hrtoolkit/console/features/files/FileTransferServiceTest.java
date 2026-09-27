package com.hrtoolkit.console.features.files;

import com.hrtoolkit.console.features.records.ExecutionRecordFilter;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileTransferServiceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void browsesDirectoriesWithStableMetadataAndParent() throws Exception {
        Files.createDirectory(temporaryDirectory.resolve("logs"));
        Files.write(temporaryDirectory.resolve("application.yml"), "server.port: 8080".getBytes(StandardCharsets.UTF_8));
        FileTransferService service = service(Instant::now);

        FileTransferView.Directory view = service.browse(temporaryDirectory.toString());

        assertThat(view.getPath()).isEqualTo(temporaryDirectory.toAbsolutePath().normalize().toString());
        assertThat(view.getParent()).isEqualTo(temporaryDirectory.getParent().toString());
        assertThat(view.getEntries()).extracting(FileTransferView.Entry::getName)
                .containsExactly("logs", "application.yml");
        assertThat(view.getEntries().get(0).getType()).isEqualTo("DIRECTORY");
        assertThat(view.getEntries().get(1).getSizeBytes()).isGreaterThan(0L);
    }

    @Test
    void searchesRecursivelyWithoutFollowingSymbolicLinks() throws Exception {
        Path nested = Files.createDirectories(temporaryDirectory.resolve("logs/error"));
        Files.write(nested.resolve("longshine.error.log"), "error".getBytes(StandardCharsets.UTF_8));
        try { Files.createSymbolicLink(temporaryDirectory.resolve("linked"), nested); }
        catch (UnsupportedOperationException | java.io.IOException ignored) { }
        FileTransferService service = service(Instant::now);

        FileTransferView.Search search = service.search(temporaryDirectory.toString(), "error", true);

        assertThat(search.getResults()).extracting(FileTransferView.SearchResult::getName)
                .containsExactly("error", "longshine.error.log");
        assertThat(search.getResults()).noneMatch(item -> item.getPath().contains("linked"));
    }

    @Test
    void previewsBoundedTextWithExplicitChineseEncoding() throws Exception {
        Path file = temporaryDirectory.resolve("中文.log");
        Files.write(file, "启动成功".getBytes(Charset.forName("GB18030")));
        FileTransferService service = service(Instant::now);

        FileTransferView.Preview preview = service.preview(file.toString(), "GB18030");

        assertThat(preview.getContent()).isEqualTo("启动成功");
        assertThat(preview.getEncoding()).isEqualTo("GB18030");
        Path oversized = temporaryDirectory.resolve("large.log");
        try (java.io.RandomAccessFile output = new java.io.RandomAccessFile(oversized.toFile(), "rw")) {
            output.setLength(FileTransferService.MAX_PREVIEW_BYTES + 1L);
        }
        assertThatThrownBy(() -> service.preview(oversized.toString(), "UTF-8"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("20 MB");
    }

    @Test
    void renamesOnlyWithinTheCurrentParentAndRecordsIt() throws Exception {
        Path source = temporaryDirectory.resolve("old.log");
        Files.write(source, "text".getBytes(StandardCharsets.UTF_8));
        FileTransferService service = service(Instant::now);

        FileTransferView.Entry renamed = service.rename(source.toString(), "new.log", "admin");

        assertThat(renamed.getName()).isEqualTo("new.log");
        assertThat(temporaryDirectory.resolve("new.log")).exists();
        assertThatThrownBy(() -> service.rename(renamed.getPath(), "../escape.log", "admin"))
                .hasMessageContaining("文件名");
        assertThat(service.records().query(new ExecutionRecordFilter(null, null, "FILES", null,
                null, null, null, 1, 50)).getRecords()).hasSize(1);
    }

    @Test
    void uploadsOrderedChunksAndPublishesOnlyOnCompletion() throws Exception {
        FileTransferService service = service(Instant::now);
        FileTransferView.Upload upload = service.beginUpload(
                temporaryDirectory.toString(), "package.zip", 11L, false, "admin");

        assertThat(temporaryDirectory.resolve("package.zip")).doesNotExist();
        service.appendUpload(upload.getId(), 0L, "hello ".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> service.appendUpload(upload.getId(), 2L, "bad".getBytes(StandardCharsets.UTF_8)))
                .hasMessageContaining("偏移");
        service.appendUpload(upload.getId(), 6L, "world".getBytes(StandardCharsets.UTF_8));
        FileTransferView.Upload completed = service.completeUpload(upload.getId());

        assertThat(completed.getState()).isEqualTo("COMPLETED");
        assertThat(Files.readAllBytes(temporaryDirectory.resolve("package.zip")))
                .isEqualTo("hello world".getBytes(StandardCharsets.UTF_8));
        assertThat(Files.list(temporaryDirectory).noneMatch(path -> path.getFileName().toString().startsWith(".hr-upload-"))).isTrue();
    }

    @Test
    void enforcesMaximumSizeAndCleansCancelledOrStaleUploads() throws Exception {
        AtomicReference<Instant> clock = new AtomicReference<Instant>(Instant.parse("2026-09-27T00:00:00Z"));
        FileTransferService service = service(clock::get);
        assertThatThrownBy(() -> service.beginUpload(temporaryDirectory.toString(), "too-large.bin",
                FileTransferService.MAX_UPLOAD_BYTES + 1L, false, "admin")).hasMessageContaining("1.5 GB");

        FileTransferView.Upload cancelled = service.beginUpload(temporaryDirectory.toString(), "cancel.bin", 4L, false, "admin");
        service.appendUpload(cancelled.getId(), 0L, new byte[]{1, 2});
        Path partial = Files.list(temporaryDirectory)
                .filter(path -> path.getFileName().toString().startsWith(".hr-upload-"))
                .findFirst().get();
        assertThat(partial).exists();
        service.cancelUpload(cancelled.getId());
        assertThat(partial).doesNotExist();

        FileTransferView.Upload stale = service.beginUpload(temporaryDirectory.toString(), "stale.bin", 4L, false, "admin");
        Path stalePath = Files.list(temporaryDirectory)
                .filter(path -> path.getFileName().toString().startsWith(".hr-upload-"))
                .findFirst().get();
        clock.set(clock.get().plusSeconds(1801));
        service.purgeStaleUploads();
        assertThat(stalePath).doesNotExist();
    }

    private FileTransferService service(java.util.function.Supplier<Instant> clock) {
        return new FileTransferService(new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("records"))), clock, false);
    }
}
