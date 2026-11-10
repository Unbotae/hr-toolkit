package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

class NodeProbeBrokerTest {
    @Test void probeIsNodeBoundClaimedOnceAndCoalescesConcurrentReads() throws Exception {
        AtomicLong time = new AtomicLong();
        NodeProbeBroker broker = new NodeProbeBroker(time::get);
        NodeProbeBroker.Request request = broker.request("node-b");
        assertThat(broker.request("node-b")).isSameAs(request);
        assertThat(broker.poll("node-a")).isEmpty();
        assertThat(broker.poll("node-b")).contains(request);
        assertThat(broker.poll("node-b")).isEmpty();
        assertThat(broker.complete("node-a", request.getId(), new ObjectMapper().createObjectNode())).isFalse();
        assertThat(broker.complete("node-b", request.getId(), new ObjectMapper().createObjectNode().put("hostname", "target-b"))).isTrue();
        assertThat(request.getResult().get().path("hostname").asText()).isEqualTo("target-b");
        assertThat(broker.request("node-b").getId()).isNotEqualTo(request.getId());
    }

    @Test void expirationAndCloseFailWaitersWithoutReplayingClaimedReads() {
        AtomicLong time = new AtomicLong();
        NodeProbeBroker broker = new NodeProbeBroker(time::get);
        NodeProbeBroker.Request first = broker.request("node-b");
        broker.poll("node-b");
        time.set(Duration.ofSeconds(10).toNanos());
        assertThat(broker.poll("node-b")).isEmpty();
        assertThat(first.getResult().isCompletedExceptionally()).isTrue();
        NodeProbeBroker.Request second = broker.request("node-b");
        broker.close();
        assertThat(second.getResult().isCompletedExceptionally()).isTrue();
        assertThatThrownBy(() -> broker.request("node-b")).isInstanceOf(IllegalStateException.class);
    }
}
