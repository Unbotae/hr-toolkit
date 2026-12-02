package com.hrtoolkit.console.features.records;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ExecutionRecordServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void persistsImmutableRecordsAndDetailedLogsAcrossRestart() throws Exception {
        ExecutionRecordService service = service();
        Map<String, String> parameters = new LinkedHashMap<String, String>();
        parameters.put("retentionDays", "60");
        parameters.put("password", "must-not-be-written");
        ExecutionRecord created = service.record(new ExecutionRecordInput(
                "LOGS", "日志清理", "立即清理", "应用日志", "admin", "SUCCEEDED",
                "删除 2 个文件", null, parameters,
                Collections.singletonMap("root", "/app/hr3/log_path"),
                Arrays.asList(new ExecutionStep("扫描", "SUCCEEDED", "2026-09-27T01:00:00Z", "8 个文件")),
                "scan complete\ndeleted=2\n", Collections.<String>emptyList(), Collections.<ExecutionArtifact>emptyList(),
                Instant.parse("2026-09-27T01:00:00Z"), Instant.parse("2026-09-27T01:00:02Z")));

        ExecutionRecordService restarted = service();
        ExecutionRecordDetail detail = restarted.detail(created.getId());

        assertThat(detail.getRecord().getParameters()).containsEntry("password", "[REDACTED]");
        assertThat(detail.getRecord().getDurationMillis()).isEqualTo(2000L);
        assertThat(detail.getLog()).contains("deleted=2");
        assertThat(new String(Files.readAllBytes(temporaryDirectory.resolve("records/logs")
                .resolve(created.getId() + ".log")), StandardCharsets.UTF_8)).doesNotContain("must-not-be-written");
    }

    @Test
    void filtersByTimeModuleOperationResultExecutorAndKeyword() throws Exception {
        ExecutionRecordService service = service();
        service.record(input("LOGS", "立即清理", "应用日志", "admin", "SUCCEEDED", "释放 2 MB",
                "2026-09-27T01:00:00Z"));
        service.record(input("DATABASE", "执行升级", "DMDEMO", "operator", "FAILED", "脚本执行失败",
                "2026-09-26T01:00:00Z"));

        ExecutionRecordPage page = service.query(new ExecutionRecordFilter(
                "2026-09-27", "2026-09-27", "LOGS", "立即清理", "SUCCEEDED", "admin", "2 MB", 1, 20));

        assertThat(page.getTotal()).isEqualTo(1);
        assertThat(page.getRecords().get(0).getTarget()).isEqualTo("应用日志");
    }

    @Test
    void exportsTheCurrentFilteredResultWithoutSecrets() throws Exception {
        ExecutionRecordService service = service();
        service.record(input("LOGS", "保存清理设置", "Tomcat 日志", "admin", "SUCCEEDED", "保留 30 天",
                "2026-09-27T01:00:00Z"));

        byte[] csv = service.exportCsv(new ExecutionRecordFilter(
                null, null, "LOGS", null, null, null, null, 1, 100));
        String text = new String(csv, StandardCharsets.UTF_8);

        assertThat(text).startsWith("\uFEFF时间,功能,操作,目标,执行人,结果,耗时,摘要");
        assertThat(text).contains("日志清理", "保存清理设置", "Tomcat 日志");
    }

    @Test
    void prunesOnlyRecordsAndLogsOlderThanTheConfiguredBoundary() throws Exception {
        ExecutionRecordService service = service();
        ExecutionRecord old = service.record(input("LOGS", "立即清理", "应用日志", "admin", "SUCCEEDED", "old",
                "2026-01-01T00:00:00Z"));
        ExecutionRecord boundary = service.record(input("LOGS", "立即清理", "应用日志", "admin", "SUCCEEDED", "boundary",
                "2026-06-01T00:00:00Z"));
        ExecutionRecord recent = service.record(input("LOGS", "立即清理", "应用日志", "admin", "SUCCEEDED", "recent",
                "2026-09-27T00:00:00Z"));

        int removed = service.prune(118, Instant.parse("2026-09-27T00:00:01Z"));

        assertThat(removed).isEqualTo(1);
        assertThat(service.query(null).getRecords()).extracting(ExecutionRecord::getId)
                .containsExactly(recent.getId(), boundary.getId());
        assertThat(Files.exists(temporaryDirectory.resolve("records/logs").resolve(old.getId() + ".log"))).isFalse();
        assertThat(Files.exists(temporaryDirectory.resolve("records/logs").resolve(boundary.getId() + ".log"))).isTrue();
    }

    @Test
    void residentReaderSeesRecordsWrittenByAnotherServiceWithoutRestarting() throws Exception {
        Path root = temporaryDirectory.resolve("records");
        ExecutionRecordService reader = ExecutionRecordService.readSharedHistory(new JsonExecutionRecordRepository(root));
        assertThat(reader.query(null).getTotal()).isZero();

        ExecutionRecord created = service().record(input("MIDDLEWARE", "启动 Tomcat", "isolated target",
                "operator", "SUCCEEDED", "application ready", "2026-11-27T01:00:00Z"));

        assertThat(reader.query(null).getRecords()).extracting(ExecutionRecord::getId).containsExactly(created.getId());
        assertThat(reader.detail(created.getId()).getLog()).isEqualTo("application ready");
        assertThat(reader.logFile(created.getId())).isRegularFile();
        assertThat(new String(reader.exportCsv(null), StandardCharsets.UTF_8)).contains("启动 Tomcat", "operator");
    }

    private ExecutionRecordService service() {
        return new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records")));
    }

    private static ExecutionRecordInput input(String module, String operation, String target, String executor,
                                               String result, String summary, String startedAt) {
        Instant started = Instant.parse(startedAt);
        return new ExecutionRecordInput(module, "日志清理", operation, target, executor, result, summary, null,
                Collections.<String, String>emptyMap(), Collections.<String, String>emptyMap(),
                Collections.<ExecutionStep>emptyList(), summary, Collections.<String>emptyList(),
                Collections.<ExecutionArtifact>emptyList(), started, started.plusSeconds(1));
    }
}
