package com.hrtoolkit.console.features.packages;

import com.hrtoolkit.console.features.middleware.MiddlewareRuntime;
import com.hrtoolkit.console.features.notifications.JsonNotificationRepository;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionRecordFilter;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PackageUpgradeServiceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void dropsInterruptedUploadOnOffsetErrorAndAcceptsFreshUpload() throws Exception {
        try (PackageUpgradeService service = service(temporaryDirectory.resolve("offset-webapp"))) {
            PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "webapp.zip", 10);
            service.appendUpload(upload.getId(), 0, new byte[] {1, 2});
            assertThatThrownBy(() -> service.appendUpload(upload.getId(), 0, new byte[] {3}))
                    .hasMessageContaining("偏移");
            assertThat(temporaryDirectory.resolve("work/package-upgrade/uploads/frontend.uploading")).doesNotExist();
            assertThat(service.beginUpload("FRONTEND", "fresh.zip", 10).getUploadedBytes()).isZero();
        }
    }

    @Test
    void dropsIncompleteUploadWhenCompletionFails() throws Exception {
        try (PackageUpgradeService service = service(temporaryDirectory.resolve("incomplete-webapp"))) {
            PackageUpgradeView.Upload upload = service.beginUpload("WAR", "longshine.war", 10);
            service.appendUpload(upload.getId(), 0, new byte[] {1});
            assertThatThrownBy(() -> service.completeUpload(upload.getId())).hasMessageContaining("完整");
            assertThat(temporaryDirectory.resolve("work/package-upgrade/uploads/war.uploading")).doesNotExist();
            assertThat(service.beginUpload("WAR", "longshine.war", 10).getUploadedBytes()).isZero();
        }
    }

    @Test
    void discardsAbandonedStagingFilesOnStartupAndPreservesVersionHistory() throws Exception {
        Path uploads = Files.createDirectories(temporaryDirectory.resolve("work/package-upgrade/uploads"));
        Files.write(uploads.resolve("frontend.uploading"), new byte[] {1});
        Files.write(uploads.resolve("war.uploading"), new byte[] {2});
        Files.write(uploads.resolve("frontend.zip"), new byte[] {3});
        Path history = temporaryDirectory.resolve("work/package-upgrade/versions/frontend/old.zip");
        Files.createDirectories(history.getParent());
        Files.write(history, new byte[] {4});
        try (PackageUpgradeService service = service(temporaryDirectory.resolve("startup-webapp"))) {
            assertThat(uploads.resolve("frontend.uploading")).doesNotExist();
            assertThat(uploads.resolve("war.uploading")).doesNotExist();
            assertThat(uploads.resolve("frontend.zip")).doesNotExist();
            assertThat(history).hasBinaryContent(new byte[] {4});
        }
    }

    @Test
    void reclaimsIdleUploadWithoutKeepingPartialBytesAndDoesNotCancelNewerUpload() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Instant> time = new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-11-09T00:00:00Z"));
        Path work = temporaryDirectory.resolve("idle-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("idle-records")));
        try (PackageUpgradeService service = new PackageUpgradeService(ToolkitConfig.defaults(), work,
                new FakeMiddleware(), new FakeInterface(), records, Runnable::run, time::get)) {
            PackageUpgradeView.Upload old = service.beginUpload("FRONTEND", "old.zip", 100);
            assertThat(service.view().getActiveUpload().getId()).isEqualTo(old.getId());
            time.set(time.get().plusSeconds(110));
            service.appendUpload(old.getId(), 0, new byte[] {1, 2});
            time.set(time.get().plusSeconds(110));
            service.cleanupExpiredUpload();
            assertThat(service.view().getActiveUpload()).isNotNull();
            time.set(time.get().plusSeconds(10));
            service.cleanupExpiredUpload();
            assertThat(service.view().getActiveUpload()).isNull();
            assertThat(work.resolve("package-upgrade/uploads/frontend.uploading")).doesNotExist();
            PackageUpgradeView.Upload next = service.beginUpload("FRONTEND", "new.zip", 100);
            service.cancelUpload(old.getId(), "FRONTEND");
            assertThat(service.view().getActiveUpload().getId()).isEqualTo(next.getId());
            assertThatThrownBy(() -> service.appendUpload(old.getId(), 2, new byte[] {3})).hasMessageContaining("重新上传");
            assertThat(service.view().getActiveUpload().getId()).isEqualTo(next.getId());
            assertThat(next.getUploadedBytes()).isZero();
            service.cancelUpload(next.getId(), "FRONTEND");
            service.cancelUpload(next.getId(), "FRONTEND");
        }
    }

    @Test
    void reportsCleanupFailureAndAllowsRetryWithoutLosingTheSession() throws Exception {
        try (PackageUpgradeService service = service(temporaryDirectory.resolve("cleanup-webapp"))) {
            PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "old.zip", 100);
            Path partial = temporaryDirectory.resolve("work/package-upgrade/uploads/frontend.uploading");
            Files.delete(partial);
            Files.createDirectory(partial);
            Files.write(partial.resolve("locked"), new byte[] {1});
            assertThatThrownBy(() -> service.cancelUpload(upload.getId())).hasMessageContaining("清理失败");
            assertThat(service.view().getActiveUpload().getId()).isEqualTo(upload.getId());
            Files.delete(partial.resolve("locked"));
            service.cancelUpload(upload.getId());
            assertThat(partial).doesNotExist();
        }
    }

    @Test
    void rejectsAnInitializationThatArrivesAfterItsCancellation() throws Exception {
        try (PackageUpgradeService service = service(temporaryDirectory.resolve("late-init-webapp"))) {
            String id = java.util.UUID.randomUUID().toString();
            service.cancelUpload(id, "FRONTEND");
            assertThatThrownBy(() -> service.beginUpload("FRONTEND", "old.zip", 100, id)).hasMessageContaining("取消");
            assertThat(service.view().getActiveUpload()).isNull();
        }
    }

    @Test
    void cancellationAfterLostCompletionResponseDiscardsOnlyItsCompletedPackage() throws Exception {
        try (PackageUpgradeService service = service(temporaryDirectory.resolve("complete-webapp"))) {
            Path archive = zip("assets.js", "// sample");
            PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "webapp.zip", Files.size(archive));
            service.appendUpload(upload.getId(), 0, Files.readAllBytes(archive));
            service.completeUpload(upload.getId());
            assertThat(service.view().getPackages().get("FRONTEND").isUploadedValid()).isTrue();
            service.cancelUpload(upload.getId(), "FRONTEND");
            assertThat(service.view().getPackages().get("FRONTEND").isUploadedValid()).isFalse();
            assertThat(temporaryDirectory.resolve("work/package-upgrade/uploads/frontend.zip")).doesNotExist();
            PackageUpgradeView.Upload newer = service.beginUpload("FRONTEND", "new.zip", Files.size(archive));
            service.appendUpload(newer.getId(), 0, Files.readAllBytes(archive));
            service.completeUpload(newer.getId());
            service.cancelUpload(upload.getId(), "FRONTEND");
            assertThat(service.view().getPackages().get("FRONTEND").isUploadedValid()).isTrue();
            assertThat(temporaryDirectory.resolve("work/package-upgrade/uploads/frontend.zip")).isRegularFile();
        }
    }

    @Test
    void expiresACompletedUploadWhoseResultNeverReachedThePage() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Instant> time = new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-11-09T00:00:00Z"));
        Path work = temporaryDirectory.resolve("await-ack-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("await-ack-records")));
        try (PackageUpgradeService service = new PackageUpgradeService(ToolkitConfig.defaults(), work,
                new FakeMiddleware(), new FakeInterface(), records, Runnable::run, time::get)) {
            Path archive = zip("assets.js", "// sample");
            PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "webapp.zip", Files.size(archive));
            service.appendUpload(upload.getId(), 0, Files.readAllBytes(archive));
            PackageUpgradeView pending = service.completeUpload(upload.getId(), true);
            assertThat(pending.getPackages().get("FRONTEND").isUploadedValid()).isFalse();
            assertThat(pending.getActiveUpload().getState()).isEqualTo("AWAITING_ACK");
            time.set(time.get().plusSeconds(121));
            service.cleanupExpiredUpload();
            assertThat(work.resolve("package-upgrade/uploads/frontend.zip")).doesNotExist();
            assertThatThrownBy(() -> service.acknowledgeUpload(upload.getId())).hasMessageContaining("重新上传");
            PackageUpgradeView.Upload next = service.beginUpload("FRONTEND", "new.zip", Files.size(archive));
            service.appendUpload(next.getId(), 0, Files.readAllBytes(archive));
            service.completeUpload(next.getId(), true);
            service.acknowledgeUpload(next.getId());
            time.set(time.get().plusSeconds(121));
            service.cleanupExpiredUpload();
            assertThat(service.view().getPackages().get("FRONTEND").isUploadedValid()).isTrue();
        }
    }

    

    

    

    

    

    

    

    

    

    

    

    

    

    

    

    

    @Test
    void closesWorkerAndRemovesAnIncompleteUpload() throws Exception {
        Path frontend = Files.createDirectories(temporaryDirectory.resolve("webapp-close"));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().getPaths().setFrontendDirectory(frontend.toString());
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        PackageUpgradeService service = new PackageUpgradeService(config, temporaryDirectory.resolve("work-close"),
                new FakeMiddleware(), new FakeInterface(),
                new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records-close"))),
                worker, Instant::now);
        service.beginUpload("FRONTEND", "webapp.zip", 8L);

        service.close();

        assertThat(worker.isShutdown()).isTrue();
        assertThat(temporaryDirectory.resolve("work-close/package-upgrade/uploads/frontend.uploading")).doesNotExist();
    }

    

    private PackageUpgradeService service(Path frontend) throws Exception {
        Files.createDirectories(frontend); ToolkitConfig config = ToolkitConfig.defaults(); config.setInitializationState("READY");
        config.getInitialization().getPaths().setFrontendDirectory(frontend.toString());
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records")));
        return new PackageUpgradeService(config, temporaryDirectory.resolve("work"), new FakeMiddleware(), new FakeInterface(),
                records, Runnable::run, Instant::now);
    }
    private Path zip(String name,String value)throws Exception{Path file=temporaryDirectory.resolve("package-"+System.nanoTime()+".zip");try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(file))){out.putNextEntry(new ZipEntry(name));out.write(value.getBytes(StandardCharsets.UTF_8));out.closeEntry();}return file;}
    private static byte[] readAll(ZipFile zip, ZipEntry entry) throws Exception {
        try (java.io.InputStream input = zip.getInputStream(entry);
             java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int read;
            while ((read = input.read(buffer)) >= 0) output.write(buffer, 0, read);
            return output.toByteArray();
        }
    }
    private static class FakeMiddleware implements MiddlewareRuntime {
        public TomcatStatus tomcatStatus(ToolkitConfig config){return new TomcatStatus("RUNNING",8080,"appuser",null);}public RedisStatus redisStatus(ToolkitConfig.Redis config){return new RedisStatus("RUNNING",null);}public void operateTomcat(ToolkitConfig config,String action,OperationListener listener){listener.onStage("TOMCAT","SUCCEEDED",action);}public void flushRedis(ToolkitConfig.Redis config){}
    }
    private static final class FailingTomcatMiddleware extends FakeMiddleware {
        @Override public void operateTomcat(ToolkitConfig config,String action,OperationListener listener){
            if ("STOP".equals(action)) throw new IllegalStateException("stop failed");
            super.operateTomcat(config, action, listener);
        }
    }
    private static final class FakeInterface implements InterfacePackageRuntime {public Status status(ToolkitConfig.InterfacePackage config){return new Status(true,true,true,"ok");}public void stop(ToolkitConfig.InterfacePackage config,LineListener listener){}public void start(ToolkitConfig.InterfacePackage config,Path workingDirectory,LineListener listener){}}
}
