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

    

    @Test
    void queuedFrontendUpgradeKeepsItsAdmittedDirectory() throws Exception {
        Path original = Files.createDirectories(temporaryDirectory.resolve("original-site/webapp"));
        Path rebound = Files.createDirectory(temporaryDirectory.resolve("rebound-site"));
        Files.write(original.resolve("old.txt"), new byte[] {1});
        Files.write(rebound.resolve("untouched.txt"), new byte[] {2});
        ToolkitConfig config = frontendConfig(original);
        java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        Path work = temporaryDirectory.resolve("queued-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        try (PackageUpgradeService service = new PackageUpgradeService(config, work, new FakeMiddleware(), new FakeInterface(),
                records, queue::add, Instant::now)) {
            uploadFrontend(service, zip("webapp/current.txt", "deployed"));
            service.start("FRONTEND", false, "tester");
            config.getInitialization().getPaths().setFrontendDirectory(rebound.toString());
            queue.removeFirst().run();
            assertThat(service.view().getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(original.resolve("current.txt")).hasContent("deployed");
            assertThat(rebound.resolve("untouched.txt")).hasBinaryContent(new byte[] {2});
            assertThat(rebound.resolve("current.txt")).doesNotExist();
        }
    }

    @Test
    void exposesCompletedJobAndOriginalLogAfterRestart() throws Exception {
        Path site = Files.createDirectories(temporaryDirectory.resolve("restart-site/webapp"));
        Files.write(site.resolve("old.txt"), new byte[] {1});
        ToolkitConfig config = frontendConfig(site);
        Path work = temporaryDirectory.resolve("restart-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        PackageUpgradeView.Job completed;
        try (PackageUpgradeService service = new PackageUpgradeService(config, work, new FakeMiddleware(), new FakeInterface(),
                records, Runnable::run, Instant::now)) {
            uploadFrontend(service, zip("webapp/current.txt", "deployed"));
            completed = service.start("FRONTEND", false, "tester").getActiveJob();
        }
        try (PackageUpgradeService reopened = new PackageUpgradeService(config, work, new FakeMiddleware(), new FakeInterface(),
                records, Runnable::run, Instant::now)) {
            PackageUpgradeView.Job recovered = reopened.view().getActiveJob();
            assertThat(recovered).isNotNull();
            assertThat(recovered.getId()).isEqualTo(completed.getId());
            assertThat(recovered.getStatus()).isEqualTo("SUCCEEDED");
            assertThat(recovered.getLog()).isEqualTo(completed.getLog());
            assertThat(recovered.getStages()).usingRecursiveComparison().isEqualTo(completed.getStages());
        }
    }

    @Test
    void retriesTheSameRequestWithoutReapplyingPackagesAcrossRestart() throws Exception {
        Path site = Files.createDirectories(temporaryDirectory.resolve("retry-site/webapp"));
        Files.write(site.resolve("old.txt"), new byte[] {1});
        ToolkitConfig config = frontendConfig(site);
        Path work = temporaryDirectory.resolve("retry-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        String request = java.util.UUID.randomUUID().toString();
        try (PackageUpgradeService service = new PackageUpgradeService(config, work, new FakeMiddleware(), new FakeInterface(),
                records, Runnable::run, Instant::now)) {
            uploadFrontend(service, zip("webapp/current.txt", "deployed"));
            assertThat(service.start("FRONTEND", false, "tester", request).getActiveJob().getId()).isEqualTo(request);
        }
        Files.write(site.resolve("later-change.txt"), new byte[] {2});
        try (PackageUpgradeService reopened = new PackageUpgradeService(config, work, new FakeMiddleware(), new FakeInterface(),
                records, Runnable::run, Instant::now)) {
            PackageUpgradeView retried = reopened.start("FRONTEND", false, "tester", request);
            assertThat(retried.getActiveJob().getId()).isEqualTo(request);
            assertThat(retried.getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(retried.getRecords()).filteredOn(row -> "UPGRADE".equals(row.getOperation())).hasSize(1);
            assertThat(site.resolve("later-change.txt")).hasBinaryContent(new byte[] {2});
            assertThatThrownBy(() -> reopened.start("WAR", true, "tester", request)).hasMessageContaining("请求编号");
        }
    }

    @Test
    void interruptedNodeJobRetainsItsOperationFenceAndExistingLog() throws Exception {
        Path site = Files.createDirectories(temporaryDirectory.resolve("interrupted-site/webapp"));
        Files.write(site.resolve("old.txt"), new byte[] {1});
        ToolkitConfig config = frontendConfig(site);
        Path work = temporaryDirectory.resolve("interrupted-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        String request = java.util.UUID.randomUUID().toString();
        Path marker = work.resolve("package-upgrade/active-job.json");
        java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        try (PackageUpgradeService service = new PackageUpgradeService(config, null, work, new FakeMiddleware(), new FakeInterface(),
                records, queue::add, Instant::now, true)) {
            uploadFrontend(service, zip("webapp/current.txt", "deployed"));
            service.start("FRONTEND", false, "tester", request);
            assertThat(marker).isRegularFile();
            assertThat(queue).hasSize(1);
            Files.write(work.resolve("package-upgrade/jobs").resolve(request + ".log"),
                    "STOP observed before shutdown\n".getBytes(StandardCharsets.UTF_8));
        }
        for (int restart = 0; restart < 2; restart++) {
            try (PackageUpgradeService reopened = new PackageUpgradeService(config, null, work, new FakeMiddleware(), new FakeInterface(),
                    records, Runnable::run, Instant::now, true)) {
                PackageUpgradeView retried = reopened.start("FRONTEND", false, "tester", request);
                assertThat(retried.getActiveJob().getStatus()).isEqualTo("INTERRUPTED");
                assertThat(retried.getActiveJob().getLog()).contains("STOP observed before shutdown");
                assertThat(retried.getRecords()).filteredOn(row -> request.equals(row.getId())).hasSize(1);
                assertThat(marker).isRegularFile();
                assertThatThrownBy(() -> reopened.beginUpload("FRONTEND", "new.zip", 10)).hasMessageContaining("待核查");
            }
        }
    }

    @Test
    void refusesRollbackFromAnOutsideHistoryArtifactAndDoesNotDeleteIt() throws Exception {
        Path site = Files.createDirectories(temporaryDirectory.resolve("stale-site/webapp"));
        ToolkitConfig config = frontendConfig(site);
        Path work = temporaryDirectory.resolve("stale-work");
        Path outside = zip("unrelated.txt", "private data");
        Path history = work.resolve("package-upgrade/records.json");
        Files.createDirectories(history.getParent());
        java.util.Map<String, Object> record = new java.util.LinkedHashMap<>();
        String id = java.util.UUID.randomUUID().toString();
        record.put("id", id);
        record.put("kind", "FRONTEND");
        record.put("operation", "BASELINE");
        record.put("status", "SUCCEEDED");
        record.put("packagePath", outside.toString());
        record.put("finishedAt", "2000-01-01T00:00:00Z");
        new com.fasterxml.jackson.databind.ObjectMapper().writeValue(history.toFile(), java.util.Collections.singletonList(record));
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        try (PackageUpgradeService service = new PackageUpgradeService(config, work, new FakeMiddleware(), new FakeInterface(),
                records, Runnable::run, Instant::now)) {
            assertThatThrownBy(() -> service.rollback(id, "tester")).hasMessageContaining("备份包");
            uploadFrontend(service, zip("webapp/current.txt", "deployed"));
            service.start("FRONTEND", false, "tester");
            uploadFrontend(service, zip("webapp/current.txt", "deployed again"));
            service.start("FRONTEND", false, "tester");
            assertThat(outside).isRegularFile();
            assertThat(site.resolve("unrelated.txt")).doesNotExist();
        }
    }

    @Test
    void nodeAdmissionUsesTheVerifiedPersistedBinding() throws Exception {
        Path site = Files.createDirectories(temporaryDirectory.resolve("persisted-site/webapp"));
        Path stale = Files.createDirectory(temporaryDirectory.resolve("stale-binding"));
        ToolkitConfig config = frontendConfig(stale);
        config.getInitialization().getPaths().setWorkDirectoriesVerified(false);
        Path work = temporaryDirectory.resolve("persisted-work");
        com.hrtoolkit.console.platform.config.YamlConfigStore configStore =
                new com.hrtoolkit.console.platform.config.YamlConfigStore(work.resolve("toolkit.yml"));
        configStore.save(frontendConfig(site));
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        try (PackageUpgradeService service = new PackageUpgradeService(config, configStore, work, new FakeMiddleware(),
                new FakeInterface(), records, Runnable::run, Instant::now, true)) {
            uploadFrontend(service, zip("webapp/current.txt", "deployed"));
            service.start("FRONTEND", false, "tester");
            assertThat(site.resolve("current.txt")).hasContent("deployed");
            assertThat(stale.resolve("current.txt")).doesNotExist();
        }
    }

    @Test
    void nodeDownloadRequiresTheInjectedArtifactFromTheCurrentBinding() throws Exception {
        Path site = Files.createDirectory(temporaryDirectory.resolve("inject-site"));
        Path original = Files.createDirectory(temporaryDirectory.resolve("inject-original"));
        Path unrelated = Files.createDirectory(temporaryDirectory.resolve("inject-unrelated"));
        Path configFile = Files.write(site.resolve("application.yml"), new byte[] {1});
        ToolkitConfig config = frontendConfig(site);
        config.getInitialization().setApplicationConfigPath(configFile.toString());
        config.getInitialization().getPaths().setInjectionDirectory(original.toString());
        Path work = temporaryDirectory.resolve("inject-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        try (PackageUpgradeService service = new PackageUpgradeService(config, null, work, new FakeMiddleware(), new FakeInterface(),
                records, Runnable::run, Instant::now, true)) {
            Path replacement = zip("WEB-INF/classes/resource.txt", "test");
            byte[] bytes = Files.readAllBytes(replacement);
            String id = service.beginUpload("INJECT", "test.war", bytes.length).getId();
            service.appendUpload(id, 0, bytes);
            service.completeUpload(id);
            assertThat(service.start("INJECT", false, "tester").getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(service.injectedWar()).isEqualTo(original.resolve("longshine.war"));
            Files.write(unrelated.resolve("longshine.war"), new byte[] {2});
            config.getInitialization().getPaths().setInjectionDirectory(unrelated.toString());
            assertThatThrownBy(service::injectedWar).hasMessageContaining("当前绑定");
        }
        config.getInitialization().getPaths().setInjectionDirectory(original.toString());
        try (PackageUpgradeService reopened = new PackageUpgradeService(config, null, work, new FakeMiddleware(), new FakeInterface(),
                records, Runnable::run, Instant::now, true)) {
            assertThat(reopened.injectedWar()).isEqualTo(original.resolve("longshine.war"));
        }
    }

    @Test
    void terminalResultWinsWhenAnOldOperationMarkerRemains() throws Exception {
        Path site = Files.createDirectories(temporaryDirectory.resolve("terminal-site/webapp"));
        ToolkitConfig config = frontendConfig(site);
        Path work = temporaryDirectory.resolve("terminal-work");
        Path marker = work.resolve("package-upgrade/active-job.json");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        PackageUpgradeView.Job finished;
        try (PackageUpgradeService service = new PackageUpgradeService(config, null, work, new FakeMiddleware(), new FakeInterface(),
                records, queue::add, Instant::now, true)) {
            uploadFrontend(service, zip("webapp/current.txt", "deployed"));
            service.start("FRONTEND", false, "tester");
            byte[] pending = Files.readAllBytes(marker);
            queue.removeFirst().run();
            finished = service.view().getActiveJob();
            Files.write(marker, pending);
        }
        try (PackageUpgradeService reopened = new PackageUpgradeService(config, null, work, new FakeMiddleware(), new FakeInterface(),
                records, Runnable::run, Instant::now, true)) {
            assertThat(reopened.view().getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(reopened.view().getActiveJob().getLog()).isEqualTo(finished.getLog());
            assertThat(reopened.view().getRecords()).filteredOn(record -> finished.getId().equals(record.getId())).hasSize(1);
            assertThat(marker).doesNotExist();
        }
    }

    @Test
    void nodeRetainsTheMarkerWhenAnAcceptedTomcatOperationIsInterrupted() throws Exception {
        Path tomcat = Files.createDirectory(temporaryDirectory.resolve("interrupted-tomcat"));
        Path webapps = Files.createDirectory(tomcat.resolve("webapps"));
        Path currentWar = Files.write(webapps.resolve("longshine.war"), new byte[] {1});
        ToolkitConfig config = frontendConfig(tomcat);
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome(tomcat.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);
        Path work = temporaryDirectory.resolve("interrupted-tomcat-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        FakeMiddleware runtime = new FakeMiddleware() {
            @Override
            public TomcatOperation bindTomcat(ToolkitConfig binding) {
                return (action, listener) -> { throw new InterruptedException("stop was interrupted"); };
            }
        };
        try (PackageUpgradeService service = new PackageUpgradeService(config, null, work, runtime, new FakeInterface(),
                records, queue::add, Instant::now, true)) {
            String id = service.beginUpload("WAR", "new.war", 1).getId();
            service.appendUpload(id, 0, new byte[] {2});
            service.completeUpload(id);
            service.start("WAR", false, "tester");
            Thread worker = new Thread(queue.removeFirst());
            worker.start();
            worker.join(5000);
            assertThat(worker.isAlive()).isFalse();
            assertThat(service.view().getActiveJob().getStatus()).isEqualTo("INTERRUPTED");
            assertThat(work.resolve("package-upgrade/active-job.json")).isRegularFile();
            assertThat(currentWar).hasBinaryContent(new byte[] {1});
        }
    }

    @Test
    void journalsAnAcceptedWarAndRefusesExplodedOnlyBeforeStoppingTomcat() throws Exception {
        Path home = Files.createDirectories(temporaryDirectory.resolve("app/webapps/longshine"));
        Path untouched = Files.write(home.resolve("current.txt"), new byte[] {1});
        java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        java.util.List<String> actions = new java.util.ArrayList<>();
        try (PackageUpgradeService service = warService(home.getParent().getParent(), queue::add, actions, false)) {
            String id = uploadWar(service);
            assertThat(service.view().getRecords()).filteredOn(row -> id.equals(row.getId()))
                    .extracting(PackageUpgradeView.Record::getStatus).containsExactly("RUNNING");
            queue.removeFirst().run();
            assertThat(service.view().getActiveJob().getStatus()).isEqualTo("FAILED");
            assertThat(service.view().getActiveJob().getMessage()).contains("升级前 WAR");
            assertThat(actions).isEmpty();
            assertThat(untouched).hasBinaryContent(new byte[] {1});
        }
    }

    @Test
    void failedWarCanRestartOrRestoreItsOwnBaselineAfterReopen() throws Exception {
        Path home = Files.createDirectories(temporaryDirectory.resolve("app"));
        Path target = Files.createDirectories(home.resolve("webapps")).resolve("longshine.war");
        Files.write(target, new byte[] {1});
        java.util.List<String> actions = new java.util.ArrayList<>();
        String failed;
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, true)) {
            failed = uploadWar(service);
            assertThat(service.view().getActiveJob().getStatus()).isEqualTo("FAILED");
            assertThat(service.view().getActiveJob().getMessage()).contains("not ready").doesNotContain("catalina.out");
            assertThat(target).hasBinaryContent(new byte[] {2});
        }
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, false)) {
            actions.clear();
            String request = java.util.UUID.randomUUID().toString();
            service.recoverWar(failed, "ROLLBACK", "test", request, () -> { });
            service.recoverWar(failed, "ROLLBACK", "test", request, () -> { });
            assertThat(service.view().getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(target).hasBinaryContent(new byte[] {1});
            assertThat(actions).containsExactly("STOP","START");
            assertThat(service.view().getRecords()).filteredOn(row -> failed.equals(row.getId()))
                    .extracting(PackageUpgradeView.Record::getStatus).containsExactly("FAILED");
        }
    }

    @Test
    void cacheOnlyFailureRemainsSuccessfulAndVisibleAfterReopen() throws Exception {
        Path home = Files.createDirectories(temporaryDirectory.resolve("app"));
        Files.write(Files.createDirectories(home.resolve("webapps")).resolve("longshine.war"), new byte[]{1});
        java.util.List<String> actions = new java.util.ArrayList<>();
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, false)) {
            uploadWar(service);
        }
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, false)) {
            assertThat(service.view().getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(service.view().getRecords().get(0).getWarning()).contains("Redis", "未通过验证");
            assertThat(service.view().getActiveJob().getStages()).filteredOn(step->"CACHE".equals(step.getKey()))
                    .extracting(PackageUpgradeView.Stage::getStatus).containsExactly("WARNING");
        }
    }

    @Test
    void warCacheStageRechecksRedisAfterTomcatStop() throws Exception {
        Path home = Files.createDirectories(temporaryDirectory.resolve("app"));
        Files.write(Files.createDirectories(home.resolve("webapps")).resolve("longshine.war"), new byte[]{1});
        Path yaml = home.resolve("application.yml");
        Files.write(yaml, "spring.redis: {host: localhost, port: 6379, database: 4}".getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = frontendConfig(home);
        ToolkitConfig.Initialization init = config.getInitialization();
        init.setMiddlewareType("TOMCAT");
        init.getPaths().setTomcatHome(home.toString());
        init.getPaths().setTomcatVerified(true);
        init.setApplicationConfigPath(yaml.toString());
        init.setRedisEnabled(true);
        init.setRedisVerified(true);
        init.getRedis().setHost("localhost");
        init.getRedis().setDatabase(4);
        FakeMiddleware runtime = new FakeMiddleware() {
            @Override public void operateTomcat(ToolkitConfig target, String action, OperationListener listener) {
                if ("STOP".equals(action)) {
                    try {
                        Files.write(yaml, "spring.redis: {host: localhost, port: 6379, database: 5}".getBytes(StandardCharsets.UTF_8));
                    } catch (java.io.IOException failure) { throw new AssertionError(failure); }
                }
                super.operateTomcat(target, action, listener);
            }
            @Override public void flushRedis(ToolkitConfig.Redis redis) { throw new AssertionError("Unexpected FLUSHDB"); }
        };
        Path work = temporaryDirectory.resolve("redis-war");
        try (PackageUpgradeService service = new PackageUpgradeService(config, null, work, runtime, new FakeInterface(),
                new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records"))),
                Runnable::run, Instant::now, true)) {
            uploadWar(service);
            assertThat(service.view().getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(service.view().getRecords().get(0).getWarning()).contains("Redis 目标未确认");
        }
    }

    @Test
    void restartOnlyPreservesInstalledBytesAndRefusesAnUnrelatedWar() throws Exception {
        Path home = Files.createDirectories(temporaryDirectory.resolve("app"));
        Path target = Files.createDirectories(home.resolve("webapps")).resolve("longshine.war");
        Files.write(target, new byte[]{1});
        java.util.List<String> actions = new java.util.ArrayList<>();
        String id;
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, true)) {
            id = uploadWar(service);
        }
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, false)) {
            actions.clear();
            Files.write(target, new byte[]{3});
            assertThatThrownBy(() -> service.recoverWar(id,"RESTART","test",uuid(), ()->{ }))
                    .hasMessageContaining("与本次任务不符");
            assertThat(actions).isEmpty();
            Files.write(target, new byte[]{2});
            java.nio.file.attribute.FileTime stamp=Files.getLastModifiedTime(target);
            PackageUpgradeView restored = service.recoverWar(id,"RESTART","test",uuid(), ()->{ });
            assertThat(restored.getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(actions).containsExactly("RESTART");
            assertThat(Files.getLastModifiedTime(target)).isEqualTo(stamp);
            assertThat(restored.getRecords().get(0).getRecoveryOf()).isEqualTo(id);
        }
    }

    @Test
    void rollbackThenFailedRetryCanStillRecoverToTheOriginalWar() throws Exception {
        Path home = Files.createDirectories(temporaryDirectory.resolve("app"));
        Path target = Files.createDirectories(home.resolve("webapps")).resolve("longshine.war");
        Files.write(target, new byte[]{1});
        java.util.List<String> actions = new java.util.ArrayList<>();
        String failed;
        try (PackageUpgradeService service=warService(home,Runnable::run,actions,true)) { failed=uploadWar(service); }
        String baseline;
        try (PackageUpgradeService service=warService(home,Runnable::run,actions,false)) {
            baseline=service.view().getRecords().get(0).getBaselineRecordId();
            service.recoverWar(failed,"ROLLBACK","test",uuid(),()->{});
        }
        try (PackageUpgradeService service=warService(home,Runnable::run,actions,true)) {
            PackageUpgradeView view=service.recoverWar(failed,"RETRY","test",uuid(),()->{});
            assertThat(view.getActiveJob().getStatus()).isEqualTo("FAILED");
            assertThat(view.getRecords().get(0).getBaselineRecordId()).isEqualTo(baseline);
        }
        try (PackageUpgradeService service=warService(home,Runnable::run,actions,false)) {
            assertThat(service.recoverWar(failed,"ROLLBACK","test",uuid(),()->{}).getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(target).hasBinaryContent(new byte[]{1});
        }
    }

    @Test
    void preservesRecoveryEvidenceAcrossAnAbruptExitAfterReplacement() throws Exception {
        Path home = Files.createDirectories(temporaryDirectory.resolve("app"));
        Path target = Files.createDirectories(home.resolve("webapps")).resolve("longshine.war");
        Files.write(target, new byte[]{1});
        java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        java.util.List<String> actions=new java.util.ArrayList<String>(){
            @Override public boolean add(String action){
                if ("START".equals(action)) throw new AssertionError("simulated process exit");
                return super.add(action);
            }
        };
        String failed;
        try (PackageUpgradeService service=warService(home,queue::add,actions,false)) {
            failed=uploadWar(service);
            assertThatThrownBy(queue.removeFirst()::run).isInstanceOf(AssertionError.class);
        }
        actions=new java.util.ArrayList<>();
        try (PackageUpgradeService service=warService(home,Runnable::run,actions,false)) {
            PackageUpgradeView.Record original=service.view().getRecords().get(0);
            assertThat(original.getStatus()).isEqualTo("INTERRUPTED");
            assertThat(original.getBaselineRecordId()).isNotNull();
            assertThat(original.isWarReplaced()).isTrue();
            assertThat(service.recoverWar(failed,"ROLLBACK","test",uuid(),()->{}).getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(target).hasBinaryContent(new byte[]{1});
            assertThat(actions).containsExactly("STOP","START");
        }
    }

    @Test
    void failedRestartAndRetryKeepTheOriginalWarAvailableForRollback() throws Exception {
        Path home = Files.createDirectories(temporaryDirectory.resolve("batch-app"));
        Path war = Files.createDirectories(home.resolve("webapps")).resolve("longshine.war");
        Files.write(war, new byte[]{1});
        java.util.List<String> actions = new java.util.ArrayList<>();
        String original;
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, true)) {
            original = uploadWar(service);
            for (String action : java.util.Arrays.asList("RESTART", "RETRY")) {
                PackageUpgradeView result = service.recoverWar(original, action, "qa", uuid(), () -> {});
                assertThat(result.getActiveJob().getStatus()).isEqualTo("FAILED");
                assertThat(war).hasBinaryContent(new byte[]{2});
            }
        }
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, false)) {
            assertThat(service.recoverWar(original, "ROLLBACK", "qa", uuid(), () -> {}).getActiveJob().getStatus())
                    .isEqualTo("SUCCEEDED");
            assertThat(war).hasBinaryContent(new byte[]{1});
        }
    }

    @Test
    void endedBatchCleanupLeavesFailedWarRestoreRetryAndHistoryLabelsIntact() throws Exception {
        Path home = Files.createDirectories(temporaryDirectory.resolve("cleanup-app"));
        Path deployed = Files.createDirectories(home.resolve("webapps")).resolve("longshine.war");
        Files.write(deployed, new byte[]{1});
        String batch = uuid(), node = uuid(), failed;
        PackageBatchService center = new PackageBatchService(temporaryDirectory.resolve("center"));
        center.create(batch, "WAR", "candidate.war", 1, java.util.Collections.singletonList(
                new PackageBatchService.Target(node, "本机测试", "127.0.0.1")));
        center.file(batch, new java.io.ByteArrayInputStream(new byte[]{2}));
        java.util.List<String> actions = new java.util.ArrayList<>();
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, true)) {
            failed = uploadWar(service);
            center.begin(batch, node, "START", failed);
            center.observe(batch, failed, "FAILED", "启动失败");
            assertThatThrownBy(() -> center.cleanArtifact(batch)).isInstanceOf(IllegalArgumentException.class);
            center.end(batch);
            center.cleanArtifact(batch);
            assertThat(center.artifact(batch)).doesNotExist();
        }
        try (PackageUpgradeService service = warService(home, Runnable::run, actions, false)) {
            PackageUpgradeView.Record failure = service.view().getRecords().stream()
                    .filter(r -> failed.equals(r.getId())).findFirst().get();
            assertThat(java.nio.file.Paths.get(failure.getPackagePath())).hasBinaryContent(new byte[]{2});
            assertThat(service.log(failed)).isRegularFile();
            PackageUpgradeView.Record baseline = service.view().getRecords().stream()
                    .filter(r -> failure.getBaselineRecordId().equals(r.getId())).findFirst().get();
            assertThat(java.nio.file.Paths.get(baseline.getPackagePath())).hasBinaryContent(new byte[]{1});
            assertThat(historyLabel(service, failed, node).path("unverified").asBoolean()).isTrue();
            String recovered = uuid();
            service.recoverWar(failed, "ROLLBACK", "test", recovered, () -> {});
            assertThat(deployed).hasBinaryContent(new byte[]{1});
            assertThat(historyLabel(service, recovered, node).path("current").asBoolean()).isTrue();
            assertThat(historyLabel(service, failed, node).path("unverified").asBoolean()).isTrue();
            String retry = uuid();
            service.recoverWar(failed, "RETRY", "test", retry, () -> {});
            assertThat(deployed).hasBinaryContent(new byte[]{2});
            assertThat(historyLabel(service, retry, node).path("current").asBoolean()).isTrue();
            assertThat(historyLabel(service, failed, node).path("unverified").asBoolean()).isFalse();
            assertThat(historyLabel(service, failed, node).path("status").asText()).isEqualTo("FAILED");
        }
    }

    private com.fasterxml.jackson.databind.JsonNode historyLabel(PackageUpgradeService service, String id, String node) {
        java.util.List<com.fasterxml.jackson.databind.node.ObjectNode> labels = new java.util.ArrayList<>();
        CenterPackageRoutes.mergeRows(labels, new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(service.view()),
                node, java.util.Collections.emptyMap(), java.util.Collections.emptyMap());
        return labels.stream().filter(row -> id.equals(row.path("id").asText())).findFirst().get();
    }

    private static String uuid(){ return java.util.UUID.randomUUID().toString(); }

    private String uploadWar(PackageUpgradeService service) {
        String upload = service.beginUpload("WAR", "candidate.war", 1).getId();
        service.appendUpload(upload, 0, new byte[]{2});
        service.completeUpload(upload);
        String id = java.util.UUID.randomUUID().toString();
        service.start("WAR", true, "test", id);
        return id;
    }

    private PackageUpgradeService warService(Path home, java.util.concurrent.Executor worker,
                                            java.util.List<String> actions, boolean failStart) {
        ToolkitConfig config=frontendConfig(home);
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome(home.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);
        Path work=temporaryDirectory.resolve("war-state");
        FakeMiddleware runtime=new FakeMiddleware() {
            @Override public void operateTomcat(ToolkitConfig target,String action,OperationListener listener){
                actions.add(action);
                if(failStart && !"STOP".equals(action))throw new IllegalStateException("not ready");
                super.operateTomcat(target,action,listener);
            }
        };
        return new PackageUpgradeService(config,null,work,runtime,new FakeInterface(),
                new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records"))),
                worker,Instant::now,true);
    }

    private ToolkitConfig frontendConfig(Path site) {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().getPaths().setFrontendDirectory(site.toString());
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        return config;
    }

    @Test void downloadsOnlyTheTwoDistinctInstalledOriginalsIncludingFirstBaseline() throws Exception {
        Path target = Files.createDirectories(temporaryDirectory.resolve("rotate/webapp"));
        Files.write(target.resolve("current.txt"), new byte[]{1});
        Path a = zip("webapp/current.txt", "A"), b = zip("webapp/current.txt", "B"), c = zip("webapp/current.txt", "C");
        try (PackageUpgradeService service = service(target)) {
            uploadFrontend(service, a);
            String aid = service.start("FRONTEND", false, "fixture").getActiveJob().getId();
            PackageUpgradeView.Record baseline = service.view().getRecords().get(1);
            assertThat(baseline.isDownloadable()).isTrue();
            assertThat(service.versionArtifact(baseline.getId(), "FRONTEND").get("name")).isEqualTo("webapp.zip");
            uploadFrontend(service, b);
            assertThat(service.versionArtifact(aid, "FRONTEND").get("name")).isEqualTo("webapp.zip");
            String bid = service.start("FRONTEND", false, "fixture").getActiveJob().getId();
            uploadFrontend(service, b);
            bid = service.start("FRONTEND", false, "fixture").getActiveJob().getId();
            Path old = java.nio.file.Paths.get(service.versionArtifact(aid, "FRONTEND").get("path"));
            assertThat(old).hasBinaryContent(Files.readAllBytes(a));
            Path collision = temporaryDirectory.resolve("collision.zip");
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(collision))) {
                for (String name : new String[]{"webapp/current.txt", "current.txt"}) {
                    zip.putNextEntry(new ZipEntry(name));
                    zip.write(1);
                    zip.closeEntry();
                }
            }
            uploadFrontend(service, collision);
            PackageUpgradeView.Job failed = service.start("FRONTEND", false, "fixture").getActiveJob();
            assertThat(failed.getStatus()).isEqualTo("FAILED");
            assertThatThrownBy(() -> service.versionArtifact(failed.getId(), "FRONTEND")).hasMessageContaining("可下载");
            assertThat(java.nio.file.Paths.get(service.versionArtifact(bid, "FRONTEND").get("path"))).hasBinaryContent(Files.readAllBytes(b));
            assertThat(java.nio.file.Paths.get(service.versionArtifact(aid, "FRONTEND").get("path"))).hasBinaryContent(Files.readAllBytes(a));
            uploadFrontend(service, c);
            String cid = service.start("FRONTEND", false, "fixture").getActiveJob().getId();
            assertThat(old).doesNotExist();
            assertThatThrownBy(() -> service.versionArtifact(aid, "FRONTEND")).hasMessageContaining("可下载");
            assertThat(java.nio.file.Paths.get(service.versionArtifact(bid, "FRONTEND").get("path"))).hasBinaryContent(Files.readAllBytes(b));
            assertThat(java.nio.file.Paths.get(service.versionArtifact(cid, "FRONTEND").get("path"))).hasBinaryContent(Files.readAllBytes(c));
            assertThat(service.log(aid)).isRegularFile();
            String rolled = service.rollback(bid, "fixture").getActiveJob().getId();
            assertThat(java.nio.file.Paths.get(service.versionArtifact(rolled, "FRONTEND").get("path"))).hasBinaryContent(Files.readAllBytes(b));
            assertThat(service.view().getRecords().stream().filter(PackageUpgradeView.Record::isDownloadable).count()).isEqualTo(2);
        }
    }

    @Test void jarAndWarRetainTheOriginalBytesAndFilenameIndependently() throws Exception {
        Path work = temporaryDirectory.resolve("both-versions");
        Path home = Files.createDirectories(temporaryDirectory.resolve("tomcat/webapps")).getParent();
        Path deployedWar = home.resolve("webapps/longshine.war");
        Path deployedJar = temporaryDirectory.resolve("api.jar");
        Files.copy(zip("WEB-INF/old.txt", "old"), deployedWar);
        Files.copy(zip("old.class", "old"), deployedJar);
        ToolkitConfig config = frontendConfig(temporaryDirectory.resolve("webapp"));
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome(home.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);
        config.getInitialization().setInterfaceEnabled(true);
        config.getInitialization().getInterfacePackage().setVerified(true);
        config.getInitialization().getInterfacePackage().setJarPath(deployedJar.toString());
        try (PackageUpgradeService service = new PackageUpgradeService(config, work, new FakeMiddleware(), new FakeInterface(),
                new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records"))), Runnable::run, Instant::now)) {
            for (String kind : java.util.Arrays.asList("WAR", "INTERFACE")) {
                String name = "WAR".equals(kind) ? "业务发布.war" : "接口更新.jar";
                Path previous = null;
                for (int i = 0; i < 3; i++) {
                    byte[] bytes = Files.readAllBytes(zip("WAR".equals(kind) ? "WEB-INF/version.txt" : "version.txt", String.valueOf(i)));
                    String upload = service.beginUpload(kind, name, bytes.length).getId();
                    service.appendUpload(upload, 0, bytes);
                    service.completeUpload(upload);
                    PackageUpgradeView.Job done = service.start(kind, false, "fixture").getActiveJob();
                    assertThat(done.getStatus()).as(done.getMessage()).isEqualTo("SUCCEEDED");
                    java.util.Map<String,String> file = service.versionArtifact(done.getId(), kind);
                    assertThat(file.get("name")).isEqualTo(name);
                    Path actual = java.nio.file.Paths.get(file.get("path"));
                    assertThat(actual).hasBinaryContent(bytes);
                    if (i == 0) previous = actual;
                }
                assertThat(previous).doesNotExist();
            }
            assertThat(service.view().getRecords().stream().filter(PackageUpgradeView.Record::isDownloadable).count()).isEqualTo(4);
        }
    }

    @Test void adoptsExistingVersionRecordsForTheirConfiguredApplicationBeforeRotation() throws Exception {
        Path target = Files.createDirectories(temporaryDirectory.resolve("legacy-data/webapp"));
        Path configFile = Files.write(temporaryDirectory.resolve("application.yml"), new byte[]{1});
        ToolkitConfig config = frontendConfig(target);
        config.getInitialization().setApplicationConfigPath(configFile.toString());
        config.getInitialization().setApplicationName("existing-app");
        Path work = temporaryDirectory.resolve("legacy-records");
        ExecutionRecordService audit = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("audit")));
        Path a = zip("webapp/current.txt", "A");
        String aid;
        try (PackageUpgradeService service = new PackageUpgradeService(config, work, new FakeMiddleware(), new FakeInterface(),
                audit, Runnable::run, Instant::now)) {
            uploadFrontend(service, a);
            aid = service.start("FRONTEND", false, "fixture").getActiveJob().getId();
        }
        Path journal = work.resolve("package-upgrade/records.json");
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.JsonNode oldRows = mapper.readTree(journal.toFile());
        for (com.fasterxml.jackson.databind.JsonNode row : oldRows)
            ((com.fasterxml.jackson.databind.node.ObjectNode) row).remove("bindingConfig");
        mapper.writeValue(journal.toFile(), oldRows);
        try (PackageUpgradeService service = new PackageUpgradeService(config, work, new FakeMiddleware(), new FakeInterface(),
                audit, Runnable::run, Instant::now)) {
            assertThat(java.nio.file.Paths.get(service.versionArtifact(aid, "FRONTEND").get("path"))).hasBinaryContent(Files.readAllBytes(a));
            uploadFrontend(service, zip("webapp/current.txt", "B"));
            service.start("FRONTEND", false, "fixture");
            assertThat(service.view().getRecords().stream().filter(PackageUpgradeView.Record::isDownloadable).count()).isEqualTo(2);
            config.getInitialization().setApplicationConfigPath(temporaryDirectory.resolve("other.yml").toString());
            assertThatThrownBy(() -> service.versionArtifact(aid, "FRONTEND")).hasMessageContaining("当前节点绑定");
        }
    }

    @Test void refusesLegacyFrontendDirectoryBeforeDeployment() throws Exception {
        try (PackageUpgradeService service = service(temporaryDirectory.resolve("legacy"))) {
            uploadFrontend(service, zip("webapp/current.txt", "new"));
            assertThatThrownBy(() -> service.start("FRONTEND", false, "fixture")).hasMessageContaining("末级必须为 webapp");
        }
    }

    @Test void frontendFailureCanRecoverItsOwnPreUpgradeContentsThenRetryTheOriginalZip() throws Exception {
        Path site=Files.createDirectories(temporaryDirectory.resolve("recoverable-site/webapp"));
        Files.write(site.resolve("current.txt"),"old".getBytes(StandardCharsets.UTF_8));
        String original;
        try(PackageUpgradeService service=service(site)) {
            uploadFrontend(service,zip("webapp/current.txt","new"));
            original=service.start("FRONTEND",false,"fixture").getActiveJob().getId();
        }
        // Model an interruption after replacing the folder, before the terminal success could be committed.
        Path journal=temporaryDirectory.resolve("work/package-upgrade/records.json");
        com.fasterxml.jackson.databind.ObjectMapper json=new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.JsonNode rows=json.readTree(journal.toFile());
        for(com.fasterxml.jackson.databind.JsonNode row:rows) if(original.equals(row.path("id").asText()))
            ((com.fasterxml.jackson.databind.node.ObjectNode)row).put("status","INTERRUPTED");
        json.writeValue(journal.toFile(),rows);
        try(PackageUpgradeService service=service(site)) {
            service.recoverInstalled("FRONTEND",original,"ROLLBACK","fixture",java.util.UUID.randomUUID().toString(),()->{},null);
            assertThat(new String(Files.readAllBytes(site.resolve("current.txt")),StandardCharsets.UTF_8)).isEqualTo("old");
            service.recoverInstalled("FRONTEND",original,"RETRY","fixture",java.util.UUID.randomUUID().toString(),()->{},null);
            assertThat(new String(Files.readAllBytes(site.resolve("current.txt")),StandardCharsets.UTF_8)).isEqualTo("new");
        }
    }

    private void uploadFrontend(PackageUpgradeService service, Path archive) throws Exception {
        byte[] bytes = Files.readAllBytes(archive);
        String id = service.beginUpload("FRONTEND", "webapp.zip", bytes.length).getId();
        service.appendUpload(id, 0, bytes);
        service.completeUpload(id);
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
