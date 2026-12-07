package com.hrtoolkit.console.features.database.upgrade;

import com.hrtoolkit.console.features.records.ExecutionRecordFilter;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseUpgradeServiceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void uploadsOrderedChunksAndPublishesInspectedMetadata() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        DatabaseUpgradeService service = service(runtime, direct());
        byte[] content = "sqlite-updtab".getBytes(StandardCharsets.UTF_8);

        DatabaseUpgradeView.Upload upload = service.beginUpload("UpdTabSql.db", content.length, "admin");
        service.appendUpload(upload.getId(), 0L, Arrays.copyOfRange(content, 0, 6));
        service.appendUpload(upload.getId(), 6L, Arrays.copyOfRange(content, 6, content.length));
        DatabaseUpgradeView view = service.completeUpload(upload.getId());

        assertThat(view.getFile().isPresent()).isTrue();
        assertThat(view.getFile().getName()).isEqualTo("UpdTabSql.db");
        assertThat(view.getFile().getSizeBytes()).isEqualTo(content.length);
        assertThat(view.getFile().getSha256()).hasSize(64);
        assertThat(view.getFile().getScriptCount()).isEqualTo(15);
        assertThat(view.getFile().getMinDate()).isEqualTo("2026-01-01 00:00:00");
        assertThat(runtime.inspected).isTrue();
    }

    @Test
    void preflightUsesVerifiedDatabaseWithoutExecutingScripts() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        DatabaseUpgradeService service = service(runtime, direct());
        uploadValidFile(service);

        DatabaseUpgradeView.Job job = service.start("PREFLIGHT", "2026-01-01 00:00:00", "", "admin").getJob();

        assertThat(runtime.lastRequest.isDryRun()).isTrue();
        assertThat(runtime.lastRequest.getDatabase().getUrl()).isEqualTo("jdbc:dm://127.0.0.1:5236/HR3");
        assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(job.getCandidateScripts()).isEqualTo(2);
        assertThat(job.getMessage()).contains("预检完成");
        assertThat(job.getStages()).extracting(DatabaseUpgradeView.Stage::getStatus)
                .containsExactly("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "WAITING", "WAITING");
        DatabaseUpgradeService reopened = service(runtime, direct());
        assertThat(reopened.start("EXECUTE", "2026-01-01 00:00:00", "", "admin").getJob()
                .getStages().get(3).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(reopened.start("EXECUTE", "", "", "admin").getJob()
                .getStages().get(3).getStatus()).isEqualTo("SKIPPED");
        ToolkitConfig other = configured();
        other.getInitialization().getDatabase().setUsername("OTHER");
        DatabaseUpgradeService rebound = new DatabaseUpgradeService(other, temporaryDirectory.resolve("work"), runtime,
                records(), direct(), Instant::now);
        assertThat(rebound.start("EXECUTE", "2026-01-01 00:00:00", "", "admin").getJob()
                .getStages().get(3).getStatus()).isEqualTo("SKIPPED");
        byte[] replacement = "replaced".getBytes(StandardCharsets.UTF_8);
        DatabaseUpgradeView.Upload upload = reopened.beginUpload("UpdTabSql.db", replacement.length, "admin");
        reopened.appendUpload(upload.getId(), 0L, replacement);
        reopened.completeUpload(upload.getId());
        assertThat(reopened.start("EXECUTE", "2026-01-01 00:00:00", "", "admin").getJob()
                .getStages().get(3).getStatus()).isEqualTo("SKIPPED");
    }

    @Test void dateOnlyRangeCoversMidnightAndTheWholeLastDayForNativeExclusiveLowerBound() throws Exception {
        FakeRuntime runtime=new FakeRuntime(); DatabaseUpgradeService service=service(runtime,direct()); uploadValidFile(service);
        service.start("PREFLIGHT","2026-10-28","2026-10-28","admin");
        assertThat(runtime.lastRequest.getBegin()).isEqualTo("2026-10-27 23:59:59.999999999");
        assertThat(runtime.lastRequest.getEnd()).isEqualTo("2026-10-28 23:59:59.999999999");
        java.time.LocalDateTime lower=java.time.LocalDateTime.parse(runtime.lastRequest.getBegin().replace(' ','T'));
        java.time.LocalDateTime upper=java.time.LocalDateTime.parse(runtime.lastRequest.getEnd().replace(' ','T'));
        assertThat(java.time.LocalDateTime.parse("2026-10-28T00:00:00").isAfter(lower)).isTrue();
        assertThat(java.time.LocalDateTime.parse("2026-10-28T23:59:59.999999999").isAfter(upper)).isFalse();
    }

    @Test
    void classifiesSqlFailureAndKeepsNativeFailureList() throws Exception {
        FakeRuntime runtime = new FakeRuntime(); runtime.failScript = true;
        ExecutionRecordService records = records();
        DatabaseUpgradeService service = new DatabaseUpgradeService(configured(), temporaryDirectory.resolve("work"),
                runtime, records, direct(), Instant::now);
        uploadValidFile(service);

        DatabaseUpgradeView.Job job = service.start("EXECUTE", "", "", "admin").getJob();

        assertThat(job.getStatus()).isEqualTo("FAILED");
        assertThat(job.getErrorCategory()).isEqualTo("SCRIPT");
        assertThat(job.getFailedCount()).isEqualTo(1);
        assertThat(new String(Files.readAllBytes(service.fullLog(job.getId())),StandardCharsets.UTF_8)).doesNotContain("secret","fixture-password");
        assertThat(new String(Files.readAllBytes(service.failureLog(job.getId())),StandardCharsets.UTF_8)).doesNotContain("secret","fixture-password");
        assertThat(job.getFailures()).anyMatch(value -> value.contains("bad.sql"));
        assertThat(records.query(new ExecutionRecordFilter(null, null, "DATABASE", null,
                null, null, null, 1, 50)).getRecords()).hasSize(1);
    }

    @Test
    void rejectsReversedOrInvalidDateOnlyRangesWithoutStartingRunner() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        DatabaseUpgradeService service = service(runtime, direct());
        uploadValidFile(service);
        assertThatThrownBy(() -> service.start("PREFLIGHT", "2026-10-29", "2026-10-28", "admin"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("结束日期不能早于开始日期");
        assertThatThrownBy(() -> service.start("PREFLIGHT", "2026-02-30", "2026-10-28", "admin"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("开始日期格式");
        assertThat(runtime.lastRequest).isNull();
    }

    @Test
    void rejectsConcurrentJobsAndInvalidDateRange() throws Exception {
        HoldingExecutor executor = new HoldingExecutor();
        DatabaseUpgradeService service = service(new FakeRuntime(), executor);
        uploadValidFile(service);
        service.start("EXECUTE", "2026-03-01 00:00:00", "2026-03-02 00:00:00", "admin");

        assertThatThrownBy(() -> service.start("PREFLIGHT", "", "", "admin"))
                .hasMessageContaining("正在执行");
        DatabaseUpgradeService other = service(new FakeRuntime(), direct());
        uploadValidFile(other);
        assertThatThrownBy(() -> other.start("PREFLIGHT", "2026-03-02 00:00:00",
                "2026-03-01 00:00:00", "admin")).hasMessageContaining("结束日期");
    }

    @Test
    void closesItsOwnedWorkerExecutor() {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        DatabaseUpgradeService service = service(new FakeRuntime(), worker);

        service.close();

        assertThat(worker.isShutdown()).isTrue();
    }

    @Test
    void anAcceptedJobRetainsItsVerifiedTargetWhileWaitingForItsWorker() throws Exception {
        ToolkitConfig config = configured();
        FakeRuntime runtime = new FakeRuntime();
        AtomicReference<Runnable> queued = new AtomicReference<>();
        DatabaseUpgradeService service = new DatabaseUpgradeService(config, temporaryDirectory.resolve("bound-job"),
                runtime, records(), queued::set, Instant::now);
        uploadValidFile(service);
        service.start("PREFLIGHT", "", "", "admin");
        config.getInitialization().getDatabase().setUrl("jdbc:dm://other.invalid:5236/OTHER");
        config.getInitialization().getDatabase().setDatabase("OTHER");
        queued.get().run();
        assertThat(runtime.lastRequest.getDatabase().getUrl()).isEqualTo("jdbc:dm://127.0.0.1:5236/HR3");
        assertThat(service.view().getJob().getStatus()).isEqualTo("SUCCEEDED");
    }

    @Test
    void aNewWorkerReadsTheLastCompletedResultAndItsOriginalLogs() throws Exception {
        Path work = temporaryDirectory.resolve("reopened-job");
        FakeRuntime runtime = new FakeRuntime();
        DatabaseUpgradeService first = new DatabaseUpgradeService(configured(), work, runtime, records(), direct(), Instant::now);
        uploadValidFile(first);
        String id = first.start("PREFLIGHT", "", "", "admin").getJob().getId();
        first.close();
        DatabaseUpgradeService second = new DatabaseUpgradeService(configured(), work, new FakeRuntime(), records(), direct(), Instant::now);
        assertThat(second.view().getJob()).isNotNull();
        assertThat(second.view().getJob().getId()).isEqualTo(id);
        assertThat(second.view().getJob().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(new String(Files.readAllBytes(second.fullLog(id)), StandardCharsets.UTF_8)).contains("candidate scripts=2");
    }

    @Test
    void revocationBeforePublishingLeavesThePreviouslyInspectedUpgradeFile() throws Exception {
        Path work = temporaryDirectory.resolve("revoked-upload");
        DatabaseUpgradeService service = new DatabaseUpgradeService(configured(), work, new FakeRuntime(),
                records(), direct(), Instant::now);
        uploadValidFile(service);
        String previous = service.view().getFile().getSha256();
        byte[] next = "another-layout".getBytes(StandardCharsets.UTF_8);
        String id = service.beginUpload("UpdTabSql.db", next.length, "admin").getId();
        service.appendUpload(id, 0, next);
        assertThatThrownBy(() -> service.completeUpload(id, () -> false)).hasMessageContaining("授权");
        assertThat(service.view().getFile().getSha256()).isEqualTo(previous);
        assertThat(work.resolve("database-upgrade/data/.UpdTabSql.db.uploading")).doesNotExist();
    }

    @Test
    void retainsAnUncertainNodeExecutionUntilItsResultCanBeReconciled() throws Exception {
        Path work = temporaryDirectory.resolve("node-uncertain-execution");
        FakeRuntime originalRuntime = new FakeRuntime();
        DatabaseUpgradeService first = new DatabaseUpgradeService(configured(), work, originalRuntime,
                records(), new HoldingExecutor(), Instant::now, true);
        uploadValidFile(first);
        String id = first.start("EXECUTE", "", "", "admin").getJob().getId();
        assertThat(originalRuntime.lastRequest).isNull();
        first.close();
        FakeRuntime replacementRuntime = new FakeRuntime();
        DatabaseUpgradeService second = new DatabaseUpgradeService(configured(), work, replacementRuntime,
                records(), direct(), Instant::now, true);
        assertThat(second.view().getJob().getId()).isEqualTo(id);
        assertThat(second.view().getJob().getStatus()).isEqualTo("INTERRUPTED");
        assertThatThrownBy(() -> second.start("EXECUTE", "", "", "admin")).hasMessageContaining("待核查");
        assertThat(replacementRuntime.lastRequest).isNull();
        assertThat(work.resolve("database-upgrade/active-job.json")).exists();
    }

    @Test
    void refusesAnOldBindingAndNeverReplaysAnAcceptedIntentAfterRestart() throws Exception {
        Path work = temporaryDirectory.resolve("node-intents");
        ToolkitConfig config = configured();
        FakeRuntime firstRuntime = new FakeRuntime();
        DatabaseUpgradeService first = new DatabaseUpgradeService(config, work, firstRuntime,
                records(), direct(), Instant::now, true);
        uploadValidFile(first);
        String revision = first.view().getDatabase().getBindingRevision();
        String intent = "8e5450c7-d025-4b41-914a-a8d31a404ea5";
        config.getInitialization().getDatabase().setDatabase("ANOTHER_BOUND_SCHEMA");
        assertThatThrownBy(() -> first.start("EXECUTE", "", "", "admin", intent, revision))
                .hasMessageContaining("绑定已变化");
        assertThat(firstRuntime.lastRequest).isNull();
        String currentRevision = first.view().getDatabase().getBindingRevision();
        assertThat(first.start("EXECUTE", "", "", "admin", intent, currentRevision).getJob().getStatus())
                .isEqualTo("SUCCEEDED");
        first.close();
        FakeRuntime replacementRuntime = new FakeRuntime();
        DatabaseUpgradeService second = new DatabaseUpgradeService(config, work, replacementRuntime,
                records(), direct(), Instant::now, true);
        assertThat(second.start("EXECUTE", "", "", "admin", intent, currentRevision).getJob().getId()).isEqualTo(intent);
        assertThat(replacementRuntime.lastRequest).isNull();
        assertThat(records().query(null).getRecords()).singleElement().satisfies(record ->
                assertThat(record.getId()).isEqualTo(intent));
    }

    @Test
    void recoversTheKnownCompletionWhenOnlyTheAuditWriteWasInterrupted() throws Exception {
        Path work = temporaryDirectory.resolve("audit-recovery");
        Path index = temporaryDirectory.resolve("records");
        DatabaseUpgradeService first = new DatabaseUpgradeService(configured(), work, new FakeRuntime(),
                ExecutionRecordService.readSharedHistory(new JsonExecutionRecordRepository(index)), direct(), Instant::now, true);
        uploadValidFile(first);
        String id = first.start("PREFLIGHT", "", "", "admin").getJob().getId();
        assertThat(first.view().getJob().getStatus()).isEqualTo("INTERRUPTED");
        first.close();
        DatabaseUpgradeService second = new DatabaseUpgradeService(configured(), work, new FakeRuntime(),
                records(), direct(), Instant::now, true);
        assertThat(second.view().getJob().getId()).isEqualTo(id);
        assertThat(second.view().getJob().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(records().query(null).getRecords()).singleElement().satisfies(record ->
                assertThat(record.getResult()).isEqualTo("SUCCEEDED"));
        assertThat(work.resolve("database-upgrade/active-job.json")).doesNotExist();
    }

    @Test
    void replacesAnUploadSessionAfterTenMinutesWithoutActivity() throws Exception {
        AtomicReference<Instant> clock = new AtomicReference<Instant>(Instant.parse("2026-09-27T01:00:00Z"));
        Path work = temporaryDirectory.resolve("work-stale-upload");
        DatabaseUpgradeService service = new DatabaseUpgradeService(configured(), work, new FakeRuntime(),
                records(), direct(), clock::get);
        DatabaseUpgradeView.Upload abandoned = service.beginUpload("UpdTabSql.db", 10L, "admin");
        service.appendUpload(abandoned.getId(), 0L, new byte[] { 1, 2, 3 });

        clock.set(clock.get().plus(11L, ChronoUnit.MINUTES));
        DatabaseUpgradeView.Upload replacement = service.beginUpload("UpdTabSql.db", 5L, "admin");

        assertThat(replacement.getId()).isNotEqualTo(abandoned.getId());
        assertThat(Files.size(work.resolve("database-upgrade/data/.UpdTabSql.db.uploading"))).isZero();
    }

    @Test
    void recordsAnInterruptedUpgradeFromThePreviousProcess() throws Exception {
        Path work = temporaryDirectory.resolve("work-interrupted");
        Path marker = work.resolve("database-upgrade/active-job.json");
        Path jobDirectory = work.resolve("database-upgrade/jobs/upgrade-interrupted");
        Files.createDirectories(marker.getParent());
        Files.write(marker, ("{\"id\":\"job-1\",\"mode\":\"EXECUTE\",\"executor\":\"admin\"," +
                "\"startedAt\":\"2026-09-27T01:02:03Z\",\"directory\":\"" +
                jobDirectory.toString().replace("\\", "\\\\") + "\"}").getBytes(StandardCharsets.UTF_8));
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("records-interrupted")));

        new DatabaseUpgradeService(configured(), work, new FakeRuntime(), records, direct(), Instant::now);

        assertThat(marker).doesNotExist();
        assertThat(jobDirectory.resolve("output.log")).exists();
        assertThat(records.query(new ExecutionRecordFilter(null, null, "DATABASE", null,
                "INTERRUPTED", null, null, 1, 20)).getRecords())
                .singleElement().satisfies(record -> {
                    assertThat(record.getOperation()).isEqualTo("执行数据库升级");
                    assertThat(record.getErrorCategory()).isEqualTo("INTERRUPTED");
                });
    }

    private void uploadValidFile(DatabaseUpgradeService service) {
        byte[] content = "valid".getBytes(StandardCharsets.UTF_8);
        DatabaseUpgradeView.Upload upload = service.beginUpload("UpdTabSql.db", content.length, "admin");
        service.appendUpload(upload.getId(), 0L, content);
        service.completeUpload(upload.getId());
    }

    private DatabaseUpgradeService service(FakeRuntime runtime, Executor executor) {
        return new DatabaseUpgradeService(configured(), temporaryDirectory.resolve("work"), runtime,
                records(), executor, Instant::now);
    }
    private ExecutionRecordService records() {
        return new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records")));
    }
    private static Executor direct() { return Runnable::run; }
    private static ToolkitConfig configured() {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setDatabaseVerified(true);
        config.getInitialization().setDatabaseType("DM");
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        database.setType("DM"); database.setHost("127.0.0.1"); database.setPort(5236);
        database.setDatabase("HR3"); database.setUsername("HR3"); database.setPassword("secret");
        database.setUrl("jdbc:dm://127.0.0.1:5236/HR3");
        return config;
    }

    private static final class FakeRuntime implements UpdTabRuntime {
        boolean inspected, failScript; RunRequest lastRequest;
        @Override public Inspection inspect(Path file) {
            inspected = true;
            return new Inspection(Arrays.asList(new ScriptGroup("dm", 12, "2026-01-01 00:00:00", "2026-02-01 00:00:00"),
                    new ScriptGroup("mysql", 3, "2026-01-05 00:00:00", "2026-02-03 00:00:00")));
        }
        @Override public RunResult run(RunRequest request, LineListener listener) throws Exception {
            lastRequest = request;
            listener.onLine("candidate scripts=2");
            listener.onLine("[1/2] Sql_ID=1 good.sql"); listener.onLine("  ok");
            if (failScript) {
                listener.onLine("[2/2] Sql_ID=2 bad.sql");
                listener.onLine("  failed: SQLSyntaxErrorException: secret password=fixture-password");
                listener.onLine("done. ok=1, skipped=0, failed=1");
                Path failure = request.getJobDirectory().resolve("DBUpdateLog.txt");
                Files.write(failure, "bad.sql: syntax error secret IDENTIFIED BY fixture-password".getBytes(StandardCharsets.UTF_8));
                return new RunResult(1, failure);
            }
            listener.onLine("[2/2] Sql_ID=2 another.sql"); listener.onLine("  ok");
            listener.onLine("done. ok=2, skipped=0, failed=0");
            return new RunResult(0, null);
        }
    }
    private static final class HoldingExecutor implements Executor { @Override public void execute(Runnable command) { } }
}
