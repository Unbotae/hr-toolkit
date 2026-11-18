package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.EntryTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaintenanceClaimStoreTest {
    @TempDir Path directory;

    @Test void largeRelationGraphKeepsTheRootAndCompleteNearbyEdgesWithinTheWireBudget() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode graph = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                .objectNode().put("schema", "HR").put("query", "EMP").put("databaseType", "DM")
                .put("analysis", "references").put("truncated", false).put("cached", false)
                .put("rootId", "root").putNull("snapshotAt");
        graph.putObject("coverage").put("objects", 301);
        com.fasterxml.jackson.databind.node.ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "root").put("name", "EMP").put("type", "TABLE");
        com.fasterxml.jackson.databind.node.ArrayNode edges = graph.putArray("edges");
        String evidence = String.join("", Collections.nCopies(90, "证"));
        for (int i = 0; i < 300; i++) {
            nodes.addObject().put("id", "child-" + i).put("name", "P_" + i).put("type", "PROCEDURE");
            edges.addObject().put("source", "root").put("target", "child-" + i).put("kind", "DEPENDENCY")
                    .put("distance", i == 299 ? 1 : 2).put("evidence", evidence);
        }
        graph.putArray("warnings").add("原有采集提示");
        String taskId = UUID.randomUUID().toString();
        String dispatchId = UUID.randomUUID().toString();

        MaintenanceResult bounded = MaintenanceResult.relationAnalysisForTransfer(taskId, dispatchId, graph);
        JsonNode transferred = bounded.getData();
        assertThat(transferred.path("truncated").asBoolean()).isTrue();
        assertThat(transferred.path("warnings").toString()).contains("传输上限", "原有采集提示");
        assertThat(transferred.path("rootId").asText()).isEqualTo("root");
        assertThat(transferred.path("edges").get(0).path("target").asText()).isEqualTo("child-299");
        assertThat(transferred.path("edges").size()).isBetween(1, 299);
        java.util.Set<String> visible = new java.util.HashSet<>();
        transferred.path("nodes").forEach(node -> visible.add(node.path("id").asText()));
        assertThat(visible).contains("root");
        transferred.path("edges").forEach(edge -> assertThat(visible)
                .contains(edge.path("source").asText(), edge.path("target").asText()));
        assertThat(transferred.path("coverage")).isEqualTo(graph.path("coverage"));
        assertThat(edges.size()).isEqualTo(300);
        assertThat(graph.path("truncated").asBoolean()).isFalse();
        assertThat(transferred.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(48 * 1024);
        assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(bounded))).isEqualTo(bounded);
    }

    @Test void sourcePageDispatchRequiresItsOwnCapabilityAndMatchingDurableReceipt() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Operation operation = Operation.RELATIONS_SOURCE;
            String fingerprint = String.join("", Collections.nCopies(64, "b"));
            f.targets.publishExecution(f.executor, 1, Collections.singletonList(
                    new ExecutionTarget("source", operation, "resource-current", fingerprint)));
            f.targets.publishEntry(f.entry, 1, Collections.singletonList(
                    new EntryTarget("source", operation, f.executor, 2, "source")));
            com.fasterxml.jackson.databind.node.ObjectNode payload = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode().put("name", "P_TEST").put("type", "PROCEDURE").put("line", 12).put("offset", 3);
            MaintenanceTaskRequest request = new MaintenanceTaskRequest(f.entry, "source", 2, "source-1", operation, payload);
            assertThatThrownBy(() -> new MaintenanceTaskRequest(f.entry, "source", 2, "bad", operation,
                    payload.deepCopy().put("schema", "OTHER"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new MaintenanceTaskRequest(f.entry, "source", 2, "bad", operation,
                    payload.deepCopy().put("type", "VIEW"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new MaintenanceTaskRequest(f.entry, "source", 2, "bad", operation,
                    payload.deepCopy().put("offset", -1))).isInstanceOf(IllegalArgumentException.class);
            String task = f.tasks.admit(f.login, request).getTaskId();
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            MaintenanceClaimStore claims = new MaintenanceClaimStore(db);
            assertThat(claims.claim(f.executor, epoch, () -> true)).isEmpty();
            MaintenanceOfferEndpoint endpoint = new MaintenanceOfferEndpoint(claims, () -> true);
            com.fasterxml.jackson.databind.node.ObjectNode poll = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode().put("receiverId", UUID.randomUUID().toString()).put("relationAnalysisReady", true);
            assertThat(endpoint.poll(f.executor, epoch, lease, poll, () -> true).isNull()).isTrue();
            JsonNode offer = endpoint.poll(f.executor, epoch, lease, poll.deepCopy().put("relationSourceReady", true), () -> true);
            assertThat(offer.path("taskId").asText()).isEqualTo(task);
            assertThat(offer.path("update")).isEqualTo(payload);
            assertThat(offer.path("scopeFingerprint").asText()).isEqualTo(fingerprint);
            String dispatchId = offer.path("dispatchId").asText();
            poll.put("taskId", task).put("dispatchId", dispatchId);
            assertThat(endpoint.poll(f.executor, epoch, lease, poll, () -> true).booleanValue()).isFalse();
            assertThat(endpoint.poll(f.executor, epoch, lease, poll.put("relationSourceReady", true),
                    () -> true).booleanValue()).isTrue();

            MaintenanceDispatch dispatch = new MaintenanceDispatch(task, dispatchId, f.executor, 2,
                    "source", "resource-current", operation, epoch, 1, fingerprint, payload);
            com.fasterxml.jackson.databind.node.ObjectNode page = payload.deepCopy().put("schema", "HR_LOCAL")
                    .put("text", "RETURN 1;\n").putNull("nextLine").putNull("nextOffset").put("limited", false);
            MaintenanceResult result = MaintenanceResult.relationDetail(task, dispatchId, operation, MaintenanceResult.Outcome.SUCCEEDED, page, null);
            MaintenanceResult unrelated = MaintenanceResult.relationDetail(task, dispatchId, operation, MaintenanceResult.Outcome.SUCCEEDED,
                    page.deepCopy().put("offset", 2), null);
            assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(result))).isEqualTo(result);
            Path journalPath = directory.resolve("source-node");
            try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, f.executor)) {
                assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.NEW);
                assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
                assertThat(journal.begin(dispatch, () -> true)).isTrue();
                assertThat(journal.finish(dispatch, unrelated)).isFalse();
                assertThat(journal.finish(dispatch, result)).isTrue();
            }
            try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, f.executor)) {
                assertThat(journal.pendingResults(1)).containsExactly(result);
                assertThat(f.results.accept(f.executor, unrelated)).isFalse();
                assertThat(f.results.accept(f.entry, result)).isFalse();
                assertThat(f.results.accept(f.executor, result)).isTrue();
                assertThat(f.results.accept(f.executor, result)).isTrue();
                assertThat(journal.acknowledge(result)).isTrue();
                assertCount(db, "maintenance_resource_locks", 0);
                assertCount(db, "account_active_tasks", 0);
            }
        }
    }

    @Test void detailedRelationsPreserveExactRequestAndRequireAContinuousScopedOffer() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Operation operation = Operation.RELATIONS_ANALYSIS;
            String fingerprint = String.join("", Collections.nCopies(64, "a"));
            f.targets.publishExecution(f.executor, 1, Collections.singletonList(
                    new ExecutionTarget("relations", operation, "resource-current", fingerprint)));
            f.targets.publishEntry(f.entry, 1, Collections.singletonList(
                    new EntryTarget("relations", operation, f.executor, 2, "relations")));
            com.fasterxml.jackson.databind.node.ObjectNode payload = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode().put("query", "EMP.ID").put("direction", "both").put("depth", 2)
                    .put("candidates", true).put("analysis", "update");
            MaintenanceTaskRequest request = new MaintenanceTaskRequest(f.entry, "relations", 2, "analysis-1", operation, payload);
            assertThatThrownBy(() -> new MaintenanceTaskRequest(f.entry, "relations", 2, "bad", operation,
                    payload.deepCopy().put("query", "SELECT ID FROM EMP"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new MaintenanceTaskRequest(f.entry, "relations", 2, "bad", operation,
                    payload.deepCopy().put("depth", 7))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new MaintenanceTaskRequest(f.entry, "relations", 2, "bad", operation,
                    payload.deepCopy().put("schema", "OTHER"))).isInstanceOf(IllegalArgumentException.class);
            assertThat(request.digest()).containsExactly(new MaintenanceTaskRequest(f.entry, "relations", 2, "other-key",
                    operation, com.fasterxml.jackson.databind.node.JsonNodeFactory
                            .instance.objectNode().put("analysis", "update").put("depth", 2).put("query", "EMP.ID")
                            .put("candidates", true).put("direction", "both")).digest());
            String task = f.tasks.admit(f.login, request).getTaskId();

            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            String receiver = UUID.randomUUID().toString();
            MaintenanceClaimStore claims = new MaintenanceClaimStore(db);
            assertThat(claims.claim(f.executor, epoch, () -> true)).isEmpty();
            assertThat(claims.offer(f.entry, epoch, lease, receiver, () -> true)).isEmpty();
            MaintenanceOfferEndpoint endpoint = new MaintenanceOfferEndpoint(claims, () -> true);
            com.fasterxml.jackson.databind.node.ObjectNode poll = com.fasterxml.jackson.databind.node.JsonNodeFactory
                    .instance.objectNode().put("receiverId", receiver);
            assertThat(endpoint.poll(f.executor, epoch, lease, poll, () -> true).isNull()).isTrue();
            JsonNode offer = endpoint.poll(f.executor, epoch, lease,
                    poll.deepCopy().put("relationAnalysisReady", true), () -> true);
            assertThat(offer.path("taskId").asText()).isEqualTo(task);
            assertThat(offer.path("update")).isEqualTo(request.getUpdate());
            assertThat(offer.path("scopeFingerprint").asText()).isEqualTo(fingerprint);
            String dispatchId = offer.path("dispatchId").asText();
            poll.put("taskId", task).put("dispatchId", dispatchId);
            assertThat(endpoint.poll(f.executor, epoch, lease, poll, () -> true).booleanValue()).isFalse();
            assertThat(endpoint.poll(f.executor, epoch, lease, poll.put("relationAnalysisReady", true),
                    () -> true).booleanValue()).isTrue();

            Path journalPath = java.nio.file.Files.createDirectory(directory.resolve("relation-journal"));
            if (java.nio.file.Files.getFileStore(journalPath).supportsFileAttributeView("posix")) {
                java.nio.file.Files.setPosixFilePermissions(journalPath,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            }
            MaintenanceDispatch dispatch = new MaintenanceDispatch(task, dispatchId, f.executor, 2,
                    "relations", "resource-current", operation, epoch, 1, fingerprint, request.getUpdate());
            com.fasterxml.jackson.databind.node.ObjectNode graph = com.fasterxml.jackson.databind.node.JsonNodeFactory
                    .instance.objectNode().put("schema", "HR_LOCAL").put("query", "EMP.ID").put("databaseType", "DM")
                    .put("analysis", "update").put("truncated", false).put("cached", false).putNull("rootId")
                    .put("snapshotAt", "2026-11-18T00:00:00Z");
            graph.putArray("nodes");
            graph.putArray("edges");
            graph.putArray("warnings");
            graph.putObject("coverage");
            MaintenanceResult result = MaintenanceResult.relationAnalysis(task, dispatchId,
                    MaintenanceResult.Outcome.SUCCEEDED, graph, null);
            assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(result))).isEqualTo(result);
            MaintenanceResult unrelated = MaintenanceResult.relationAnalysis(task, dispatchId,
                    MaintenanceResult.Outcome.SUCCEEDED, graph.deepCopy().put("query", "EMP.NAME"), null);
            com.fasterxml.jackson.databind.node.ObjectNode oversized = graph.deepCopy();
            oversized.withArray("warnings").add(String.join("", Collections.nCopies(17000, "测")));
            assertThatThrownBy(() -> MaintenanceResult.relationAnalysis(task, dispatchId,
                    MaintenanceResult.Outcome.SUCCEEDED, oversized, null)).isInstanceOf(IllegalArgumentException.class);
            try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, f.executor)) {
                assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.NEW);
                assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
                assertThat(journal.begin(dispatch, () -> true)).isTrue();
                assertThat(journal.finish(dispatch, result)).isTrue();
            }
            try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, f.executor)) {
                assertThat(journal.settleAbandonedRuns()).isZero();
                assertThat(journal.pendingResults(1)).containsExactly(result);
                assertThat(f.results.accept(f.entry, result)).isFalse();
                assertThat(f.results.accept(f.executor, unrelated)).isFalse();
                assertThat(f.results.accept(f.executor, result)).isTrue();
                assertThat(f.results.accept(f.executor, result)).isTrue();
                assertThat(journal.acknowledge(result)).isTrue();
                assertThat(journal.pendingResults(1)).isEmpty();
                assertCount(db, "maintenance_resource_locks", 0);
                assertCount(db, "account_active_tasks", 0);
                assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.DUPLICATE);
                MaintenanceDispatch changed = new MaintenanceDispatch(task, dispatchId, f.executor, 2,
                        "relations", "resource-current", operation, epoch, 1, fingerprint,
                        payload.deepCopy().put("query", "EMP.NAME"));
                assertThat(journal.recordOffer(changed, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.CONFLICT);
            }
        }
    }

    @Test void frontendPublicationRequiresAnExactContinuousOfferAndCarriesTheSource() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Path sourceDirectory = java.nio.file.Files.createDirectory(directory.resolve("package-test"));
            if (java.nio.file.Files.getFileStore(sourceDirectory).supportsFileAttributeView("posix")) {
                java.nio.file.Files.setPosixFilePermissions(sourceDirectory,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            }
            MaintenancePackageStore packages = new MaintenancePackageStore(sourceDirectory.toRealPath(), 65536);
            byte[] bytes = new byte[40960];
            bytes[32768] = 17;
            String digest = packages.receive(new java.io.ByteArrayInputStream(bytes), bytes.length, () -> true);
            f.targets.publishExecution(f.executor, 1, Collections.singletonList(
                    new ExecutionTarget("web", Operation.FRONTEND_PUBLISH, "web-resource", digest)));
            f.targets.publishEntry(f.entry, 1, Collections.singletonList(
                    new EntryTarget("web", Operation.FRONTEND_PUBLISH, f.executor, 2, "web")));
            com.fasterxml.jackson.databind.node.ObjectNode source = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode().put("sha256", digest).put("sizeBytes", bytes.length);
            String task = f.tasks.admit(f.login, new MaintenanceTaskRequest(f.entry, "web", 2, "publish-1",
                    Operation.FRONTEND_PUBLISH, source)).getTaskId();
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            String receiver = UUID.randomUUID().toString();
            MaintenanceClaimStore claims = new MaintenanceClaimStore(db);
            assertThat(claims.claim(f.executor, epoch, () -> true)).isEmpty();
            assertThat(claims.offer(f.entry, epoch, lease, receiver, () -> true)).isEmpty();
            assertThat(claims.offer(f.executor, epoch, lease, receiver, () -> false)).isEmpty();
            MaintenanceOfferEndpoint endpoint = new MaintenanceOfferEndpoint(claims, () -> true);
            com.fasterxml.jackson.databind.node.ObjectNode payload = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode().put("receiverId", receiver);
            assertThat(endpoint.poll(f.executor, epoch, lease, payload, () -> true).isNull()).isTrue();
            MaintenanceClaimStore.Claim offer = claims.offer(f.executor, epoch, lease, receiver, () -> true).get();
            assertThat(offer.getTaskId()).isEqualTo(task);
            assertThat(offer.dispatchEnvelope().path("update").toString()).isEqualTo(source.toString());
            assertCount(db, "maintenance_task_dispatches", 0);
            assertThat(claims.dispatchSource(f.executor, epoch, lease, task, offer.getDispatchId(), () -> true)).isEmpty();
            assertThat(endpoint.poll(f.executor, epoch, lease, payload.put("taskId", task)
                    .put("dispatchId", offer.getDispatchId()), () -> true).booleanValue()).isFalse();
            assertThat(claims.authorize(f.executor, epoch, lease, UUID.randomUUID().toString(),
                    task, offer.getDispatchId(), () -> true)).isFalse();
            MaintenanceOfferEndpoint sourceEndpoint = new MaintenanceOfferEndpoint(claims, () -> true, null, packages);
            assertThatThrownBy(() -> sourceEndpoint.poll(f.executor, epoch, lease,
                    payload.deepCopy().put("databaseUpgradeReady", false), () -> true))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid database upgrade capability");
            assertThat(sourceEndpoint.poll(f.executor, epoch, lease, payload.deepCopy()
                    .remove(Arrays.asList("taskId", "dispatchId")).put("databaseUpgradeReady", true),
                    () -> true).isNull()).isTrue();
            assertThat(sourceEndpoint.poll(f.executor, epoch, lease,
                    payload.deepCopy().remove(java.util.Arrays.asList("taskId", "dispatchId")).put("frontendReady", true),
                    () -> true).path("dispatchId").asText()).isEqualTo(offer.getDispatchId());
            assertThat(sourceEndpoint.poll(f.executor, epoch, lease, payload.put("frontendReady", true),
                    () -> true).booleanValue()).isTrue();
            assertCount(db, "maintenance_task_dispatches", 1);
            assertThat(claims.dispatchSource(f.executor, epoch, lease, task, offer.getDispatchId(), () -> true)
                    .get().toString()).isEqualTo(source.toString());
            com.fasterxml.jackson.databind.node.ObjectNode read = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode().put("taskId", task).put("dispatchId", offer.getDispatchId()).put("sourceOffset", 32768);
            assertThat(sourceEndpoint.poll(f.entry, epoch, lease, read, () -> true).isNull()).isTrue();
            assertThat(sourceEndpoint.poll(f.executor, epoch, lease, read, () -> false).isNull()).isTrue();
            JsonNode chunk = sourceEndpoint.poll(f.executor, epoch, lease, read, () -> true);
            assertThat(chunk.path("offset").longValue()).isEqualTo(32768);
            assertThat(java.util.Base64.getDecoder().decode(chunk.path("bytes").asText()))
                    .containsExactly(Arrays.copyOfRange(bytes, 32768, bytes.length));
            assertThat(sourceEndpoint.poll(f.executor, epoch, lease,
                    read.deepCopy().put("sourceOffset", 65536), () -> true).isNull()).isTrue();
            com.fasterxml.jackson.databind.node.ObjectNode larger = read.deepCopy()
                    .put("sourceOffset", 0).put("sourceBlockBytes", 262144);
            assertThat(sourceEndpoint.poll(f.executor, epoch, lease, larger, () -> true)
                    .path("bytes").binaryValue()).containsExactly(bytes);
            assertThat(sourceEndpoint.poll(f.entry, epoch, lease, larger, () -> true).isNull()).isTrue();
            assertThat(sourceEndpoint.poll(f.executor, epoch, lease, larger, () -> false).isNull()).isTrue();
            assertThatThrownBy(() -> sourceEndpoint.poll(f.executor, epoch, lease,
                    larger.deepCopy().put("sourceBlockBytes", 262145), () -> true))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(claims.dispatchSource(f.executor, epoch, UUID.randomUUID().toString(),
                    task, offer.getDispatchId(), () -> true)).isEmpty();
            assertThat(claims.dispatchSource(f.entry, epoch, lease, task, offer.getDispatchId(), () -> true)).isEmpty();
            assertThat(claims.dispatchSource(f.executor, epoch, lease, task, offer.getDispatchId(), () -> false)).isEmpty();
            assertThat(claims.dispatchSource(f.executor, epoch, lease, task, UUID.randomUUID().toString(), () -> true)).isEmpty();
            f.targets.publishExecution(f.executor, 2, Collections.singletonList(
                    new ExecutionTarget("web", Operation.FRONTEND_PUBLISH, "web-resource", digest)));
            assertThat(claims.dispatchSource(f.executor, epoch, lease, task, offer.getDispatchId(), () -> true)).isEmpty();
        }
    }

    @Test void retriesAnUnreceivedOfferAcrossReopenAndPromotesItOnce() throws Exception {
        String window = UUID.randomUUID().toString();
        String epoch = UUID.randomUUID().toString();
        String lease = UUID.randomUUID().toString();
        String receiver = UUID.randomUUID().toString();
        String executor;
        String task;
        String dispatch;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            executor = f.executor;
            task = f.admit("current", 1);
            registerWindow(db, task, window);
            Optional<MaintenanceClaimStore.Claim> offered = new MaintenanceClaimStore(db, window)
                    .offer(executor, epoch, lease, receiver, () -> true);
            assertThat(offered).isPresent();
            MaintenanceClaimStore.Claim lost = offered.get();
            dispatch = lost.getDispatchId();
            assertThat(lost.getTaskId()).isEqualTo(task);
            assertCount(db, "maintenance_task_offers WHERE DATEDIFF('SECOND',CURRENT_TIMESTAMP,expires_at) BETWEEN 25 AND 30", 1);
            assertCount(db, "tasks WHERE task_state='QUEUED'", 1);
            assertCount(db, "maintenance_task_dispatches", 0);
            assertCount(db, "maintenance_task_outbox", 1);
            assertCount(db, "account_active_tasks", 1);
            assertCount(db, "maintenance_resource_locks", 1);
        }

        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            MaintenanceClaimStore store = new MaintenanceClaimStore(db, window);
            assertThat(store.offer(executor, epoch, lease, receiver, () -> true).get().getDispatchId()).isEqualTo(dispatch);
            assertThat(store.authorize(executor, epoch, lease, receiver, task, dispatch, () -> true)).isTrue();
            assertThat(store.authorize(executor, epoch, lease, receiver, task, dispatch, () -> true)).isTrue();
            assertThat(store.offer(executor, epoch, lease, receiver, () -> true)).isEmpty();
            assertCount(db, "maintenance_task_offers", 1);
            assertCount(db, "maintenance_task_dispatches WHERE dispatch_id='" + dispatch + "'", 1);
            assertCount(db, "tasks WHERE task_state='DISPATCHED'", 1);
            assertCount(db, "maintenance_task_outbox", 0);
            assertCount(db, "task_events WHERE event_type='DISPATCHED'", 1);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_DISPATCHED'", 1);
            assertCount(db, "account_active_tasks", 1);
            assertCount(db, "maintenance_resource_locks", 1);
        }
    }

    @Test void mismatchedReceiverEpochExecutorOrWindowCannotUseAnOffer() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String window = UUID.randomUUID().toString();
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            String receiver = UUID.randomUUID().toString();
            String other = UUID.randomUUID().toString();
            String task = f.admit("current", 1);
            registerWindow(db, task, window);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db, window);
            String dispatch = store.offer(f.executor, epoch, lease, receiver, () -> true).get().getDispatchId();

            assertThat(store.offer(f.executor, epoch, lease, other, () -> true)).isEmpty();
            assertThat(store.offer(f.executor, other, lease, receiver, () -> true)).isEmpty();
            assertThat(store.offer(f.entry, epoch, lease, receiver, () -> true)).isEmpty();
            assertThat(store.claim(f.executor, "old-epoch", () -> true)).isEmpty();
            assertThat(store.authorize(f.executor, epoch, lease, other, task, dispatch, () -> true)).isFalse();
            assertThat(store.authorize(f.executor, other, lease, receiver, task, dispatch, () -> true)).isFalse();
            assertThat(store.authorize(f.entry, epoch, lease, receiver, task, dispatch, () -> true)).isFalse();
            assertThat(store.authorize(f.executor, epoch, lease, receiver, task, other, () -> true)).isFalse();
            assertThat(new MaintenanceClaimStore(db, other)
                    .authorize(f.executor, epoch, lease, receiver, task, dispatch, () -> true)).isFalse();
            assertThatThrownBy(() -> store.offer(f.executor, epoch, lease, "1-1-1-1-1", () -> true))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.authorize(f.executor, epoch, lease, receiver, "legacy-id", dispatch, () -> true))
                    .isInstanceOf(IllegalArgumentException.class);
            assertCount(db, "maintenance_task_dispatches", 0);

            String fresh = f.admit("stale", 1);
            registerWindow(db, fresh, window);
            assertThat(store.offer(f.executor, epoch, lease, other, () -> true).get().getTaskId()).isEqualTo(fresh);
        }
    }

    @Test void expiryPreventsOfferReplayAndAuthorizationWhileRetainingItsIdentity() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String window = UUID.randomUUID().toString();
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            String receiver = UUID.randomUUID().toString();
            String task = f.admit("current", 1);
            registerWindow(db, task, window);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db, window);
            String dispatch = store.offer(f.executor, epoch, lease, receiver, () -> true).get().getDispatchId();

            sql(db, "UPDATE maintenance_task_offers SET expires_at=DATEADD('SECOND',-1,CURRENT_TIMESTAMP)");
            assertThat(store.offer(f.executor, epoch, lease, receiver, () -> true)).isEmpty();
            assertThat(store.offer(f.executor, epoch, lease, UUID.randomUUID().toString(), () -> true)).isEmpty();
            assertThat(store.claim(f.executor, "old-epoch", () -> true)).isEmpty();
            assertThat(store.authorize(f.executor, epoch, lease, receiver, task, dispatch, () -> true)).isFalse();
            assertCount(db, "maintenance_task_offers WHERE dispatch_id='" + dispatch + "'", 1);
            assertCount(db, "maintenance_task_dispatches", 0);
            assertCount(db, "maintenance_task_outbox", 1);
        }
    }

    @Test void reusingAReceiverOnANewServerLeaseCannotRecoverOrAuthorizeItsOldOffer() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String window = UUID.randomUUID().toString();
            String epoch = UUID.randomUUID().toString();
            String originalLease = UUID.randomUUID().toString();
            String newLease = UUID.randomUUID().toString();
            String receiver = UUID.randomUUID().toString();
            String task = f.admit("current", 1);
            registerWindow(db, task, window);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db, window);
            String dispatch = store.offer(f.executor, epoch, originalLease, receiver, () -> true).get().getDispatchId();

            assertThat(store.offer(f.executor, epoch, newLease, receiver, () -> true)).isEmpty();
            assertThat(store.authorize(f.executor, epoch, newLease, receiver, task, dispatch, () -> true)).isFalse();
            assertThat(store.authorize(f.executor, epoch, originalLease, receiver, task, dispatch, () -> true)).isTrue();
            assertThat(store.authorize(f.executor, epoch, newLease, receiver, task, dispatch, () -> true)).isFalse();
            assertCount(db, "maintenance_task_offers WHERE lease_id='" + originalLease + "'", 1);
        }
    }

    @Test void authorizationRechecksTheCurrentExecutionBinding() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String window = UUID.randomUUID().toString();
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            String receiver = UUID.randomUUID().toString();
            String task = f.admit("current", 1);
            registerWindow(db, task, window);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db, window);
            String dispatch = store.offer(f.executor, epoch, lease, receiver, () -> true).get().getDispatchId();

            f.targets.publishExecution(f.executor, 1, Collections.singletonList(Fixture.target("current")));
            assertThat(store.offer(f.executor, epoch, lease, receiver, () -> true)).isEmpty();
            assertThat(store.authorize(f.executor, epoch, lease, receiver, task, dispatch, () -> true)).isFalse();
            assertCount(db, "maintenance_task_dispatches", 0);
        }
    }

    @Test void retryOfAuthorizedDispatchRequiresAnActiveOfferAndCurrentDispatchedState() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String window = UUID.randomUUID().toString();
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            String receiver = UUID.randomUUID().toString();
            String task = f.admit("current", 1);
            registerWindow(db, task, window);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db, window);
            String dispatch = store.offer(f.executor, epoch, lease, receiver, () -> true).get().getDispatchId();
            assertThat(store.authorize(f.executor, epoch, lease, receiver, task, dispatch, () -> true)).isTrue();

            sql(db, "UPDATE maintenance_task_offers SET expires_at=DATEADD('SECOND',-1,CURRENT_TIMESTAMP)");
            assertThat(store.authorize(f.executor, epoch, lease, receiver, task, dispatch, () -> true)).isFalse();
            sql(db, "UPDATE maintenance_task_offers SET expires_at=DATEADD('SECOND',30,CURRENT_TIMESTAMP)");
            sql(db, "UPDATE tasks SET task_state='FAILED_SAFE' WHERE id='" + task + "'");
            assertThat(store.authorize(f.executor, epoch, lease, receiver, task, dispatch, () -> true)).isFalse();
            assertCount(db, "task_events WHERE event_type='DISPATCHED'", 1);
        }
    }

    @Test void authorizationRollsBackIfEligibilityOrOfferExpiresBeforeCommit() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String window = UUID.randomUUID().toString();
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            String receiver = UUID.randomUUID().toString();
            String task = f.admit("current", 1);
            registerWindow(db, task, window);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db, window);
            AtomicInteger checks = new AtomicInteger();
            assertThat(store.offer(f.executor, epoch, lease, receiver, () -> checks.incrementAndGet() == 1)).isEmpty();
            assertCount(db, "maintenance_task_offers", 0);
            String dispatch = store.offer(f.executor, epoch, lease, receiver, () -> true).get().getDispatchId();

            checks.set(0);
            assertThat(store.authorize(f.executor, epoch, lease, receiver, task, dispatch,
                    () -> checks.incrementAndGet() == 1)).isFalse();
            assertThat(checks).hasValue(2);
            sql(db, "UPDATE maintenance_task_offers SET expires_at=DATEADD('SECOND',3,CURRENT_TIMESTAMP)");
            checks.set(0);
            assertThat(store.authorize(f.executor, epoch, lease, receiver, task, dispatch, () -> {
                if (checks.incrementAndGet() == 2) {
                    try {
                        TimeUnit.MILLISECONDS.sleep(3100);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }
                return true;
            })).isFalse();
            assertThat(checks).hasValue(2);
            assertCount(db, "maintenance_task_dispatches", 0);
            assertCount(db, "maintenance_task_outbox", 1);
            assertCount(db, "tasks WHERE task_state='QUEUED'", 1);
            assertCount(db, "task_events WHERE event_type='DISPATCHED'", 0);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_DISPATCHED'", 0);
        }
    }

    @Test void scopedClaimOnlyDispatchesTasksAdmittedInItsWindow() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String window = UUID.randomUUID().toString();
            f.admit("legacy", 1);
            registerWindow(db, f.admit("stale", 1), UUID.randomUUID().toString());
            String current = f.admit("current", 1);
            registerWindow(db, current, window);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db, window);

            JsonNode claim = new MaintenanceClaimEndpoint(store).poll(f.executor, "epoch", () -> true);
            assertThat(claim.path("taskId").asText()).isEqualTo(current);
            assertThat(claim.has("scopeFingerprint")).isFalse();
            assertThat(store.claim(f.executor, "epoch", () -> true)).isEmpty();
            assertThatThrownBy(() -> new MaintenanceClaimStore(db, "1-1-1-1-1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertCount(db, "maintenance_task_outbox", 2);
        }
    }

    @Test void claimCarriesAndAuditsTheFingerprintOfTheBoundExecutionRevision() throws Exception {
        String fingerprint = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String previousFingerprint = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db, previousFingerprint);
            f.targets.publishExecution(f.executor, 1, Collections.singletonList(
                    new ExecutionTarget("current", Operation.RELATIONS_OVERVIEW, "resource-current", fingerprint)));
            f.targets.publishEntry(f.entry, 1, Collections.singletonList(
                    new EntryTarget("current", Operation.RELATIONS_OVERVIEW, f.executor, 2, "current")));
            String task = f.admit("current", 2);
            MaintenanceClaimEndpoint endpoint = new MaintenanceClaimEndpoint(new MaintenanceClaimStore(db));

            JsonNode claim = endpoint.poll(f.executor, "epoch", () -> true);

            assertThat(claim.path("taskId").asText()).isEqualTo(task);
            assertThat(claim.path("executorRevision").asLong()).isEqualTo(2);
            assertThat(claim.path("scopeFingerprint").asText()).isEqualTo(fingerprint);
            String auditedPin = " AND details_json LIKE '%\"scopeFingerprint\":\"" + fingerprint + "\"%'";
            assertCount(db, "task_events WHERE event_type='DISPATCHED'" + auditedPin, 1);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_DISPATCHED'" + auditedPin, 1);
        }
    }

    @Test void retiresPriorAndCurrentQueuesWhileKeepingDispatchedHolds() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String window = UUID.randomUUID().toString();
            String oldWindow = UUID.randomUUID().toString();
            String dispatched = f.admit("legacy", 1);
            registerWindow(db, dispatched, oldWindow);
            assertThat(new MaintenanceClaimStore(db, oldWindow).claim(f.executor, "old-epoch", () -> true))
                    .isPresent();
            String prior = f.admit("stale", 1);
            String current = f.admit("current", 1);
            registerWindow(db, current, window);

            assertThat(f.retirement.retirePrior(window)).isEqualTo(1);
            assertCount(db, "tasks WHERE task_state='EXPIRED_BEFORE_DISPATCH' AND id='" + prior + "'", 1);
            assertCount(db, "maintenance_task_outbox WHERE task_id='" + current + "'", 1);
            assertThat(f.retirement.retirePrior(window)).isZero();
            assertThat(f.retirement.retireCurrent(window)).isEqualTo(1);
            assertThat(f.retirement.retireCurrent(window)).isZero();

            assertCount(db, "tasks WHERE task_state='EXPIRED_BEFORE_DISPATCH'", 2);
            assertCount(db, "task_events WHERE event_type='EXPIRED_BEFORE_DISPATCH'", 2);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_EXPIRED_BEFORE_DISPATCH'", 2);
            assertCount(db, "maintenance_task_outbox", 0);
            assertCount(db, "maintenance_task_dispatches WHERE task_id='" + dispatched + "'", 1);
            assertCount(db, "account_active_tasks WHERE task_id='" + dispatched + "'", 1);
            assertCount(db, "maintenance_resource_locks WHERE task_id='" + dispatched + "'", 1);
            assertCount(db, "account_active_tasks", 1);
            assertCount(db, "maintenance_resource_locks", 1);
        }
    }

    @Test void retirementRollsBackTheWholeBatchWhenAuditFails() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String window = UUID.randomUUID().toString();
            f.admit("legacy", 1);
            registerWindow(db, f.admit("stale", 1), UUID.randomUUID().toString());
            registerWindow(db, f.admit("current", 1), window);
            sql(db, "ALTER TABLE audit_events ADD CONSTRAINT reject_retirement "
                    + "CHECK (event_type <> 'MAINTENANCE_TASK_EXPIRED_BEFORE_DISPATCH')");

            assertThatThrownBy(() -> f.retirement.retirePrior(window)).isInstanceOf(IllegalStateException.class);
            assertCount(db, "tasks WHERE task_state='QUEUED'", 3);
            assertCount(db, "task_events WHERE event_type='EXPIRED_BEFORE_DISPATCH'", 0);
            assertCount(db, "maintenance_task_outbox", 3);
            assertCount(db, "account_active_tasks", 3);
            assertCount(db, "maintenance_resource_locks", 3);

            sql(db, "ALTER TABLE audit_events DROP CONSTRAINT reject_retirement");
            assertThat(f.retirement.retirePrior(window)).isEqualTo(2);
            assertCount(db, "tasks WHERE task_state='QUEUED'", 1);
            assertCount(db, "maintenance_task_outbox", 1);
            assertCount(db, "account_active_tasks", 1);
            assertCount(db, "maintenance_resource_locks", 1);
        }
    }

    @Test void skipsStaleAndSnapshotlessRowsAndPersistsTheOnlyDispatchAcrossReopen() throws Exception {
        String executor;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            executor = f.executor;
            f.admit("legacy", 1);
            sql(db, "DELETE FROM maintenance_task_bindings");
            f.admit("stale", 1);
            sql(db, "UPDATE maintenance_task_outbox SET queued_at = "
                    + "TIMESTAMP WITH TIME ZONE '2000-01-01 00:00:00+00:00'");
            f.publishEntry(1);
            String current = f.admit("current", 2);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db);

            assertThat(store.claim(f.entry, "epoch-one", () -> true)).isEmpty();
            assertThat(store.claim(executor, "epoch-one", () -> false)).isEmpty();
            assertCount(db, "maintenance_task_outbox", 3);

            MaintenanceClaimStore.Claim claim = store.claim(executor, "epoch-one", () -> true).get();
            assertThat(claim.getTaskId()).isEqualTo(current);
            assertThat(claim.getExecutorNodeId()).isEqualTo(executor);
            assertThat(claim.getExecutorRevision()).isEqualTo(1);
            assertThat(claim.getExecutorTargetId()).isEqualTo("current");
            assertThat(claim.getResourceId()).isEqualTo("resource-current");
            assertThat(claim.getOperation()).isEqualTo(Operation.RELATIONS_OVERVIEW);
            assertThat(claim.getCenterEpoch()).isEqualTo("epoch-one");
            assertThat(claim.getDispatchId()).matches("[0-9a-f-]{36}");
            assertCount(db, "maintenance_task_dispatches", 1);
            assertCount(db, "maintenance_task_outbox", 2);
            assertCount(db, "maintenance_resource_locks", 3);
            assertCount(db, "account_active_tasks", 3);
        }

        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            assertThat(new MaintenanceClaimStore(db).claim(executor, "epoch-two", () -> true)).isEmpty();
            assertCount(db, "maintenance_task_dispatches", 1);
            assertCount(db, "tasks WHERE task_state='DISPATCHED'", 1);
            assertCount(db, "task_events WHERE event_type='DISPATCHED'", 1);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_DISPATCHED'", 1);
        }
    }

    @Test void simultaneousClaimsCreateOnlyOneDispatch() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String taskId = f.admit("current", 1);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Callable<Optional<MaintenanceClaimStore.Claim>> claim = () -> {
                MaintenanceClaimStore store = new MaintenanceClaimStore(db);
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Claims did not start");
                return store.claim(f.executor, "epoch", () -> true);
            };
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Optional<MaintenanceClaimStore.Claim>> first = pool.submit(claim);
                Future<Optional<MaintenanceClaimStore.Claim>> second = pool.submit(claim);
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                start.countDown();
                Optional<MaintenanceClaimStore.Claim> a = first.get(15, TimeUnit.SECONDS);
                Optional<MaintenanceClaimStore.Claim> b = second.get(15, TimeUnit.SECONDS);
                assertThat(a.isPresent() ^ b.isPresent()).isTrue();
                assertThat(a.orElseGet(b::get).getTaskId()).isEqualTo(taskId);
                assertCount(db, "maintenance_task_dispatches", 1);
                assertCount(db, "task_events WHERE event_type='DISPATCHED'", 1);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test void leaseExpiryAfterDispatchWritesRollsBackTheTransaction() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String taskId = f.admit("current", 1);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db);
            AtomicInteger checks = new AtomicInteger();

            assertThat(store.claim(f.executor, "epoch", () -> checks.incrementAndGet() == 1)).isEmpty();
            assertThat(checks).hasValue(2);
            assertCount(db, "maintenance_task_dispatches", 0);
            assertCount(db, "maintenance_task_outbox", 1);
            assertCount(db, "tasks WHERE task_state='QUEUED'", 1);
            assertCount(db, "task_events WHERE event_type='DISPATCHED'", 0);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_DISPATCHED'", 0);
            assertThat(store.claim(f.executor, "epoch", () -> true).get().getTaskId()).isEqualTo(taskId);
        }
    }

    @Test void queuedTasksWithoutTheirResourceOrAccountHoldAreIneligible() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            f.admit("legacy", 1);
            f.admit("stale", 1);
            sql(db, "DELETE FROM maintenance_resource_locks WHERE resource_id='resource-legacy'");
            sql(db, "DELETE FROM account_active_tasks WHERE task_id IN "
                    + "(SELECT task_id FROM maintenance_tasks WHERE resource_id='resource-stale')");

            assertThat(new MaintenanceClaimStore(db).claim(f.executor, "epoch", () -> true)).isEmpty();
            assertCount(db, "maintenance_task_outbox", 2);
            assertCount(db, "maintenance_task_dispatches", 0);
        }
    }

    @Test void auditFailureRollsBackDispatchAndLeavesTheTaskClaimable() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String taskId = f.admit("current", 1);
            MaintenanceClaimStore store = new MaintenanceClaimStore(db);
            sql(db, "ALTER TABLE audit_events ADD CONSTRAINT reject_dispatch "
                    + "CHECK (event_type <> 'MAINTENANCE_TASK_DISPATCHED')");

            assertThatThrownBy(() -> store.claim(f.executor, "epoch", () -> true)).isInstanceOf(SQLException.class);
            assertCount(db, "maintenance_task_dispatches", 0);
            assertCount(db, "maintenance_task_outbox", 1);
            assertCount(db, "tasks WHERE task_state='QUEUED'", 1);
            assertCount(db, "task_events WHERE event_type='DISPATCHED'", 0);

            sql(db, "ALTER TABLE audit_events DROP CONSTRAINT reject_dispatch");
            assertThat(store.claim(f.executor, "epoch", () -> true).get().getTaskId()).isEqualTo(taskId);
        }
    }

    private static void sql(ToolkitDatabase db, String sql) throws SQLException {
        try (Connection c = db.openConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static void registerWindow(ToolkitDatabase db, String taskId, String windowId) throws SQLException {
        sql(db, "INSERT INTO maintenance_browser_admissions(task_id,window_id) VALUES ('"
                + taskId + "','" + windowId + "')");
    }

    private static void assertCount(ToolkitDatabase db, String tableAndCondition, int count) throws SQLException {
        try (Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + tableAndCondition)) {
            assertThat(r.next()).isTrue();
            assertThat(r.getInt(1)).as(tableAndCondition).isEqualTo(count);
        }
    }

    private static final class Fixture {
        private final String entry;
        private final String executor;
        private final MaintenanceTargets targets;
        private final MaintenanceTaskStore tasks;
        private final MaintenanceResultStore results;
        private final MaintenanceQueueRetirement retirement;
        private final AccountService.SessionAuthorization login;

        private Fixture(ToolkitDatabase db) throws Exception {
            this(db, null);
        }

        private Fixture(ToolkitDatabase db, String currentFingerprint) throws Exception {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            entry = pair(registration, "entry");
            executor = pair(registration, "executor");
            targets = new MaintenanceTargets(db);
            targets.publishExecution(executor, 0, Arrays.asList(
                    target("legacy"), target("stale"),
                    new ExecutionTarget("current", Operation.RELATIONS_OVERVIEW, "resource-current", currentFingerprint)));
            publishEntry(0);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            String initial = "fixture-initial-password";
            String password = "fixture-login-password";
            String secondary = "fixture-secondary-password";
            String admin = accounts.initializeAdministrator("administrator", initial).getId();
            accounts.changeLoginPassword(admin, initial, password);
            accounts.setSecondaryPassword(admin, password, secondary);
            String operator = accounts.createOperator(admin, "operator", initial, Collections.singleton(entry),
                    new java.util.HashSet<>(Arrays.asList("db.relations", "package.frontend"))).getId();
            accounts.changeLoginPassword(operator, initial, password);
            accounts.setSecondaryPassword(operator, password, secondary);
            login = accounts.authenticateForSession("operator", password);
            results = new MaintenanceResultStore(accounts, repository);
            tasks = new MaintenanceTaskStore(accounts, repository);
            retirement = new MaintenanceQueueRetirement(accounts, repository);
        }

        private void publishEntry(long expectedRevision) throws SQLException {
            targets.publishEntry(entry, expectedRevision, Arrays.asList(
                    binding("legacy"), binding("stale"), binding("current")));
        }

        private String admit(String target, long revision) {
            return tasks.admit(login, new MaintenanceTaskRequest(entry, target, revision,
                    "request-" + target, Operation.RELATIONS_OVERVIEW)).getTaskId();
        }

        private EntryTarget binding(String target) {
            return new EntryTarget(target, Operation.RELATIONS_OVERVIEW, executor, 1, target);
        }

        private static ExecutionTarget target(String target) {
            return new ExecutionTarget(target, Operation.RELATIONS_OVERVIEW, "resource-" + target);
        }

        private static String pair(NodeRegistrationService registration, String name) throws SQLException {
            Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(5));
            registration.pair(invitation.getNodeId(), invitation.getCode());
            return invitation.getNodeId();
        }
    }
}
