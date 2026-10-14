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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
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

    @Test
    void restartCleansOnlyRegisteredFragmentsAndRecordsInterruptionWithoutChangingTargets() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        Path firstDirectory = Files.createDirectory(temporaryDirectory.resolve("first"));
        Path secondDirectory = Files.createDirectory(temporaryDirectory.resolve("second"));
        Path target = Files.write(firstDirectory.resolve("existing.bin"), new byte[]{7, 8});
        Path unrelated = Files.write(secondDirectory.resolve(".hr-upload-" + UUID.randomUUID() + ".part"), new byte[]{9});
        ExecutionRecordService records = records();
        FileTransferService interrupted = durableService(records, Instant::now, work);
        FileTransferView.Upload first = interrupted.beginUpload(firstDirectory.toString(), "existing.bin", 4L, true, "admin");
        interrupted.appendUpload(first.getId(), 0L, new byte[]{1, 2});
        FileTransferView.Upload second = interrupted.beginUpload(secondDirectory.toString(), "new.bin", 4L, false, "admin");
        Path firstPartial = partial(firstDirectory, first);
        Path secondPartial = partial(secondDirectory, second);

        // Deliberately omit close: a new instance has no access to the old in-memory sessions.
        try (FileTransferService restarted = durableService(records, Instant::now, work)) {
            assertThat(firstPartial).doesNotExist();
            assertThat(secondPartial).doesNotExist();
            assertThat(Files.readAllBytes(target)).containsExactly(7, 8);
            assertThat(secondDirectory.resolve("new.bin")).doesNotExist();
            assertThat(unrelated).exists();
            assertThat(records.query(null).getRecords()).hasSize(2)
                    .allMatch(record -> "INTERRUPTED".equals(record.getResult()));
            assertThat(markers(work)).isEmpty();
        }
        try (FileTransferService again = durableService(records, Instant::now, work)) {
            assertThat(records.query(null).getRecords()).hasSize(2);
        }
    }

    @Test
    void failedCleanupRetainsMarkerAndDoesNotClaimFragmentWasCleaned() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        Path destination = Files.createDirectory(temporaryDirectory.resolve("destination"));
        AtomicReference<Instant> clock = new AtomicReference<Instant>(Instant.parse("2026-10-15T00:00:00Z"));
        ExecutionRecordService records = records();
        try (FileTransferService service = durableService(records, clock::get, work)) {
            FileTransferView.Upload upload = service.beginUpload(destination.toString(), "file.bin", 4, false, "admin");
            Path fragment = partial(destination, upload);
            Files.delete(fragment);
            Files.createDirectory(fragment);
            Files.write(fragment.resolve("not-ours"), new byte[]{1});
            clock.set(clock.get().plusSeconds(1801));

            service.purgeStaleUploads();

            assertThat(fragment.resolve("not-ours")).exists();
            assertThat(markers(work)).hasSize(1);
            assertThat(records.query(null).getRecords()).hasSize(1);
            assertThat(records.query(null).getRecords().get(0).getSummary()).doesNotContain("已清理");
        }
        try (FileTransferService restarted = durableService(records, clock::get, work)) {
            assertThat(markers(work)).hasSize(1);
            assertThat(records.query(null).getRecords()).anyMatch(record -> "INTERRUPTED".equals(record.getResult())
                    && !record.getSummary().contains("已清理"));
        }
    }

    @Test
    void journalsAreRemovedOnCompletionCancellationTimeoutFailureAndClose() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        Path destination = Files.createDirectory(temporaryDirectory.resolve("destination"));
        AtomicReference<Instant> clock = new AtomicReference<Instant>(Instant.parse("2026-10-15T00:00:00Z"));
        try (FileTransferService service = durableService(records(), clock::get, work)) {
            FileTransferView.Upload completed = service.beginUpload(destination.toString(), "done.bin", 1, false, "admin");
            assertThat(markers(work)).hasSize(1);
            service.appendUpload(completed.getId(), 0, new byte[]{1});
            service.completeUpload(completed.getId());
            assertThat(markers(work)).isEmpty();
            FileTransferView.Upload canceled = service.beginUpload(destination.toString(), "cancel.bin", 1, false, "admin");
            service.cancelUpload(canceled.getId());
            assertThat(markers(work)).isEmpty();
            service.beginUpload(destination.toString(), "stale.bin", 1, false, "admin");
            clock.set(clock.get().plusSeconds(1801));
            service.purgeStaleUploads();
            assertThat(markers(work)).isEmpty();
            FileTransferView.Upload failed = service.beginUpload(destination.toString(), "failed.bin", 1, false, "admin");
            Files.delete(partial(destination, failed));
            assertThatThrownBy(() -> service.appendUpload(failed.getId(), 0, new byte[]{1}))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(markers(work)).isEmpty();
            service.beginUpload(destination.toString(), "close.bin", 1, false, "admin");
        }
        assertThat(markers(work)).isEmpty();
        try (java.util.stream.Stream<Path> files = Files.list(destination)) {
            assertThat(files.map(path -> path.getFileName().toString()).collect(Collectors.toList())).containsExactly("done.bin");
        }
    }

    @Test
    void uploadNeverReplacesAnUnconfirmedTargetThatAppearsBeforeCompletion() throws Exception {
        Path target = temporaryDirectory.resolve("original.bin");
        try (FileTransferService service = service(Instant::now)) {
            FileTransferView.Upload upload = service.beginUpload(temporaryDirectory.toString(), "original.bin", 1, false, "admin");
            service.appendUpload(upload.getId(), 0, new byte[]{1});
            Files.write(target, new byte[]{7, 8});

            assertThatThrownBy(() -> service.completeUpload(upload.getId())).isInstanceOf(IllegalArgumentException.class);

            assertThat(Files.readAllBytes(target)).containsExactly(7, 8);
            assertThat(partial(temporaryDirectory, upload)).doesNotExist();
        }
    }

    @Test
    void restartRefusesChangedFileIdentityAndPreservesItsMarker() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        Path destination = Files.createDirectory(temporaryDirectory.resolve("destination"));
        ExecutionRecordService records = records();
        FileTransferService interrupted = durableService(records, Instant::now, work);
        FileTransferView.Upload upload = interrupted.beginUpload(destination.toString(), "file.bin", 1, false, "admin");
        Path fragment = partial(destination, upload);
        // Move instead of delete/recreate, so inode reuse cannot make the test ambiguous.
        Files.move(fragment, destination.resolve("original-fragment"));
        Files.write(fragment, new byte[]{9});
        // Windows may tunnel creation timestamps when a name is reused and expose no fileKey.
        Files.setAttribute(fragment, "basic:creationTime", java.nio.file.attribute.FileTime.from(Instant.parse("2020-01-01T00:00:00Z")));
        try (FileTransferService restarted = durableService(records, Instant::now, work)) {
            assertThat(Files.readAllBytes(fragment)).containsExactly(9);
            assertThat(markers(work)).hasSize(1);
            assertThat(records.query(null).getRecords()).hasSize(1)
                    .allMatch(record -> "INTERRUPTED".equals(record.getResult())
                            && !record.getSummary().contains("已清理"));
        }
    }

    @Test
    void registrationFailureLeavesNoFragmentOrTargetChanges() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        Path destination = Files.createDirectory(temporaryDirectory.resolve("destination"));
        Path target = Files.write(destination.resolve("original.bin"), new byte[]{7});
        try (FileTransferService service = durableService(records(), Instant::now, work)) {
            Path journal = work.resolve("file-transfers/active-uploads");
            if (Files.isDirectory(journal)) Files.delete(journal);
            Files.createDirectories(journal.getParent());
            Files.write(journal, new byte[]{1});

            assertThatThrownBy(() -> service.beginUpload(destination.toString(), "original.bin", 4, true, "admin"))
                    .isInstanceOf(IllegalArgumentException.class);

            assertThat(Files.readAllBytes(target)).containsExactly(7);
            try (java.util.stream.Stream<Path> files = Files.list(destination)) {
                assertThat(files.collect(Collectors.toList())).containsExactly(target);
            }
        }
    }

    @Test
    void realDeletionFailureIsReportedAndRetriedFromTheRetainedMarker() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows"),
                "Uses Windows read-only deletion denial");
        Path work = temporaryDirectory.resolve("work");
        Path destination = Files.createDirectory(temporaryDirectory.resolve("destination"));
        ExecutionRecordService records = records();
        Path fragment;
        try (FileTransferService service = durableService(records, Instant::now, work)) {
            FileTransferView.Upload upload = service.beginUpload(destination.toString(), "file.bin", 1, false, "admin");
            fragment = partial(destination, upload);
            Files.setAttribute(fragment, "dos:readonly", true);
            try {
                FileTransferView.Upload result = service.cancelUpload(upload.getId());

                assertThat(result.getState()).isEqualTo("FAILED");
                assertThat(result.getMessage()).contains("清理未完成");
                assertThat(fragment).exists();
                assertThat(markers(work)).hasSize(1);
                assertThat(records.query(null).getRecords().get(0).getSummary()).doesNotContain("已清理");
            } finally { Files.setAttribute(fragment, "dos:readonly", false); }
        }
        try (FileTransferService restarted = durableService(records, Instant::now, work)) {
            assertThat(fragment).doesNotExist();
            assertThat(markers(work)).isEmpty();
            assertThat(records.query(null).getRecords()).hasSize(2)
                    .anyMatch(record -> "INTERRUPTED".equals(record.getResult()));
        }
    }

    @Test
    void scheduledPurgeSurvivesAuditFailureAndRetainsRecoveryEvidence() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        Path destination = Files.createDirectory(temporaryDirectory.resolve("destination"));
        Path target = Files.write(destination.resolve("original.bin"), new byte[]{7, 8});
        AtomicReference<Instant> clock = new AtomicReference<Instant>(Instant.parse("2026-10-15T00:00:00Z"));
        ExecutionRecordService records = records();
        FileTransferService service = durableService(records, clock::get, work);
        FileTransferView.Upload first = service.beginUpload(destination.toString(), "original.bin", 4, true, "admin");
        service.appendUpload(first.getId(), 0, new byte[]{1});
        clock.set(clock.get().plusSeconds(600));
        FileTransferView.Upload second = service.beginUpload(destination.toString(), "later.bin", 4, false, "admin");
        Path failedMarker = work.resolve("file-transfers/active-uploads").resolve(first.getId() + ".json");
        Path blocked = Files.createDirectories(temporaryDirectory.resolve("records/records.json.tmp"));
        Path blocker = Files.write(blocked.resolve("keep-nonempty"), new byte[]{1});
        clock.set(clock.get().plusSeconds(1201));
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(FileTransferService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> warnings =
                new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        warnings.start(); logger.addAppender(warnings);
        try (ScheduledPurge scheduled = new ScheduledPurge(service::purgeStaleUploadsSafely)) {
            scheduled.tick();
            assertThat(partial(destination, first)).doesNotExist();
            assertThat(failedMarker).exists();
            assertThat(records.query(null).getRecords()).isEmpty();
            assertThat(partial(destination, second)).exists();

            Files.delete(blocker); Files.delete(blocked);
            clock.set(clock.get().plusSeconds(600));
            scheduled.tick();

            assertThat(scheduled.future.isDone()).isFalse();
            assertThat(partial(destination, second)).doesNotExist();
            assertThat(markers(work)).containsExactly(failedMarker);
            assertThat(Files.readAllBytes(target)).containsExactly(7, 8);
            assertThat(records.query(null).getRecords()).hasSize(1)
                    .allMatch(record -> "FAILED".equals(record.getResult()) && record.getTarget().endsWith("later.bin"));
            assertThat(warnings.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
                assertThat(event.getFormattedMessage()).contains("Scheduled upload cleanup");
                assertThat(event.getThrowableProxy()).isNotNull();
                assertThat(event.getThrowableProxy().getMessage()).contains(first.getId());
                assertThat(event.getThrowableProxy().getCause()).isNotNull();
            });
        } finally {
            Files.deleteIfExists(blocker); Files.deleteIfExists(blocked);
            service.close(); logger.detachAppender(warnings); warnings.stop();
        }
        try (FileTransferService restarted = durableService(records, clock::get, work)) {
            assertThat(markers(work)).isEmpty();
            assertThat(records.query(null).getRecords()).hasSize(2)
                    .anyMatch(record -> "INTERRUPTED".equals(record.getResult()));
            assertThat(Files.readAllBytes(target)).containsExactly(7, 8);
        }
    }

    @Test
    void scheduledPurgeAlsoSurvivesFailureBeforeSessionIteration() throws Exception {
        AtomicBoolean failClock = new AtomicBoolean(true);
        java.util.function.Supplier<Instant> clock = () -> {
            if (failClock.getAndSet(false)) throw new IllegalStateException("clock unavailable");
            return Instant.parse("2026-10-15T00:00:00Z");
        };
        try (FileTransferService service = durableService(records(), clock, temporaryDirectory.resolve("work"));
             ScheduledPurge scheduled = new ScheduledPurge(service::purgeStaleUploadsSafely)) {
            scheduled.tick();
            scheduled.tick();

            assertThat(scheduled.future.isDone()).isFalse();
            assertThat(service.records().query(null).getRecords()).isEmpty();
        }
    }

    @Test
    void explicitPurgeStillPropagatesAuditFailureAndKeepsMarker() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        Path destination = Files.createDirectory(temporaryDirectory.resolve("destination"));
        AtomicReference<Instant> clock = new AtomicReference<Instant>(Instant.parse("2026-10-15T00:00:00Z"));
        ExecutionRecordService records = records();
        try (FileTransferService service = durableService(records, clock::get, work)) {
            FileTransferView.Upload upload = service.beginUpload(destination.toString(), "file.bin", 1, false, "admin");
            Path blocked = Files.createDirectories(temporaryDirectory.resolve("records/records.json.tmp"));
            Path blocker = Files.write(blocked.resolve("keep-nonempty"), new byte[]{1});
            clock.set(clock.get().plusSeconds(1801));
            try {
                assertThatThrownBy(service::purgeStaleUploads).isInstanceOf(IllegalStateException.class)
                        .hasRootCauseInstanceOf(java.io.IOException.class);
                assertThat(markers(work)).hasSize(1);
                assertThat(records.query(null).getRecords()).isEmpty();
            } finally { Files.delete(blocker); Files.delete(blocked); }
        }
    }

    private static final class ScheduledPurge implements AutoCloseable {
        private final Semaphore permits = new Semaphore(0), completed = new Semaphore(0);
        private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "upload-purge-test"); thread.setDaemon(true); return thread;
        });
        private final ScheduledFuture<?> future;

        private ScheduledPurge(Runnable purge) {
            future = scheduler.scheduleWithFixedDelay(() -> {
                try { permits.acquire(); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); return; }
                try { purge.run(); } finally { completed.release(); }
            }, 0, 1, TimeUnit.MILLISECONDS);
        }

        private void tick() throws InterruptedException {
            permits.release();
            assertThat(completed.tryAcquire(3, TimeUnit.SECONDS))
                    .as("The periodic purge must keep running after a failed cycle").isTrue();
        }

        @Override public void close() throws InterruptedException {
            future.cancel(true); scheduler.shutdownNow();
            assertThat(scheduler.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    private ExecutionRecordService records() {
        return new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records")));
    }

    private static Path partial(Path directory, FileTransferView.Upload upload) {
        return directory.resolve(".hr-upload-" + upload.getId() + ".part");
    }

    private static List<Path> markers(Path work) throws Exception {
        Path directory = work.resolve("file-transfers/active-uploads");
        if (!Files.isDirectory(directory)) return java.util.Collections.emptyList();
        try (java.util.stream.Stream<Path> files = Files.list(directory)) {
            return files.filter(path -> path.toString().endsWith(".json")).collect(Collectors.toList());
        }
    }

    private static FileTransferService durableService(ExecutionRecordService records,
            java.util.function.Supplier<Instant> clock, Path work) throws Exception {
        return new FileTransferService(records, clock, work, false);
    }

    private FileTransferService service(java.util.function.Supplier<Instant> clock) {
        return new FileTransferService(new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("records"))), clock, false);
    }
}
