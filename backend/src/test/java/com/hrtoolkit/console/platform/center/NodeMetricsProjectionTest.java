package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.transport.NodeReadOperation;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class NodeMetricsProjectionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    static ObjectNode view(String range) {
        ObjectNode view = JSON.createObjectNode().put("range", range).put("startAt", 0).put("endAt", 86400000)
                .put("gapThresholdMillis", 750000).put("cpuCores", 4).put("selectedDiskId", "disk@/")
                .putNull("diskError").putNull("historyError").put("credential", "PRIVATE_SECRET");
        view.putObject("current").put("timestamp", 86400000).put("cpuPercent", 20).put("memoryPercent", 50)
                .put("memoryUsedBytes", 100).put("memoryTotalBytes", 200).putNull("cpuError").putNull("memoryError");
        com.fasterxml.jackson.databind.node.ArrayNode cpu = view.putArray("cpuSeries"), memory = view.putArray("memorySeries");
        for (int i = 0; i <= 288; i++) { cpu.addObject().put("timestamp", i*300000L).put("value", 20.5); memory.addObject().put("timestamp", i*300000L).put("value", 50.5); }
        view.putArray("disks").addObject().put("id", "disk@/").put("device", "disk").put("mountPoint", "/")
                .put("totalBytes", 1000).put("usedBytes", 600).put("usableBytes", 400).put("usedPercent", 60.0).put("secret", "PRIVATE_DISK");
        view.putObject("logUsage").put("bytes", 123).put("sampledAt", 86400000).putNull("error");
        view.putArray("logSeries").addObject().put("timestamp", 86400000).put("value", 123.0);
        return view;
    }
    private JsonNode project(ObjectNode data) { return NodeReadProjection.project("node-a", NodeReadOperation.METRICS_VIEW, JSON.createObjectNode().put("range", "24h"), data); }
    @Test void projectsCompleteHistoryDisksAndKnownFieldsWithoutRawNodeErrors() {
        ObjectNode view = view("24h"); view.put("historyError", "PRIVATE_ERROR");
        JsonNode result = project(view);
        assertThat(result.path("cpuSeries").size()).isEqualTo(289);
        assertThat(result.path("logSeries").get(0).path("value").asDouble()).isEqualTo(123);
        assertThat(result.path("selectedDiskId").asText()).isEqualTo("disk@/");
        assertThat(result.toString()).doesNotContain("PRIVATE");
    }
    @Test void rejectsWrongRangeForeignDiskAndImpossibleValues() {
        ObjectNode data = view("1h"); assertThatThrownBy(() -> project(data)).isInstanceOf(CenterHostProbes.Unavailable.class);
        data.put("range", "24h").put("selectedDiskId", "not-present"); assertThatThrownBy(() -> project(data)).isInstanceOf(CenterHostProbes.Unavailable.class);
        data.put("selectedDiskId", "disk@/"); ((ObjectNode)data.path("disks").get(0)).put("usableBytes", 900);
        assertThatThrownBy(() -> project(data)).isInstanceOf(CenterHostProbes.Unavailable.class);
    }
}
