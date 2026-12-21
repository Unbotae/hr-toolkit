package com.hrtoolkit.console.features.logs;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LogCenterServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void doesNotSplitUtf8CharactersBetweenIncrementalChunks() throws Exception {
        Path root=Files.createDirectories(temporaryDirectory.resolve("unicode-chunks"));
        Path file=root.resolve("longshine.error.log");
        StringBuilder text=new StringBuilder("AB");
        for(int n=0;n<200000;n++) text.append("中文");
        text.append('\n');
        Files.write(file,text.toString().getBytes(StandardCharsets.UTF_8));
        LogCenterService service=service(root,null);
        String id=service.sources().get(0).getId();
        StringBuilder actual=new StringBuilder();
        long offset=0;
        while(offset<Files.size(file)) {
            LogChunk chunk=service.read(id,offset);
            assertThat(chunk.getEndOffset()).isGreaterThan(offset);
            actual.append(chunk.getContent()); offset=chunk.getEndOffset();
        }
        assertThat(actual.toString().equals(text.toString())).as("UTF-8 chunk reconstruction must match the original text").isTrue();
    }

    @Test
    void detectsALargerRotatedFileIndependentlyForEachReader() throws Exception {
        Path root=Files.createDirectories(temporaryDirectory.resolve("rotation"));
        Path file=root.resolve("longshine.error.log");
        Files.write(file,"old\n".getBytes(StandardCharsets.UTF_8));
        LogCenterService service=service(root,null);
        String id=service.sources().get(0).getId();
        LogChunk first=service.read(id,0);
        org.junit.jupiter.api.Assumptions.assumeTrue(first.getFileKey()!=null,
                "This filesystem does not expose file identity; verify inode rotation in the Linux lab");
        Files.move(file,root.resolve("old.log"));
        Files.write(file,"new line 1\nnew line 2\n".getBytes(StandardCharsets.UTF_8));
        LogChunk rotated=service.read(id,first.getEndOffset(),first.getFileKey());
        assertThat(rotated.isReset()).isTrue();
        assertThat(rotated.getContent()).startsWith("new line 1");
        assertThat(service.read(id,first.getEndOffset(),first.getFileKey()).isReset()).isTrue();
        assertThat(service.read(id,rotated.getEndOffset(),rotated.getFileKey()).isReset()).isFalse();
    }

    @Test
    void discoversCurrentApplicationLogsAndTomcatLogWithoutArchivedDuplicates() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("log_path"));
        Path error = Files.createDirectories(logRoot.resolve("error"));
        Path info = Files.createDirectories(logRoot.resolve("info"));
        Files.write(error.resolve("longshine.error.2026-09-25.0.log"), "old".getBytes(StandardCharsets.UTF_8));
        Files.write(error.resolve("longshine.error.log"), "current error".getBytes(StandardCharsets.UTF_8));
        Files.write(info.resolve("longshine.info.log"), "current info".getBytes(StandardCharsets.UTF_8));
        Path tomcatHome = Files.createDirectories(temporaryDirectory.resolve("tomcat"));
        Path catalina = Files.createDirectories(tomcatHome.resolve("logs")).resolve("catalina.out");
        Files.write(catalina, "started".getBytes(StandardCharsets.UTF_8));

        LogCenterService service = service(logRoot, tomcatHome);
        List<LogSource> sources = service.sources();

        assertThat(sources).extracting(LogSource::getLabel)
                .containsExactly("error", "info", "catalina.out");
        assertThat(sources).extracting(LogSource::getPath)
                .doesNotContain(error.resolve("longshine.error.2026-09-25.0.log").toString());
    }

    @Test
    void keepsOnlyTheNewestDatedLogAsTheCurrentSource() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("log_path"));
        Path druid = Files.createDirectories(logRoot.resolve("audit"));
        Path older = druid.resolve("druid-2026-09-01.log");
        Path current = druid.resolve("druid-2026-09-28.log");
        Files.write(older, "old".getBytes(StandardCharsets.UTF_8));
        Files.write(current, "current".getBytes(StandardCharsets.UTF_8));

        List<LogSource> sources = service(logRoot, null).sources();

        assertThat(sources).extracting(LogSource::getPath)
                .containsExactly(current.toString());
        assertThat(sources).extracting(LogSource::getLabel)
                .containsExactly("audit");
    }

    @Test
    void hidesDruidFromDefaultDiscoveryWithoutDeletingItsFiles() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("druid-hidden"));
        Path file = Files.createDirectories(root.resolve("druid")).resolve("druid.log");
        Files.write(file, "still present".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("longshine.druid.log"), new byte[0]);
        Files.write(root.resolve("longshine.druid.2026-10-28.0.log"), new byte[0]);
        LogCenterService service = service(root, null);
        assertThat(service.sources()).isEmpty();
        assertThat(service.historyFiles()).isEmpty();
        assertThat(Files.readAllBytes(file)).isEqualTo("still present".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void readsAnInitialTailThenOnlyAppendedBytes() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path error = Files.createDirectories(logRoot.resolve("error"));
        Path file = error.resolve("longshine.error.log");
        Files.write(file, "line-1\nline-2\n".getBytes(StandardCharsets.UTF_8));
        LogCenterService service = service(logRoot, null);
        String id = service.sources().get(0).getId();

        LogChunk initial = service.read(id, -1L);
        assertThat(initial.getContent()).isEqualTo("line-1\nline-2\n");
        assertThat(initial.getEndOffset()).isEqualTo(Files.size(file));

        Files.write(file, "line-3 中文\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        LogChunk appended = service.read(id, initial.getEndOffset());
        assertThat(appended.getContent()).isEqualTo("line-3 中文\n");
        assertThat(appended.isReset()).isFalse();
    }

    @Test
    void resetsToTheNewTailWhenTheFileWasTruncated() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path error = Files.createDirectories(logRoot.resolve("error"));
        Path file = error.resolve("longshine.error.log");
        Files.write(file, "old-content-that-is-long\n".getBytes(StandardCharsets.UTF_8));
        LogCenterService service = service(logRoot, null);
        String id = service.sources().get(0).getId();
        long priorOffset = Files.size(file);
        Files.write(file, "new\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.TRUNCATE_EXISTING);

        LogChunk chunk = service.read(id, priorOffset);

        assertThat(chunk.isReset()).isTrue();
        assertThat(chunk.getResetReason()).isEqualTo("文件已截断，已从新文件末尾继续");
        assertThat(chunk.getContent()).isEqualTo("new\n");
    }

    @Test
    void rejectsRetiredCustomSourcesAndOutsidePaths() throws Exception {
        Path root = Files.createDirectory(temporaryDirectory.resolve("logs"));
        Path outside = Files.write(temporaryDirectory.resolve("outside.log"), new byte[0]);
        String encoded = java.util.Base64.getUrlEncoder().encodeToString(outside.toString().getBytes(StandardCharsets.UTF_8));
        try (LogCenterService logs = service(root, null)) {
            assertThatThrownBy(() -> logs.read("custom:" + encoded, -1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> logs.read("managed:" + encoded, -1)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void returnsExactlyTheMostRecentTwoHundredLines() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path error = Files.createDirectories(logRoot.resolve("error"));
        Path file = error.resolve("longshine.error.log");
        StringBuilder content = new StringBuilder();
        for (int index = 1; index <= 240; index++) content.append("line-").append(index).append('\n');
        Files.write(file, content.toString().getBytes(StandardCharsets.UTF_8));
        LogCenterService service = service(logRoot, null);

        String recent = new String(service.recentLines(service.sources().get(0).getId(), 200), StandardCharsets.UTF_8);

        assertThat(recent).startsWith("line-41\n").endsWith("line-240\n");
        assertThat(recent.split("\n")).hasSize(200);
    }

    @Test
    void listsCurrentAndArchivedFilesByTypeDateAndSegment() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path error = Files.createDirectories(logRoot.resolve("error"));
        Files.write(error.resolve("longshine.error.log"), "current".getBytes(StandardCharsets.UTF_8));
        Files.write(error.resolve("longshine.error.2026-09-25.0.log"), "old-0".getBytes(StandardCharsets.UTF_8));
        Files.write(error.resolve("longshine.error.2026-09-25.1.log"), "old-1".getBytes(StandardCharsets.UTF_8));
        Files.write(error.resolve("ignored.txt"), "ignored".getBytes(StandardCharsets.UTF_8));

        LogCenterService service = service(logRoot, null);
        String textId = "managed:" + java.util.Base64.getUrlEncoder().encodeToString(
                error.resolve("ignored.txt").toString().getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> service.historyDownload(textId)).isInstanceOf(IllegalArgumentException.class);
        List<HistoryLogFile> files = service.historyFiles();

        assertThat(files).extracting(HistoryLogFile::getFileName).containsExactly(
                "longshine.error.log",
                "longshine.error.2026-09-25.1.log",
                "longshine.error.2026-09-25.0.log");
        assertThat(files.get(0).isCurrent()).isTrue();
        assertThat(files.get(1).getLogDate()).isEqualTo("2026-09-25");
        assertThat(files.get(1).getSegment()).isEqualTo(1);
    }

    @Test
    void readsLargeHistoryFilesInLineAlignedSegments() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path info = Files.createDirectories(logRoot.resolve("info"));
        Path file = info.resolve("longshine.info.2026-09-25.0.log");
        StringBuilder content = new StringBuilder();
        for (int index = 1; index <= 18000; index++) {
            content.append(String.format("2026-09-25 10:00:%02d INFO line-%05d payload payload payload\n", index % 60, index));
        }
        Files.write(file, content.toString().getBytes(StandardCharsets.UTF_8));
        LogCenterService service = service(logRoot, null);
        String id = service.historyFiles().get(0).getId();

        HistoryLogChunk first = service.readHistory(id, 0L);
        HistoryLogChunk second = service.readHistory(id, first.getNextOffset());

        assertThat(first.isHasNext()).isTrue();
        assertThat(first.getStartLineNumber()).isEqualTo(1L);
        assertThat(first.getContent()).startsWith("2026-09-25 10:00:01 INFO line-00001").endsWith("\n");
        assertThat(second.getStartOffset()).isEqualTo(first.getNextOffset());
        assertThat(second.getStartLineNumber()).isGreaterThan(1L);
        assertThat(second.getContent()).doesNotStartWith("2026-09-25 10:00:01 INFO line-00001");
    }

    @Test
    void seeksPrefixedAndPlainEntryTimesWithoutMatchingContinuationLines() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("log-times"));
        Path file = root.resolve("longshine.performance.2026-12-07.0.log");
        String first = "[PERFORMANCE] 2026-12-07 11:37:56:267 耗时\r\n"
                + "SQL text mentions 2099-01-01 00:00:00\r\n"
                + "    at application.Service.method(Service.java:10)\r\n";
        String second = "[PERFORMANCE] 2026-12-07 11:37:57:043 耗时\r\n";
        String third = "2026-12-07T11:38:00,500 plain entry\r\n";
        Files.write(file, (first + second + third).getBytes(StandardCharsets.UTF_8));
        try (LogCenterService logs = service(root, null)) {
            String id = logs.historyFiles().get(0).getId();
            long secondOffset = first.getBytes(StandardCharsets.UTF_8).length;
            long thirdOffset = secondOffset + second.getBytes(StandardCharsets.UTF_8).length;
            assertThat(logs.findHistoryTime(id, "2026-12-07 11:37:57")).isEqualTo(secondOffset);
            assertThat(logs.findHistoryTime(id, "2026-12-07 11:37:57.044")).isEqualTo(thirdOffset);
            assertThat(logs.findHistoryTime(id, "2026-12-07 11:38:00.500")).isEqualTo(thirdOffset);
            assertThat(logs.readHistory(id, secondOffset).getStartLineNumber()).isEqualTo(4);
        }
    }

    @Test
    void findsTextInEitherDirectionAndJumpsToTimestamp() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path error = Files.createDirectories(logRoot.resolve("error"));
        Path file = error.resolve("longshine.error.2026-09-25.0.log");
        String content = "2026-09-25 10:00:00 INFO first\n"
                + "2026-09-25 10:05:00 ERROR first failure\n"
                + "2026-09-25 10:10:00 INFO middle\n"
                + "2026-09-25 10:15:00 ERROR second failure\n";
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        LogCenterService service = service(logRoot, null);
        String id = service.historyFiles().get(0).getId();

        HistoryLogMatch first = service.findHistory(id, "ERROR", 0L, true, false);
        HistoryLogMatch second = service.findHistory(id, "ERROR", first.getNextOffset(), true, false);
        HistoryLogMatch previous = service.findHistory(id, "ERROR", second.getOffset(), false, false);
        long timestampOffset = service.findHistoryTime(id, "2026-09-25 10:10:00");

        assertThat(first.getLine()).contains("first failure");
        assertThat(first.getLineNumber()).isEqualTo(2L);
        assertThat(second.getLine()).contains("second failure");
        assertThat(second.getLineNumber()).isEqualTo(4L);
        assertThat(previous.getOffset()).isEqualTo(first.getOffset());
        HistoryLogChunk timestampChunk = service.readHistory(id, timestampOffset);
        assertThat(timestampChunk.getContent()).startsWith("2026-09-25 10:10:00");
        assertThat(timestampChunk.getStartLineNumber()).isEqualTo(3L);
    }

    @Test
    void searchesOneLogTypeAcrossDateSegmentsWithContextAndAbsoluteLines() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path error = Files.createDirectories(logRoot.resolve("error"));
        Files.write(error.resolve("longshine.error.2026-09-24.0.log"),
                ("2026-09-24 08:00:00 INFO outside\n").getBytes(StandardCharsets.UTF_8));
        Files.write(error.resolve("longshine.error.2026-09-25.0.log"),
                ("2026-09-25 09:00:00 INFO before first\n"
                        + "2026-09-25 09:00:01 ERROR EmployeeId missing\n"
                        + "2026-09-25 09:00:02 INFO after first\n").getBytes(StandardCharsets.UTF_8));
        Files.write(error.resolve("longshine.error.2026-09-25.1.log"),
                ("2026-09-25 10:00:00 WARN before second\n"
                        + "2026-09-25 10:00:01 ERROR employeeId duplicate\n"
                        + "2026-09-25 10:00:02 INFO after second\n").getBytes(StandardCharsets.UTF_8));
        LogCenterService service = service(logRoot, null);

        LogSearchView started = service.startSearch(new LogSearchRequest(
                "error", "2026-09-25", "2026-09-25", "employeeId", false, false));
        LogSearchView completed = awaitSearch(service, started.getId());

        assertThat(completed.getState()).isEqualTo("COMPLETED");
        assertThat(completed.getTotalFiles()).isEqualTo(2);
        assertThat(completed.getScannedFiles()).isEqualTo(2);
        assertThat(completed.getMatches()).hasSize(2);
        assertThat(completed.getMatches()).extracting(LogSearchHit::getFileName).containsExactly(
                "longshine.error.2026-09-25.0.log", "longshine.error.2026-09-25.1.log");
        assertThat(completed.getMatches().get(0).getLineNumber()).isEqualTo(2L);
        assertThat(completed.getMatches().get(0).getBefore()).contains("before first");
        assertThat(completed.getMatches().get(0).getAfter()).contains("after first");
    }

    @Test
    void supportsExactCaseSensitiveSearchAndStopping() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path info = Files.createDirectories(logRoot.resolve("info"));
        Files.write(info.resolve("longshine.info.2026-09-25.0.log"),
                ("needle\nNeedle\nprefix needle suffix\n").getBytes(StandardCharsets.UTF_8));
        LogCenterService service = service(logRoot, null);

        LogSearchView exact = awaitSearch(service, service.startSearch(new LogSearchRequest(
                "info", "2026-09-25", "2026-09-25", "needle", true, true)).getId());

        assertThat(exact.getMatches()).hasSize(1);
        assertThat(exact.getMatches().get(0).getLine()).isEqualTo("needle");
        LogSearchView stopped = service.stopSearch(service.startSearch(new LogSearchRequest(
                "info", "2026-09-25", "2026-09-25", "needle", false, false)).getId());
        assertThat(stopped.getState()).isIn("STOPPING", "STOPPED", "COMPLETED");
    }

    @Test
    void rejectsNewSearchesAfterClose() throws Exception {
        Path logRoot = Files.createDirectories(temporaryDirectory.resolve("logs-close"));
        Path info = Files.createDirectories(logRoot.resolve("info"));
        Files.write(info.resolve("longshine.info.log"), "ready\n".getBytes(StandardCharsets.UTF_8));
        LogCenterService service = service(logRoot, null);

        service.close();

        assertThatThrownBy(() -> service.startSearch(new LogSearchRequest(
                "info", "2026-09-27", "2026-09-27", "ready", false, false)))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
    }

    @Test
    void includesNonstandardLiveFilesInTodaysHistoryAndSearchExactlyOnce() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("app-logs"));
        Path category = Files.createDirectories(root.resolve("error"));
        Files.write(category.resolve("customer-error.log"), "第一行\n刚刚出错\n".getBytes(StandardCharsets.UTF_8));
        Files.write(category.resolve("longshine.error.log"), "标准流\n".getBytes(StandardCharsets.UTF_8));
        Path home = Files.createDirectories(temporaryDirectory.resolve("tomcat"));
        Path tomcatLogs = Files.createDirectories(home.resolve("logs"));
        Files.write(tomcatLogs.resolve("catalina.2020-01-01.log"), "旧归档\n".getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().setLogDirectory(root.toString());
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome(home.toString());
        try (LogCenterService logs = new LogCenterService(config, com.hrtoolkit.console.platform.usage.UsageJournal.disabled())) {
            String today = java.time.LocalDate.now().toString();
            LogSearchView search = logs.startSearch(new LogSearchRequest("error", today, today, "刚刚", false, false));
            LogSearchView result = awaitSearch(logs, search.getId());
            assertThat(result.getTotalFiles()).isEqualTo(2);
            assertThat(result.getMatches()).hasSize(1);
            LogSearchHit hit = result.getMatches().get(0);
            assertThat(logs.readHistory(hit.getFileId(), hit.getOffset()).getContent()).startsWith("刚刚出错");
            assertThat(logs.historyFiles()).filteredOn(f -> f.getFileName().equals("catalina.2020-01-01.log"))
                    .extracting(HistoryLogFile::getLogDate).containsExactly("2020-01-01");
        }
    }
    private LogSearchView awaitSearch(LogCenterService service, String id) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            LogSearchView view = service.searchView(id);
            if (!"RUNNING".equals(view.getState()) && !"STOPPING".equals(view.getState())) return view;
            Thread.sleep(10L);
        }
        throw new AssertionError("log search did not finish");
    }

    private LogCenterService service(Path logRoot, Path tomcatHome) {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().setLogDirectory(logRoot.toString());
        config.getInitialization().setMiddlewareType(tomcatHome == null ? "OTHER" : "TOMCAT");
        if (tomcatHome != null) config.getInitialization().getPaths().setTomcatHome(tomcatHome.toString());
        return new LogCenterService(config);
    }

    @Test
    void boundsAnOversizeLineAndPreservesOffsetsAfterCrLf() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("large"));
        byte[] oversized = new byte[1024 * 1024 + 64];
        java.util.Arrays.fill(oversized, (byte) 'x');
        Path file = Files.write(root.resolve("longshine.error.log"), oversized);
        Files.write(file, "\r\n下一行\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        try (LogCenterService logs = service(root, null)) {
            String id = logs.sources().get(0).getId();
            HistoryLogMatch first = logs.findHistory(id, "xx", 0, true, true);
            assertThat(first.getLine().length()).isLessThan(oversized.length);
            assertThat(first.getLine()).contains("截断");
            assertThat(first.getNextOffset()).isEqualTo(oversized.length + 2);
            HistoryLogMatch next = logs.findHistory(id, "下一行", first.getNextOffset(), true, true);
            assertThat(next.getLineNumber()).isEqualTo(2);
            assertThat(next.getOffset()).isEqualTo(first.getNextOffset());
        }
    }

}
