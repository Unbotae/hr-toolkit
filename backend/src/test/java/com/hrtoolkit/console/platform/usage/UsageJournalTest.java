package com.hrtoolkit.console.platform.usage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.records.*;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

class UsageJournalTest {
    @TempDir Path root;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ToolkitConfig config = ToolkitConfig.defaults();

    @Test void projectsCompletedBusinessRecordsWithoutSqlPasswordsContentsOrProcessLogs() throws Exception {
        config.getInitialization().setApplicationName("测试HR");
        UsageJournal journal = new UsageJournal(root.resolve("usage"), config);
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(root.resolve("records")), journal);
        Map<String,String> parameters = new LinkedHashMap<String,String>();
        parameters.put("sql", "select 'private-business-value' from A01");
        parameters.put("password", "private-password"); parameters.put("rowCount", "124");
        Instant at = Instant.now();
        ExecutionRecord record = records.record(new ExecutionRecordInput("DATABASE", "数据库终端", "执行 SQL", "GD", "admin",
                "SUCCEEDED", "private-business-value", null, parameters, Collections.singletonMap("password", "private-password"),
                Collections.emptyList(), "private-process-log", Collections.emptyList(), Collections.emptyList(), at, at.plusMillis(50)));
        List<String> lines = lines();
        assertThat(lines).hasSize(1);
        JsonNode event = JSON.readTree(lines.get(0));
        assertThat(event.path("application").asText()).isEqualTo("测试HR");
        assertThat(event.path("actor").asText()).isEqualTo("admin");
        assertThat(event.path("result").asText()).isEqualTo("SUCCEEDED");
        assertThat(event.path("recordId").asText()).isEqualTo(record.getId());
        assertThat(event.path("details").path("rowCount").asLong()).isEqualTo(124);
        assertThat(lines.get(0)).doesNotContain("private-business", "private-password", "private-process", "select '");
        new ExecutionRecordService(new JsonExecutionRecordRepository(root.resolve("records")), journal);
        assertThat(lines()).hasSize(1);
    }

    @Test void excludesTerminalAndEarlyDownloadRegistrationAndIgnoresNonterminalStates() throws Exception {
        UsageJournal journal = new UsageJournal(root.resolve("usage"), config);
        for (String[] item : new String[][]{{"TERMINAL","Shell 会话","SUCCEEDED"},
                {"FILES","下载文件","SUCCEEDED"},{"DATABASE","执行 SQL","RUNNING"}}) {
            ExecutionRecord record = event(item[0], item[1], item[2]); journal.accept(record);
        }
        assertThat(lines()).isEmpty();
    }

    @Test void rotatesByDaySizeAndTotalBudgetAcrossRestartAndKeepsUnownedFiles() throws Exception {
        Path dir = root.resolve("usage"); Files.createDirectories(dir);
        Files.write(dir.resolve("usage-2020-01-01.00000.jsonl"), "old\n".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("user-important.txt"), "keep".getBytes(StandardCharsets.UTF_8));
        AtomicReference<Instant> clock = new AtomicReference<Instant>(Instant.parse("2026-10-16T00:00:00Z"));
        UsageJournal journal = new UsageJournal(dir, config, clock::get, 1024, 4096, 30);
        for (int i=0;i<25;i++) journal.accept(event("FILES", "上传文件", "SUCCEEDED"));
        assertThat(Files.exists(dir.resolve("usage-2020-01-01.00000.jsonl"))).isFalse();
        assertThat(Files.readAllLines(dir.resolve("user-important.txt"))).containsExactly("keep");
        try (java.util.stream.Stream<Path> paths=Files.list(dir)) {
            List<Path> logs=paths.filter(p->p.toString().endsWith(".jsonl")).collect(Collectors.toList());
            assertThat(logs.size()).isGreaterThan(1);
            long bytes=0; for(Path log:logs){assertThat(Files.size(log)).isLessThanOrEqualTo(1024);bytes+=Files.size(log);}
            assertThat(bytes).isLessThanOrEqualTo(4096);
        }
        clock.set(Instant.parse("2026-10-17T00:00:00Z"));
        new UsageJournal(dir, config, clock::get, 1024,4096,30).accept(event("DATABASE", "备份", "FAILED"));
        assertThat(lines()).allSatisfy(line->assertThatCode(()->JSON.readTree(line)).doesNotThrowAnyException());
        assertThat(Files.exists(dir.resolve("usage-2026-10-17.00000.jsonl"))).isTrue();
    }

    @Test void appendsWholeUtf8LinesUnderConcurrentOperations() throws Exception {
        UsageJournal journal = new UsageJournal(root.resolve("usage"),config);
        ExecutorService pool=Executors.newFixedThreadPool(5);
        try {
            List<Future<?>> futures=new ArrayList<Future<?>>();
            for(int i=0;i<50;i++) futures.add(pool.submit(()->journal.accept(event("FILES","上传中文文件","SUCCEEDED"))));
            for(Future<?> future:futures) future.get(10,TimeUnit.SECONDS);
        } finally {pool.shutdownNow();}
        assertThat(lines()).hasSize(50).allSatisfy(line->assertThatCode(()->JSON.readTree(line)).doesNotThrowAnyException());
    }

    @Test void rollsPastAnInterruptedLastLineWithoutDamagingTheNextCompletedEvent() throws Exception {
        Path dir=Files.createDirectories(root.resolve("usage"));
        Path partial=dir.resolve("usage-2026-10-16.00000.jsonl");
        byte[] content="{\"schema\":1}\n{\"schema\":1,\"unfinished\":".getBytes(StandardCharsets.UTF_8);
        Files.write(partial,content);
        UsageJournal journal=new UsageJournal(dir,config,()->Instant.parse("2026-10-16T12:00:00Z"),1024,4096,30);
        journal.accept(event("FILES","上传文件","SUCCEEDED"));
        assertThat(Files.readAllBytes(partial)).containsExactly(content);
        Path complete=dir.resolve("usage-2026-10-16.00001.jsonl");
        assertThat(Files.exists(complete)).isTrue();
        List<String> values=Files.readAllLines(complete,StandardCharsets.UTF_8);
        assertThat(values).hasSize(1);
        assertThat(JSON.readTree(values.get(0)).path("result").asText()).isEqualTo("SUCCEEDED");
    }

    @Test void canAppendToAnEmptyExistingSegmentWithoutNeedlessRotation() throws Exception {
        Path dir=Files.createDirectories(root.resolve("usage"));
        Path empty=Files.createFile(dir.resolve("usage-2026-10-16.00000.jsonl"));
        new UsageJournal(dir,config,()->Instant.parse("2026-10-16T12:00:00Z"),1024,4096,30)
                .accept(event("FILES","上传文件","SUCCEEDED"));
        assertThat(Files.readAllLines(empty,StandardCharsets.UTF_8)).hasSize(1);
        assertThat(Files.exists(dir.resolve("usage-2026-10-16.00001.jsonl"))).isFalse();
    }

    @Test void brokenUsageDestinationCannotChangeBusinessResult() throws Exception {
        Files.write(root.resolve("usage"),new byte[]{1});
        UsageJournal journal=new UsageJournal(root.resolve("usage"),config);
        ExecutionRecordService records=new ExecutionRecordService(new JsonExecutionRecordRepository(root.resolve("records")),journal);
        Instant at=Instant.now();
        ExecutionRecord record=records.record(new ExecutionRecordInput("FILES","文件传输","上传文件","a.txt","admin",
                "SUCCEEDED","完成",null,Collections.emptyMap(),Collections.emptyMap(),Collections.emptyList(),"",
                Collections.emptyList(),Collections.emptyList(),at,at));
        assertThat(record.getResult()).isEqualTo("SUCCEEDED");
        assertThat(records.query(null).getTotal()).isEqualTo(1);
    }

    @Test void excludesScheduledResultsFromUserUsageButKeepsManualScheduleConfiguration() throws Exception {
        UsageJournal journal=journalForTest();
        ExecutionRecord automatic=event("DATABASE","自动模式备份","SUCCEEDED");
        automatic.setParameters(Collections.singletonMap("kind","SCHEMA_AUTO"));journal.accept(automatic);
        ExecutionRecord cleanup=event("LOGS","自动清理","FAILED");
        cleanup.setParameters(Collections.singletonMap("trigger","SCHEDULED"));journal.accept(cleanup);
        journal.accept(event("SETTINGS","停止自动备份重试","FAILED"));
        journal.accept(event("SETTINGS","保存自动备份设置","SUCCEEDED"));
        assertThat(lines()).hasSize(1).allSatisfy(line->assertThat(line).contains("保存自动备份设置"));
    }

    private UsageJournal journalForTest(){return new UsageJournal(root.resolve("usage"),config);}

    @Test void doesNotFollowAJournalDirectorySymlink() throws Exception {
        Path outside=Files.createDirectories(root.resolve("outside"));
        Path link=root.resolve("usage");
        try {Files.createSymbolicLink(link,outside);}
        catch(UnsupportedOperationException|java.nio.file.FileSystemException|SecurityException denied){
            org.junit.jupiter.api.Assumptions.assumeTrue(false,"Host does not permit symbolic links");
        }
        journalForTest().accept(event("FILES","上传文件","SUCCEEDED"));
        try(java.util.stream.Stream<Path> files=Files.list(outside)){assertThat(files.count()).isZero();}
    }

    private ExecutionRecord event(String module,String operation,String result){
        ExecutionRecord r=new ExecutionRecord(); r.setId(UUID.randomUUID().toString());
        r.setFinishedAt(Instant.now().toString());r.setModule(module);r.setFeature("功能");r.setOperation(operation);
        r.setTarget("/tmp/测试文件.txt");r.setExecutor("admin");r.setResult(result);return r;
    }
    private List<String> lines() throws Exception {
        Path dir=root.resolve("usage"); if(!Files.isDirectory(dir))return Collections.emptyList();
        List<String> result=new ArrayList<String>();
        try(java.util.stream.Stream<Path> paths=Files.list(dir)){
            for(Path p:paths.sorted().collect(Collectors.toList()))if(p.toString().endsWith(".jsonl"))result.addAll(Files.readAllLines(p,StandardCharsets.UTF_8));
        }
        return result;
    }
}
