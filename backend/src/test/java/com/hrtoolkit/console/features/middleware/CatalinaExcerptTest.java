package com.hrtoolkit.console.features.middleware;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.assertThat;

class CatalinaExcerptTest {
    @TempDir Path work;

    @Test void journalIsBoundToTheUnitAndTheCompletedOperationWindow() throws Exception {
        Path home = Files.createDirectories(work.resolve("tomcat"));
        java.time.Instant[] times = new java.time.Instant[2];
        CatalinaExcerpt excerpt = new CatalinaExcerpt(work, home, "START", "WAR", "hr1.service",
                (target, unit, start, finish) -> {
                    assertThat(target).isEqualTo(home.toRealPath());
                    assertThat(unit).isEqualTo("hr1.service");
                    times[0] = start; times[1] = finish;
                    return "该服务输出\n";
                });
        excerpt.refresh("RUNNING");
        assertThat(times[0]).isNull();
        excerpt.refresh("FAILED");
        JsonNode saved = CatalinaExcerpt.latest(work, home.toString());
        assertThat(saved.path("logSource").asText()).isEqualTo("JOURNAL");
        assertThat(saved.path("startedAt").asText()).isEqualTo(times[0].toString());
        assertThat(saved.path("finishedAt").asText()).isEqualTo(times[1].toString());
        assertThat(saved.path("text").asText()).isEqualTo("该服务输出\n");

        CatalinaExcerpt missing = new CatalinaExcerpt(work, home, "STOP", "MIDDLEWARE", "hr1.service",
                (target, unit, start, finish) -> { throw new java.io.IOException("服务归属未能核对"); });
        missing.refresh("SUCCEEDED");
        saved = CatalinaExcerpt.latest(work, home.toString());
        assertThat(saved.path("text").asText()).isEmpty();
        assertThat(saved.path("notice").asText()).contains("服务归属未能核对");
    }

    @Test void freezesOnlyBoundOperationOutputAcrossWorkerReads() throws Exception {
        Path home = Files.createDirectories(work.resolve("tomcat"));
        Path file = Files.createDirectories(home.resolve("logs")).resolve("catalina.out");
        Files.write(file, "Earlier startup\n".getBytes(StandardCharsets.UTF_8));
        CatalinaExcerpt excerpt = new CatalinaExcerpt(work, home, "START", "WAR", null, TomcatJournal::readEntries);
        String expected = "本次启动\r\nSecond line\n";
        Files.write(file, expected.getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        excerpt.refresh("SUCCEEDED");
        Files.write(file, "later output".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        JsonNode saved = CatalinaExcerpt.latest(work, home.toString());
        assertThat(saved.path("text").asText()).isEqualTo(expected);
        assertThat(saved.path("source").asText()).isEqualTo("WAR");
        assertThat(saved.path("state").asText()).isEqualTo("SUCCEEDED");
        assertThat(CatalinaExcerpt.latest(work, work.toString())).isNull();

        CatalinaExcerpt stop = new CatalinaExcerpt(work, home, "STOP", "MIDDLEWARE", null, TomcatJournal::readEntries);
        assertThat(CatalinaExcerpt.latest(work, home.toString()).path("text").asText()).isEmpty();
        Files.write(file, "stop failure".getBytes(StandardCharsets.UTF_8), StandardOpenOption.TRUNCATE_EXISTING);
        stop.refresh("FAILED");
        assertThat(CatalinaExcerpt.latest(work, home.toString()).path("text").asText()).isEqualTo("stop failure");
    }
}
