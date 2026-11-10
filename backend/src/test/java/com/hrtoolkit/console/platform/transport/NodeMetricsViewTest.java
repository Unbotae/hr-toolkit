package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.metrics.*;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.Collections;
import static org.assertj.core.api.Assertions.*;

class NodeMetricsViewTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();

    @Test void viewRequiresExactlyOneStrictRange() throws Exception {
        NodeReadOperation view = NodeReadOperation.parse("metrics.view");
        assertThat(view.feature()).isEqualTo("metrics.read");
        for (String range : new String[]{"60s", "1h", "24h"})
            assertThat(view.arguments(json.createObjectNode().put("range", range)).path("range").asText()).isEqualTo(range);
        for (String invalid : new String[]{"{}", "{\"range\":\"1H\"}", "{\"range\":null}", "{\"range\":60}",
                "{\"range\":\"60s\",\"path\":\"/etc\"}", "{\"range\":\"7d\"}"})
            assertThatThrownBy(() -> view.arguments(json.readTree(invalid))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void oldReadServiceHasNoImplicitHistoryAndClearlyRejectsView() throws Exception {
        NodeReadOperation view = NodeReadOperation.parse("metrics.view");
        try (NodeReadService service = new NodeReadService(RuntimeEdition.REGULAR, Collections.emptyMap())) {
            assertThatThrownBy(() -> service.execute(view, json.createObjectNode().put("range", "60s")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("工作目录");
            assertThat(service.execute(NodeReadOperation.METRICS_CURRENT, json.createObjectNode()).has("timestamp")).isTrue();
        }
        try (java.util.stream.Stream<Path> files = Files.list(root)) { assertThat(files.count()).isZero(); }
    }

    @Test void workServiceReturnsPersistedRangesAndCurrentWithoutExtraSampling() throws Exception {
        long now = System.currentTimeMillis();
        Path work = root.resolve("read-state");
        MetricHistoryRepository history = new MetricHistoryRepository(work.resolve("metrics"));
        for (int i = 1; i <= 864; i++)
            history.append(new ResourceSample(now - i * 100_000L, 23.0, 44.0, 440L, 1000L, null, null));
        try (NodeReadService service = workService(work)) {
            NodeReadOperation view = NodeReadOperation.parse("metrics.view");
            for (String range : new String[]{"60s", "1h", "24h"}) {
                JsonNode result = service.execute(view, json.createObjectNode().put("range", range));
                assertThat(result.path("range").asText()).isEqualTo(range);
                assertThat(result.has("disks")).isTrue();
                assertThat(result.has("selectedDiskId")).isTrue();
                assertThat(result.has("diskError")).isTrue();
                assertThat(result.has("historyError")).isTrue();
                assertThat(result.path("cpuSeries").size()).isLessThanOrEqualTo(289);
                if (!"60s".equals(range)) assertThat(result.path("cpuSeries").size()).isPositive();
            }
            JsonNode first = service.execute(view, json.createObjectNode().put("range", "60s")).path("current");
            assertThat(service.execute(NodeReadOperation.METRICS_CURRENT, json.createObjectNode())).isEqualTo(first);
            assertThat(service.execute(view, json.createObjectNode().put("range", "60s")).path("current")).isEqualTo(first);
        }
        assertThat(history.query(now, System.currentTimeMillis(), 0L)).hasSize(1);
        try (NodeReadService isolated = workService(root.resolve("other"))) {
            JsonNode result = isolated.execute(NodeReadOperation.parse("metrics.view"), json.createObjectNode().put("range", "24h"));
            assertThat(result.path("cpuSeries").size()).isLessThanOrEqualTo(1);
            assertThat(result.path("logUsage").path("bytes").isNull()).isTrue();
            assertThat(result.path("logUsage").path("error").asText()).isNotEmpty();
        }
    }

    @Test void preservesBothInclusiveBoundaryBucketsAndTheCompleteOriginalView() throws Exception {
        long now = java.time.Instant.parse("2026-11-11T00:00:00Z").toEpochMilli();
        MetricHistoryRepository history = new MetricHistoryRepository(root.resolve("boundary-history"));
        for (int i = 1; i <= 288; i++)
            history.append(new ResourceSample(now - i * 300_000L, 23.0, 44.0, 440L, 1000L, null, null));
        ResourceMetricsService resources = new ResourceMetricsService(
                () -> new ResourceSample(now, 31.0, 54.0, 540L, 1000L, null, null), history,
                () -> new com.hrtoolkit.console.features.host.HostSnapshot("Linux", "1", "x86_64", "host", 4,
                        1000, 500, Collections.emptyList()),
                new com.hrtoolkit.console.platform.config.ToolkitConfig(), () -> java.time.Instant.ofEpochMilli(now));
        resources.refresh();
        JsonNode original = json.valueToTree(resources.view(MetricRange.TWENTY_FOUR_HOURS));
        assertThat(original.path("cpuSeries")).hasSize(289);
        assertThat(original.path("memorySeries")).hasSize(289);
        try (NodeReadService service = new NodeReadService(RuntimeEdition.REGULAR, Collections.emptyMap())) {
            java.lang.reflect.Field resourceField = NodeReadService.class.getDeclaredField("resources");
            resourceField.setAccessible(true);
            resourceField.set(service, resources);
            JsonNode view = service.execute(NodeReadOperation.METRICS_VIEW, json.createObjectNode().put("range", "24h"));
            assertThat(view.path("cpuSeries")).hasSize(289);
            assertThat(view.path("memorySeries")).hasSize(289);
            assertThat(view).isEqualTo(original);
            assertThat(view.path("cpuSeries").get(0).path("timestamp").asLong()).isEqualTo(now - 86_400_000L);
            assertThat(view.path("cpuSeries").get(288).path("timestamp").asLong()).isEqualTo(now);
        }
    }

    @Test void oversizedDiskCollectionReturnsOnlyFixedFailureCodeInsteadOfPartialSuccess() throws Exception {
        try (NodeReadService service = workService(root.resolve("wire-size"))) {
            java.lang.reflect.Field resourceField = NodeReadService.class.getDeclaredField("resources");
            resourceField.setAccessible(true);
            ResourceMetricsService resources = (ResourceMetricsService) resourceField.get(service);
            java.lang.reflect.Field hostField = ResourceMetricsService.class.getDeclaredField("host");
            hostField.setAccessible(true);
            java.util.List<com.hrtoolkit.console.features.host.HostSnapshot.Disk> disks = new java.util.ArrayList<>();
            JsonNode belowLimit = null;
            int count = 0;
            for (; count < 300; count++) {
                String mount = "/mnt/" + new String(new char[180]).replace('\0', 'a') + count;
                disks.add(new com.hrtoolkit.console.features.host.HostSnapshot.Disk("/dev/" + count, mount, 1000, 500));
                hostField.set(resources, new com.hrtoolkit.console.features.host.HostSnapshot("Linux", "1", "x86_64", "host",
                        4, 1000, 500, disks));
                if (json.writeValueAsBytes(resources.view(MetricRange.SIXTY_SECONDS)).length > 60000) break;
                belowLimit = service.execute(NodeReadOperation.METRICS_VIEW, json.createObjectNode().put("range", "60s"));
                assertThat(belowLimit.path("disks").size()).isEqualTo(disks.size());
            }
            assertThat(count).isBetween(1, 299);
            assertThat(belowLimit).isNotNull();
            assertThat(json.writeValueAsBytes(belowLimit).length).isLessThanOrEqualTo(60000);
            java.util.concurrent.atomic.AtomicReference<JsonNode> response = new java.util.concurrent.atomic.AtomicReference<>();
            assertThatCode(() -> response.set(service.execute(NodeReadOperation.METRICS_VIEW,
                    json.createObjectNode().put("range", "60s")))).doesNotThrowAnyException();
            assertThat(response.get()).isEqualTo(json.createObjectNode().put("failed", true).put("code", "METRICS_VIEW_TOO_LARGE"));
        }
    }

    private NodeReadService workService(Path work) throws Exception {
        return new NodeReadService(RuntimeEdition.REGULAR, Collections.emptyMap(), work);
    }
}
