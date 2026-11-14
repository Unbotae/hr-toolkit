package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SqlObservationEndpointTest {
    @Test void bindsResultToTheNodeAndLeaseThatTookTheRequest() {
        AtomicLong clock = new AtomicLong();
        String epoch = UUID.randomUUID().toString();
        String lease = UUID.randomUUID().toString();
        String otherLease = UUID.randomUUID().toString();
        try (SqlObservationEndpoint endpoint = new SqlObservationEndpoint(() -> true, clock::get)) {
            MaintenanceDispatch dispatch = new MaintenanceDispatch(UUID.randomUUID().toString(),
                    UUID.randomUUID().toString(), "node-a", 1, "sql", "sql",
                    MaintenanceTaskRequest.Operation.SQL_OBSERVATION, epoch, 1, String.join("", java.util.Collections.nCopies(64, "a")));
            java.util.concurrent.CompletableFuture<JsonNode> pending = endpoint.request(dispatch, lease,
                    SqlObservationEndpoint.Action.SNAPSHOT);
            JsonNode empty = JsonNodeFactory.instance.objectNode();
            assertThat(endpoint.poll("node-b", epoch, lease, empty, () -> true).isNull()).isTrue();
            assertThat(endpoint.poll("node-a", epoch, otherLease, empty, () -> true).isNull()).isTrue();
            JsonNode work = endpoint.poll("node-a", epoch, lease, empty, () -> true);
            assertThat(work.path("action").asText()).isEqualTo("SNAPSHOT");
            JsonNode reply = JsonNodeFactory.instance.objectNode().put("requestId", work.path("requestId").asText())
                    .set("result", JsonNodeFactory.instance.objectNode().put("total", 0));
            assertThat(endpoint.poll("node-a", epoch, otherLease, reply, () -> true).asBoolean()).isFalse();
            assertThat(pending.isDone()).isFalse();
            assertThat(endpoint.poll("node-a", epoch, lease, reply, () -> true).asBoolean()).isTrue();
            assertThat(pending.join().path("total").asInt()).isZero();
            assertThat(endpoint.poll("node-a", epoch, lease, reply, () -> true).asBoolean()).isFalse();
            java.util.concurrent.CompletableFuture<JsonNode> expired = endpoint.request(dispatch, lease, SqlObservationEndpoint.Action.STOP);
            clock.set(Duration.ofSeconds(10).toNanos());
            endpoint.expire();
            assertThat(expired.isCompletedExceptionally()).isTrue();
        }
    }
}
