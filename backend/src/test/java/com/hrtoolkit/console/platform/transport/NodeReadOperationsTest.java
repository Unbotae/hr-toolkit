package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import org.junit.jupiter.api.Test;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

class NodeReadOperationsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void onlyExplicitReadOperationsAndExactBoundedArgumentsAreAccepted() throws Exception {
        assertThatThrownBy(() -> NodeReadOperation.parse("shell.open")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NodeReadOperation.parse("package.war")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NodeReadOperation.LOG_SOURCES.arguments(JSON.readTree("{\"path\":\"/etc\"}")))
                .isInstanceOf(IllegalArgumentException.class);
        String id = "11111111-1111-4111-8111-111111111111";
        assertThat(NodeReadOperation.LOG_CHUNK.arguments(JSON.readTree("{\"sourceId\":\""+id+"\",\"offset\":-1,\"limit\":4096}"))
                .path("limit").asInt()).isEqualTo(4096);
        for (String invalid : new String[]{"{\"sourceId\":\"../../etc/passwd\",\"offset\":0,\"limit\":1}",
                "{\"sourceId\":\""+id+"\",\"offset\":-2,\"limit\":1}",
                "{\"sourceId\":\""+id+"\",\"offset\":0,\"limit\":4097}",
                "{\"sourceId\":\""+id+"\",\"offset\":0.5,\"limit\":1}",
                "{\"sourceId\":\""+id+"\",\"offset\":0,\"limit\":1,\"path\":\"/etc/passwd\"}"}) {
            assertThatThrownBy(() -> NodeReadOperation.LOG_CHUNK.arguments(JSON.readTree(invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void distinctReadsQueueIndependentlyCoalesceIdenticalReadsAndCannotCrossNodes() throws Exception {
        AtomicLong clock = new AtomicLong();
        try (NodeProbeBroker broker = new NodeProbeBroker(clock::get)) {
            NodeProbeBroker.Request host = broker.request("a");
            NodeProbeBroker.Request metrics = broker.request("a", NodeReadOperation.METRICS_CURRENT, JSON.createObjectNode());
            assertThat(broker.request("a", NodeReadOperation.METRICS_CURRENT, JSON.createObjectNode())).isSameAs(metrics);
            assertThat(broker.poll("b")).isEmpty();
            assertThat(broker.poll("a")).contains(host);
            assertThat(broker.poll("a")).contains(metrics);
            assertThat(broker.complete("b", metrics.getId(), JSON.createObjectNode())).isFalse();
            assertThat(broker.complete("a", metrics.getId(), JSON.createObjectNode().put("cpuPercent", 12))).isTrue();
            assertThat(broker.complete("a", metrics.getId(), JSON.createObjectNode())).isFalse();
            assertThat(host.getResult().isDone()).isFalse();
        }
    }

    @Test void regularNodeExportsOnlyPublicMetadataAndActualSampleAndHasNoImplicitLogRoots() throws Exception {
        try (NodeReadService service = new NodeReadService(RuntimeEdition.REGULAR, Collections.emptyMap())) {
            JsonNode host = service.execute(NodeReadOperation.HOST_ENVIRONMENT, JSON.createObjectNode());
            assertThat(host.has("commands")).isFalse();
            assertThat(host.path("javaRuntime").has("inputArguments")).isFalse();
            assertThat(host.path("hardware").path("cpuCores").asInt()).isPositive();
            JsonNode metrics = service.execute(NodeReadOperation.METRICS_CURRENT, JSON.createObjectNode());
            assertThat(metrics.path("timestamp").isIntegralNumber()).isTrue();
            assertThat(metrics.has("cpuPercent")).isTrue();
            assertThat(service.execute(NodeReadOperation.LOG_SOURCES, JSON.createObjectNode()).path("sources")).isEmpty();
        }
    }
}
