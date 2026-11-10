package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.transport.NodeReadOperation;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class NodeReadProjectionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SOURCE = "11111111-1111-4111-8111-111111111111";
    private static final JsonNode EMPTY = JSON.createObjectNode();

    @Test void optionalUnknownMetricsStayNullAndImpossibleOrUnsafeNumbersFailClosed() {
        ObjectNode sample = JSON.createObjectNode().put("timestamp", 1000);
        JsonNode result = NodeReadProjection.project("node-a", NodeReadOperation.METRICS_CURRENT, EMPTY, sample);
        assertThat(result.path("cpuPercent").isNull()).isTrue();
        assertThat(result.path("memoryTotalBytes").isNull()).isTrue();
        for (ObjectNode invalid : new ObjectNode[]{sample.deepCopy().put("cpuPercent", -1), sample.deepCopy().put("memoryPercent", 101),
                sample.deepCopy().put("timestamp", 9007199254740992L), sample.deepCopy().put("memoryTotalBytes", 0),
                sample.deepCopy().put("memoryTotalBytes", 5).put("memoryUsedBytes", 6)})
            assertThatThrownBy(() -> NodeReadProjection.project("node-a", NodeReadOperation.METRICS_CURRENT, EMPTY, invalid))
                    .isInstanceOf(CenterHostProbes.Unavailable.class);
    }

    @Test void catalogsAreProjectedAndForeignRootsAndAbsoluteOrTraversingNamesAreRejected() {
        ObjectNode catalog = JSON.createObjectNode().put("truncated", false).put("credential", "PRIVATE_NODE_SECRET");
        catalog.putArray("roots").addObject().put("id", "app").put("available", true).put("path", "/PRIVATE_ROOT");
        ObjectNode file = catalog.putArray("sources").addObject().put("id", SOURCE).put("rootId", "app")
                .put("name", "info/人员.log").put("size", 5).put("modifiedAt", 1000).put("path", "/PRIVATE_FILE");
        JsonNode result = NodeReadProjection.project("node-a", NodeReadOperation.LOG_SOURCES, EMPTY, catalog);
        assertThat(result.path("sources").get(0).path("name").asText()).isEqualTo("info/人员.log");
        assertThat(result.toString()).doesNotContain("PRIVATE");
        for (String name : new String[]{"/etc/private.yml", "../private", "info/../private", "info//a"}) {
            file.put("name", name);
            assertThatThrownBy(() -> NodeReadProjection.project("node-a", NodeReadOperation.LOG_SOURCES, EMPTY, catalog))
                    .isInstanceOf(CenterHostProbes.Unavailable.class);
        }
        file.put("name", "a.log").put("rootId", "unconfigured");
        assertThatThrownBy(() -> NodeReadProjection.project("node-a", NodeReadOperation.LOG_SOURCES, EMPTY, catalog))
                .isInstanceOf(CenterHostProbes.Unavailable.class);
    }

    @Test void fragmentsMustMatchRequestedSourceAndActualBase64ByteCountAndOffsets() {
        ObjectNode args = JSON.createObjectNode().put("sourceId", SOURCE).put("offset", 0).put("limit", 4);
        ObjectNode sample = JSON.createObjectNode().put("sourceId", SOURCE).put("startOffset", 0).put("nextOffset", 4)
                .put("size", 4).put("truncated", false).put("eof", true).put("dataBase64", "YWJjZA==");
        assertThat(NodeReadProjection.project("node-a", NodeReadOperation.LOG_CHUNK, args, sample).path("nextOffset").asLong()).isEqualTo(4);
        for (ObjectNode invalid : new ObjectNode[]{sample.deepCopy().put("sourceId", "22222222-2222-4222-8222-222222222222"),
                sample.deepCopy().put("startOffset", 1), sample.deepCopy().put("nextOffset", 3), sample.deepCopy().put("eof", false),
                sample.deepCopy().put("dataBase64", "YWJjZA"), sample.deepCopy().put("dataBase64", "%%%"), sample.deepCopy().put("truncated", true)})
            assertThatThrownBy(() -> NodeReadProjection.project("node-a", NodeReadOperation.LOG_CHUNK, args, invalid))
                    .isInstanceOf(CenterHostProbes.Unavailable.class);
        args.put("offset", 100); sample.put("truncated", true);
        assertThat(NodeReadProjection.project("node-a", NodeReadOperation.LOG_CHUNK, args, sample).path("startOffset").asInt()).isZero();
    }
}
