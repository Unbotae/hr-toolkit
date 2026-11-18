package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SqlObservationEndpointTest {
    @Test void exchangesPreviousPackageEvidenceWithoutExposingPathsOrUsingAnObservationSession() {
        String epoch = UUID.randomUUID().toString();
        String lease = UUID.randomUUID().toString();
        String task = UUID.randomUUID().toString();
        try (SqlObservationEndpoint endpoint = new SqlObservationEndpoint(() -> true, System::nanoTime)) {
            String fingerprint = String.join("", java.util.Collections.nCopies(64, "a"));
            java.util.concurrent.CompletableFuture<JsonNode> pending = endpoint.requestPreviousPackage(
                    "node-a", epoch, lease, "web", 3, "resource", fingerprint, task,
                    MaintenanceTaskRequest.Operation.FRONTEND_PUBLISH, () -> true);
            JsonNode empty = JsonNodeFactory.instance.objectNode();
            assertThat(endpoint.poll("node-b", epoch, lease, empty, () -> true).isNull()).isTrue();
            JsonNode work = endpoint.poll("node-a", epoch, lease, empty, () -> true);
            assertThat(work.path("action").asText()).isEqualTo("PACKAGE_PREVIOUS");
            assertThat(work.path("taskId").asText()).isEqualTo(task);
            assertThat(work.has("sessionId")).isFalse();
            JsonNode reply = JsonNodeFactory.instance.objectNode().put("requestId", work.path("requestId").asText())
                    .set("result", JsonNodeFactory.instance.objectNode().put("taskId", task).put("available", false));
            assertThat(endpoint.poll("node-a", epoch, UUID.randomUUID().toString(), reply, () -> true).asBoolean()).isFalse();
            assertThat(endpoint.poll("node-a", epoch, lease, reply, () -> true).asBoolean()).isTrue();
            assertThat(pending.join()).isEqualTo(reply.path("result"));
        }
    }

    @Test void onlyTheBoundLeaseCanClaimTheTwoRetainedPackageActions() {
        AtomicLong clock = new AtomicLong();
        String epoch = UUID.randomUUID().toString();
        String lease = UUID.randomUUID().toString();
        String task = UUID.randomUUID().toString();
        String ticket = UUID.randomUUID().toString();
        String fingerprint = String.join("", java.util.Collections.nCopies(64, "a"));
        JsonNode empty = JsonNodeFactory.instance.objectNode();
        try (SqlObservationEndpoint endpoint = new SqlObservationEndpoint(() -> true, clock::get)) {
            java.util.concurrent.CompletableFuture<JsonNode> prepared = endpoint.requestPackageDownload(
                    "node-a", epoch, lease, "web", 3, "resource", fingerprint, task,
                    MaintenanceTaskRequest.Operation.FRONTEND_PUBLISH, ticket, false, () -> true);
            clock.set(Duration.ofSeconds(11).toNanos());
            assertThat(endpoint.poll("node-a", epoch, UUID.randomUUID().toString(), empty, () -> true).isNull()).isTrue();
            JsonNode prep = endpoint.poll("node-a", epoch, lease, empty, () -> true);
            assertThat(prep.path("action").asText()).isEqualTo("PACKAGE_PREPARE");
            assertThat(prep.path("requestId").asText()).isEqualTo(ticket);
            assertThat(prep.path("taskId").asText()).isEqualTo(task);
            assertThat(prep.size()).isEqualTo(8);
            JsonNode reply = JsonNodeFactory.instance.objectNode().put("requestId", ticket)
                    .set("result", JsonNodeFactory.instance.objectNode().put("available", true));
            assertThat(endpoint.poll("node-b", epoch, lease, reply, () -> true).asBoolean()).isFalse();
            assertThat(endpoint.poll("node-a", epoch, lease, reply, () -> true).asBoolean()).isTrue();
            assertThat(prepared.join().path("available").asBoolean()).isTrue();
            java.util.concurrent.atomic.AtomicBoolean authorized = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.CompletableFuture<JsonNode> sent = endpoint.requestPackageDownload(
                    "node-a", epoch, lease, "web", 3, "resource", fingerprint, task,
                    MaintenanceTaskRequest.Operation.FRONTEND_PUBLISH, ticket, true, authorized::get);
            JsonNode send = endpoint.poll("node-a", epoch, lease, empty, () -> true);
            assertThat(send.path("action").asText()).isEqualTo("PACKAGE_SEND");
            assertThat(send.path("requestId").asText()).isEqualTo(ticket);
            authorized.set(false);
            assertThat(endpoint.poll("node-a", epoch, lease, reply, () -> true).asBoolean()).isFalse();
            assertThat(sent.isCompletedExceptionally()).isTrue();
        }
    }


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
                    SqlObservationAction.SNAPSHOT);
            assertThatThrownBy(() -> endpoint.request(dispatch, lease, SqlObservationAction.SNAPSHOT,
                    JsonNodeFactory.instance.objectNode().put("sql", "SELECT 1"))).isInstanceOf(IllegalArgumentException.class);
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
            MaintenanceDispatch continuation = new MaintenanceDispatch(dispatch.getTaskId(), UUID.randomUUID().toString(),
                    dispatch.getExecutorNodeId(), 1, "sql", "sql", dispatch.getOperation(), epoch, 1,
                    dispatch.getScopeFingerprint());
            String snapshotId = UUID.randomUUID().toString();
            JsonNode args = JsonNodeFactory.instance.objectNode().put("snapshotId", snapshotId).put("offset", 2);
            endpoint.request(continuation, lease, SqlObservationAction.CONTINUE, args);
            assertThat(endpoint.poll("node-a", epoch, lease, empty, () -> true).path("arguments")).isEqualTo(args);
            assertThatThrownBy(() -> endpoint.request(continuation, lease, SqlObservationAction.CONTINUE,
                    JsonNodeFactory.instance.objectNode().put("snapshotId", snapshotId).put("offset", 0)))
                    .isInstanceOf(IllegalArgumentException.class);
            java.util.concurrent.CompletableFuture<JsonNode> expired = endpoint.request(dispatch, lease, SqlObservationAction.STOP);
            MaintenanceDispatch denied = new MaintenanceDispatch(dispatch.getTaskId(), UUID.randomUUID().toString(),
                    dispatch.getExecutorNodeId(), 1, "sql", "sql", dispatch.getOperation(), epoch, 1,
                    dispatch.getScopeFingerprint());
            java.util.concurrent.atomic.AtomicBoolean allowed = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.CompletableFuture<JsonNode> revoked = endpoint.request(denied, lease,
                    SqlObservationAction.START, empty, allowed::get);
            allowed.set(false);
            assertThat(endpoint.poll("node-a", epoch, lease, empty, () -> true).path("action").asText()).isEqualTo("STOP");
            assertThat(endpoint.poll("node-a", epoch, lease, empty, () -> true).isNull()).isTrue();
            clock.set(Duration.ofSeconds(10).toNanos());
            endpoint.expire();
            assertThat(expired.isCompletedExceptionally()).isTrue();
            assertThat(revoked.isCompletedExceptionally()).isTrue();
        }
    }
}
