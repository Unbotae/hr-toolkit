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
    void leavesInterfaceDisabledWhenItsNewConfigurationFailsValidation() throws Exception {
        PackageUpgradeService service=service(temporaryDirectory.resolve("invalid-interface-webapp"));
        assertThatThrownBy(() -> service.saveInterfaceSettings(true,
                temporaryDirectory.resolve("missing/api.jar").toString(),
                temporaryDirectory.resolve("missing/application.yml").toString(),"java -jar api.jar",19095,""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.view().getInterfaceSettings().isEnabled()).isFalse();
    }

    @Test
    void showsStartupChecksAfterDeploymentWithoutReusingTheStopStage() throws Exception {
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat-stage-order"));
        Files.createDirectories(tomcat.resolve("webapps"));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome(tomcat.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        MiddlewareRuntime runtime = new FakeMiddleware() {
            @Override public void operateTomcat(ToolkitConfig ignored, String action, OperationListener listener) {
                if ("START".equals(action)) {
                    throw new IllegalStateException("frontend unavailable");
                }
            }

            @Override public void startTomcatForWar(ToolkitConfig ignored, OperationListener listener) {
                listener.onStage("TOMCAT", "SUCCEEDED", "listening");
            }
        };
        PackageUpgradeService service = new PackageUpgradeService(config, temporaryDirectory.resolve("stage-work"),
                runtime, new FakeInterface(), new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("stage-records"))), Runnable::run, Instant::now);
        Path war = zip("WEB-INF/web.xml", "<web-app/>");
        PackageUpgradeView.Upload upload = service.beginUpload("WAR", "longshine.war", Files.size(war));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(war));
        service.completeUpload(upload.getId());

        PackageUpgradeView result = service.start("WAR", false, "admin");

        assertThat(result.getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(result.getActiveJob().getStages()).extracting(PackageUpgradeView.Stage::getKey)
                .containsExactly("UPLOAD", "BACKUP", "STOP", "DEPLOY", "START", "RUNTIME_TOMCAT");
        assertThat(result.getActiveJob().getStages()).filteredOn(stage -> "RUNTIME_TOMCAT".equals(stage.getKey()))
                .singleElement().satisfies(stage -> assertThat(stage.getLabel()).isEqualTo("Tomcat 启动"));
    }

    @Test
    void missingUploadedWarDoesNotStopTomcatOrRemoveExpandedApplication() throws Exception {
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat-missing-upload"));
        Path webapps = Files.createDirectories(tomcat.resolve("webapps"));
        Path expanded = Files.createDirectory(webapps.resolve("longshine"));
        Path marker = Files.write(expanded.resolve("keep.txt"), new byte[]{1});
        Path current = Files.write(webapps.resolve("longshine.war"), new byte[]{2});
        Path work = temporaryDirectory.resolve("missing-upload-work");
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome(tomcat.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        java.util.List<String> actions = new java.util.ArrayList<>();
        MiddlewareRuntime runtime = new FakeMiddleware() {
            @Override public void operateTomcat(ToolkitConfig ignored, String action, OperationListener listener) {
                actions.add(action);
            }
        };
        PackageUpgradeService service = new PackageUpgradeService(config, work, runtime, new FakeInterface(),
                new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("missing-upload-records"))),
                Runnable::run, Instant::now);
        Path war = zip("WEB-INF/web.xml", "<web-app/>");
        PackageUpgradeView.Upload upload = service.beginUpload("WAR", "longshine.war", Files.size(war));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(war));
        service.completeUpload(upload.getId());
        Files.delete(work.resolve("package-upgrade/uploads/war.war"));

        assertThat(service.start("WAR", false, "admin").getActiveJob().getStatus()).isEqualTo("FAILED");
        assertThat(actions).isEmpty();
        assertThat(marker).exists();
        assertThat(Files.readAllBytes(current)).containsExactly(2);
    }

    @Test
    void reportsNativeApplicationFailureDuringWarStartup() throws Exception {
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat-start-failure"));
        Files.createDirectories(tomcat.resolve("webapps"));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome(tomcat.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        MiddlewareRuntime runtime = new FakeMiddleware() {
            @Override public void startTomcatForWar(ToolkitConfig ignored, OperationListener listener) {
                listener.onStage("TOMCAT", "SUCCEEDED", "listening");
                listener.onStage("APPLICATION", "FAILED", "unavailable");
                throw new IllegalStateException("application failed");
            }
        };
        PackageUpgradeService service = new PackageUpgradeService(config, temporaryDirectory.resolve("startup-work"),
                runtime, new FakeInterface(), new ExecutionRecordService(new JsonExecutionRecordRepository(
                temporaryDirectory.resolve("startup-records"))), Runnable::run, Instant::now);
        Path war = zip("WEB-INF/web.xml", "<web-app/>");
        PackageUpgradeView.Upload upload = service.beginUpload("WAR", "longshine.war", Files.size(war));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(war));
        service.completeUpload(upload.getId());
        PackageUpgradeView.Job job = service.start("WAR", false, "admin").getActiveJob();
        assertThat(job.getStatus()).isEqualTo("FAILED");
        assertThat(job.getStages()).noneMatch(stage -> "WAITING".equals(stage.getStatus())
                || "RUNNING".equals(stage.getStatus()));
        assertThat(job.getStages()).filteredOn(stage -> "RUNTIME_APPLICATION".equals(stage.getKey()))
                .singleElement().satisfies(stage -> assertThat(stage.getStatus()).isEqualTo("FAILED"));
        assertThat(job.getStages()).noneMatch(stage -> "RUNTIME_FRONTEND".equals(stage.getKey()));
    }

    @Test
    void uploadsChecksAndDeploysAFrontEndPackageWithAVisibleBaseline() throws Exception {
        Path frontend = temporaryDirectory.resolve("webapp"); Files.createDirectories(frontend);
        Files.write(frontend.resolve("index.html"), "old".getBytes(StandardCharsets.UTF_8));
        PackageUpgradeService service = service(frontend);
        Path zip = zip("index.html", "new");
        PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "webapp.zip", Files.size(zip));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(zip)); service.completeUpload(upload.getId());

        PackageUpgradeView result = service.start("FRONTEND", false, "admin");

        assertThat(new String(Files.readAllBytes(frontend.resolve("index.html")), StandardCharsets.UTF_8)).isEqualTo("new");
        assertThat(result.getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(result.getRecords()).extracting(PackageUpgradeView.Record::getMessage)
                .contains("程序包操作完成", "升级前版本");
    }

    @Test
    void keepsTheNewPackageAndUpgradeBaselineAsDifferentRollbackArtifacts() throws Exception {
        Path frontend = temporaryDirectory.resolve("webapp-artifacts"); Files.createDirectories(frontend);
        Files.write(frontend.resolve("index.html"), "old".getBytes(StandardCharsets.UTF_8));
        PackageUpgradeService service = service(frontend);
        Path zip = zip("index.html", "new");
        PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "webapp.zip", Files.size(zip));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(zip));
        service.completeUpload(upload.getId());

        PackageUpgradeView result = service.start("FRONTEND", false, "admin");

        assertThat(result.getRecords()).filteredOn(record -> "FRONTEND".equals(record.getKind()))
                .hasSize(2)
                .extracting(PackageUpgradeView.Record::getPackagePath)
                .doesNotHaveDuplicates();
        PackageUpgradeView.Record baseline = result.getRecords().stream()
                .filter(record -> "BASELINE".equals(record.getOperation())).findFirst().get();
        PackageUpgradeView rolledBack = service.rollback(baseline.getId(), "admin");
        assertThat(rolledBack.getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(new String(Files.readAllBytes(frontend.resolve("index.html")), StandardCharsets.UTF_8))
                .isEqualTo("old");
        assertThat(rolledBack.getRecords()).filteredOn(record -> record.getPackagePath() != null)
                .allSatisfy(record -> assertThat(record.getPackagePath()).endsWith(".zip.bak"));
    }

    @Test
    void rejectsAnExpiredRollbackVersionWithoutANullPathFailure() throws Exception {
        Path frontend = Files.createDirectories(temporaryDirectory.resolve("expired-frontend"));
        Files.write(frontend.resolve("index.html"), "baseline".getBytes(StandardCharsets.UTF_8));
        PackageUpgradeService service = service(frontend);
        for (String version : new String[]{"first", "second", "third"}) {
            Path zip = zip("index.html", version);
            PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "webapp.zip", Files.size(zip));
            service.appendUpload(upload.getId(), 0L, Files.readAllBytes(zip));
            service.completeUpload(upload.getId());
            service.start("FRONTEND", false, "admin");
        }
        PackageUpgradeView.Record expired = service.view().getRecords().stream()
                .filter(record -> "SUCCEEDED".equals(record.getStatus()) && record.getPackagePath() == null).findFirst().get();
        assertThatThrownBy(() -> service.rollback(expired.getId(), "admin"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("历史版本不可回滚");
    }

    @Test
    void removesUnreferencedWarBackupWhenAnUpgradeFailsAfterBackup() throws Exception {
        Path tomcat = temporaryDirectory.resolve("tomcat-failed-upgrade");
        Path webapps = Files.createDirectories(tomcat.resolve("webapps"));
        Files.write(webapps.resolve("longshine.war"), "current".getBytes(StandardCharsets.UTF_8));
        Path frontend = Files.createDirectories(temporaryDirectory.resolve("webapp-failed-upgrade"));
        Path work = temporaryDirectory.resolve("work-failed-upgrade");
        Path versions = Files.createDirectories(work.resolve("package-upgrade/versions/war"));
        Path orphan = versions.resolve("war_old.war.bak");
        Files.write(orphan, "orphan".getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setFrontendDirectory(frontend.toString());
        config.getInitialization().getPaths().setTomcatHome(tomcat.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("records-failed-upgrade")));
        PackageUpgradeService service = new PackageUpgradeService(config, work,
                new FailingTomcatMiddleware(), new FakeInterface(), records, Runnable::run, Instant::now);
        Path war = zip("WEB-INF/web.xml", "<web-app/>\n");
        PackageUpgradeView.Upload upload = service.beginUpload("WAR", "longshine.war", Files.size(war));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(war));
        service.completeUpload(upload.getId());

        PackageUpgradeView result = service.start("WAR", false, "admin");

        assertThat(result.getActiveJob().getStatus()).isEqualTo("FAILED");
        assertThat(orphan).doesNotExist();
        PackageUpgradeView.Record baseline = result.getRecords().stream()
                .filter(record -> "BASELINE".equals(record.getOperation())).findFirst().get();
        assertThat(java.nio.file.Paths.get(baseline.getPackagePath())).isRegularFile();
        try (java.util.stream.Stream<Path> files = Files.list(versions)) {
            assertThat(files.count()).isEqualTo(1L);
        }
        assertThat(result.getActiveJob().getStages()).filteredOn(stage -> "BACKUP".equals(stage.getKey()))
                .singleElement().satisfies(stage -> assertThat(stage.getStatus()).isEqualTo("SUCCEEDED"));
        assertThat(result.getActiveJob().getStages()).filteredOn(stage -> "STOP".equals(stage.getKey()))
                .singleElement().satisfies(stage -> assertThat(stage.getStatus()).isEqualTo("FAILED"));
        assertThat(result.getActiveJob().getLog()).contains("备份当前版本", "停止现有进程", "stop failed");
    }

    @Test
    void acceptsAndDeploysTheHrFrontendEntryNameCaseInsensitively() throws Exception {
        Path frontend = temporaryDirectory.resolve("case-webapp"); Files.createDirectories(frontend);
        Files.write(frontend.resolve("Login.html"), "old".getBytes(StandardCharsets.UTF_8));
        PackageUpgradeService service = service(frontend);
        Path zip = zip("webapp/Login.html", "new");
        PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "webapp.zip", Files.size(zip));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(zip));

        service.completeUpload(upload.getId());
        PackageUpgradeView result = service.start("FRONTEND", false, "admin");

        assertThat(new String(Files.readAllBytes(frontend.resolve("Login.html")), StandardCharsets.UTF_8)).isEqualTo("new");
        assertThat(result.getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
    }

    @Test
    void acceptsAFrontendZipWithLegacyGbkEntryNames() throws Exception {
        Path frontend = temporaryDirectory.resolve("gbk-webapp"); Files.createDirectories(frontend);
        Files.write(frontend.resolve("index.html"), "old".getBytes(StandardCharsets.UTF_8));
        PackageUpgradeService service = service(frontend);
        Path zip = temporaryDirectory.resolve("gbk-webapp.zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip), Charset.forName("GBK"))) {
            out.putNextEntry(new ZipEntry("webapp/中文目录/说明.txt"));
            out.write("说明".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("webapp/Login.html"));
            out.write("new".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "webapp.zip", Files.size(zip));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(zip));

        service.completeUpload(upload.getId());
        PackageUpgradeView result = service.start("FRONTEND", false, "admin");

        assertThat(result.getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(frontend.resolve("中文目录/说明.txt")).isRegularFile();
    }

    @Test
    void rejectsDoubleWebappDirectoryInsteadOfSilentlyRepairingIt() throws Exception {
        PackageUpgradeService service = service(temporaryDirectory.resolve("webapp"));
        Path zip = zip("webapp/webapp/index.html", "bad");
        PackageUpgradeView.Upload upload = service.beginUpload("FRONTEND", "webapp.zip", Files.size(zip));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(zip));
        assertThatThrownBy(() -> service.completeUpload(upload.getId())).hasMessageContaining("双层目录");
    }

    @Test
    void verifiesAndPersistsInterfacePackageSettingsWithoutStartingIt() throws Exception {
        Path frontend = Files.createDirectories(temporaryDirectory.resolve("webapp-settings"));
        Path jar = zip("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n");
        Path application = temporaryDirectory.resolve("interface-application.yml");
        Files.write(application, "server:\n  port: 19090\n".getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = ToolkitConfig.defaults(); config.setInitializationState("READY");
        config.getInitialization().getPaths().setFrontendDirectory(frontend.toString());
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        config.getInitialization().getModules().put("INTERFACE",new ToolkitConfig.ModuleState("SKIPPED","已跳过此模块","","before"));
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath); store.save(config);
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records-settings")));
        PackageUpgradeService service = new PackageUpgradeService(config, store, temporaryDirectory.resolve("work-settings"),
                new FakeMiddleware(), new FakeInterface(), records, Runnable::run, Instant::now);

        PackageUpgradeView view = service.saveInterfaceSettings(true, jar.toString(), application.toString(),
                "nohup java -jar interface.jar > nohup.out 2>&1 &", 19090,
                "http://127.0.0.1:19090/health", 450);

        assertThat(view.getPackages().get("INTERFACE").isAvailable()).isTrue();
        assertThat(store.load().getInitialization().getInterfacePackage().isVerified()).isTrue();
        assertThat(store.load().getInitialization().getInterfacePackage().getConfigPath()).isEqualTo(application.toString());
        assertThat(store.load().getInitialization().getModules().get("INTERFACE").getStatus()).isEqualTo("PASSED");
        assertThat(view.getInterfaceSettings().getStartupTimeoutSeconds()).isEqualTo(450);
        assertThat(store.load().getInitialization().getInterfacePackage().getStartupTimeoutSeconds()).isEqualTo(450);
        assertThatThrownBy(() -> service.saveInterfaceSettings(true, jar.toString(), application.toString(),
                "nohup java -jar interface.jar > nohup.out 2>&1 &", null, "", 450))
                .hasMessageContaining("端口");
        assertThat(store.load().getInitialization().getInterfacePackage().getPort()).isEqualTo(19090);
        assertThatThrownBy(() -> service.saveInterfaceSettings(true, jar.toString(), application.toString(),
                "java -jar interface.jar", 19090, "", 1)).hasMessageContaining("30 至 1800");
        assertThat(store.load().getInitialization().getInterfacePackage().getStartupTimeoutSeconds()).isEqualTo(450);
    }

    @Test
    void verifiesTheInjectedApplicationConfigurationInsteadOfOnlyRehashingTheOutputWar() throws Exception {
        Path frontend = Files.createDirectories(temporaryDirectory.resolve("webapp-inject"));
        Path externalConfig = temporaryDirectory.resolve("application.yml");
        Files.write(externalConfig, "spring:\n  profiles: hr3\n".getBytes(StandardCharsets.UTF_8));
        Path injectionDirectory = Files.createDirectories(temporaryDirectory.resolve("injected"));
        Path war = zip("WEB-INF/classes/application.yml", "old: value\n");

        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setApplicationConfigPath(externalConfig.toString());
        config.getInitialization().getPaths().setFrontendDirectory(frontend.toString());
        config.getInitialization().getPaths().setInjectionDirectory(injectionDirectory.toString());
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("records-inject")));
        PackageUpgradeService service = new PackageUpgradeService(config, temporaryDirectory.resolve("work-inject"),
                new FakeMiddleware(), new FakeInterface(), records, Runnable::run, Instant::now);

        PackageUpgradeView.Upload upload = service.beginUpload("INJECT", "longshine.war", Files.size(war));
        service.appendUpload(upload.getId(), 0L, Files.readAllBytes(war));
        service.completeUpload(upload.getId());
        PackageUpgradeView result = service.start("INJECT", false, "admin");

        Path output = injectionDirectory.resolve("longshine.war");
        try (ZipFile zip = new ZipFile(output.toFile())) {
            byte[] actual = readAll(zip, zip.getEntry("WEB-INF/classes/application.yml"));
            assertThat(actual).isEqualTo(Files.readAllBytes(externalConfig));
        }
        assertThat(result.getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(result.getActiveJob().getLog()).contains("配置文件 SHA-256", "输出 WAR SHA-256");
        assertThat(result.getRecords()).allSatisfy(record -> assertThat(record.getPackagePath()).isNull());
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
    void recordsAnInterruptedPackageOperationFromThePreviousProcess() throws Exception {
        Path work = temporaryDirectory.resolve("work-interrupted");
        Path marker = work.resolve("package-upgrade/active-job.json");
        Files.createDirectories(marker.getParent());
        Files.write(marker, ("{\"id\":\"package-job-1\",\"kind\":\"WAR\",\"operation\":\"UPGRADE\"," +
                "\"executor\":\"admin\",\"startedAt\":\"2026-09-27T01:02:03Z\"}")
                .getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = ToolkitConfig.defaults(); config.setInitializationState("READY");
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("records-interrupted")));

        PackageUpgradeService service = new PackageUpgradeService(config, work, new FakeMiddleware(),
                new FakeInterface(), records, Runnable::run, Instant::now);

        assertThat(marker).doesNotExist();
        assertThat(service.view().getRecords()).singleElement().satisfies(record -> {
            assertThat(record.getStatus()).isEqualTo("INTERRUPTED");
            assertThat(record.getKind()).isEqualTo("WAR");
        });
        assertThat(records.query(new ExecutionRecordFilter(null, null, "PACKAGE", null,
                "INTERRUPTED", null, null, 1, 20)).getRecords())
                .singleElement().satisfies(record -> assertThat(record.getErrorCategory()).isEqualTo("INTERRUPTED"));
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
