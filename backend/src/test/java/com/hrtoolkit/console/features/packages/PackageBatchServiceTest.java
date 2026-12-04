package com.hrtoolkit.console.features.packages;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PackageBatchServiceTest {
    @TempDir Path root;
    private final String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString();
    private final String batch = UUID.randomUUID().toString();
    private PackageBatchService opened() throws IOException {
        return new PackageBatchService(root);
    }

    private PackageBatchService.Batch ready(PackageBatchService s) throws IOException {
        s.create(batch, "WAR", "HR.war", 3, Arrays.asList(new PackageBatchService.Target(b, "B", "2"),
                new PackageBatchService.Target(a, "A", "1")));
        return s.file(batch, new ByteArrayInputStream(new byte[] {
            1, 2, 3
        }));
    }

    @Test
    void joinsOnlyTheRunningStageOfTheMatchingNodeJob() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode view = json.createObjectNode();
        view.putArray("records").addObject().put("id", a).put("status", "RUNNING");
        com.fasterxml.jackson.databind.node.ObjectNode active = view.putObject("activeJob").put("id", b).put("status", "RUNNING");
        com.fasterxml.jackson.databind.node.ArrayNode stages = active.putArray("stages");
        stages.addObject().put("label", "校验").put("status", "SUCCEEDED");
        stages.addObject().put("label", "部署").put("status", "RUNNING");
        assertFalse(CenterPackageRoutes.find(view, a).has("nodeStage"));
        active.put("id", a);
        assertEquals("部署", CenterPackageRoutes.find(view, a).path("nodeStage").asText());
        assertFalse(view.path("records").get(0).has("nodeStage"));
    }

    @Test
    void aChunkNeedsAnExactReceiptFromTheCurrentUpload() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode receipt = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        receipt.put("id", a).put("uploadedBytes", 512L);
        assertEquals(512L, CenterPackageNodeClient.confirmedOffset(receipt, a, 512L));
        assertThrows(IOException.class, () -> CenterPackageNodeClient.confirmedOffset(receipt, a, 1024L));
        assertThrows(IOException.class, () -> CenterPackageNodeClient.confirmedOffset(receipt, b, 512L));
        receipt.remove("uploadedBytes");
        assertThrows(IOException.class, () -> CenterPackageNodeClient.confirmedOffset(receipt, a, 512L));
    }

    @Test
    void liveTransferIsScopedToAnAttemptAndOnlyJournaledAtStateChanges() throws Exception {
        PackageBatchService service = opened();
        ready(service);
        String request = UUID.randomUUID().toString();
        service.begin(batch, b, "START", request);
        Path journal = root.resolve("package-batches").resolve(batch).resolve("batch.json");
        byte[] initial = java.nio.file.Files.readAllBytes(journal);
        service.transferred(batch, request, 0);
        service.transferred(batch, request, 2);
        assertEquals(Long.valueOf(2), service.list().get(0).targets.get(0).attempts.get(0).transferredBytes);
        assertArrayEquals(initial, java.nio.file.Files.readAllBytes(journal));
        service.unavailable(batch, request, "传输中断");
        service.finishTransfer(batch, request);
        assertEquals(Long.valueOf(2), opened().get(batch).targets.get(0).attempts.get(0).transferredBytes);
        service.begin(batch, b, "RESUME", UUID.randomUUID().toString());
        service.transferred(batch, request, 0);
        assertEquals(Long.valueOf(0), service.get(batch).targets.get(0).attempts.get(0).transferredBytes);
        service.transferred(batch, request, 3);
        service.submitting(batch, request);
        service.observe(batch, request, "RUNNING", "部署中", null, "停止 Tomcat");
        service.observe(batch, request, "RUNNING", "部署中", null);
        assertEquals("停止 Tomcat", service.get(batch).targets.get(0).attempts.get(0).nodeStage);
        service.observe(batch, request, "FAILED", "启动失败");
        service.finishTransfer(batch, request);
        String retry = UUID.randomUUID().toString();
        service.begin(batch, b, "RETRY", retry);
        List<PackageBatchService.Attempt> attempts = service.get(batch).targets.get(0).attempts;
        assertEquals(Long.valueOf(3), attempts.get(0).transferredBytes);
        assertNull(attempts.get(0).nodeStage);
        assertNull(attempts.get(1).transferredBytes);
    }

    @Test
    void duplicateSubmissionRebootFailureRollbackAndRetryKeepOrder() throws Exception {
        PackageBatchService s = opened();
        ready(s);
        String first = UUID.randomUUID().toString();
        PackageBatchService.Dispatch d = s.begin(batch, b, "START", first);
        assertEquals(first, d.attempt.id);
        s = opened();
        assertEquals(first, s.begin(batch, b, "RESUME", UUID.randomUUID().toString()).attempt.id);
        final PackageBatchService reboot = s;
        assertThrows(IllegalArgumentException.class, () -> reboot.begin(batch, a, "START", UUID.randomUUID().toString()));
        s.observe(batch, first, "FAILED", "启动失败");
        assertThrows(IllegalArgumentException.class, () -> reboot.begin(batch, a, "START", UUID.randomUUID().toString()));
        String rollback = UUID.randomUUID().toString();
        assertEquals(first, s.begin(batch, b, "ROLLBACK", rollback).origin);
        s.observe(batch, rollback, "SUCCESS", "已恢复");
        assertEquals("RECOVERED", s.get(batch).state);
        String retry = UUID.randomUUID().toString();
        assertEquals(first, s.begin(batch, b, "RETRY", retry).origin);
        s.observe(batch, retry, "SUCCESS", "完成");
        assertEquals("CONFIRM", s.get(batch).state);
        assertEquals(0, s.get(batch).index);
        String next = UUID.randomUUID().toString();
        s.begin(batch, a, "NEXT", next);
        s.observe(batch, next, "SUCCESS", "完成");
        assertEquals("DONE", opened().get(batch).state);
        assertEquals(3, opened().get(batch).targets.get(0).attempts.size());
        assertEquals("FAILED", opened().get(batch).targets.get(0).attempts.get(0).status);
    }

    @Test
    void unavailableNodeIsResumableAndAnUnknownAdmissionCannotBeTerminated() throws Exception {
        PackageBatchService s = opened();
        ready(s);
        String request = UUID.randomUUID().toString();
        s.begin(batch, b, "START", request);
        s.submitting(batch, request);
        s.unavailable(batch, request, "节点离线");
        assertEquals("CHECK", opened().get(batch).state);
        assertThrows(IllegalArgumentException.class, () -> s.end(batch));
        assertEquals(request, s.begin(batch, b, "RESUME", UUID.randomUUID().toString()).attempt.id);
        s.observe(batch, request, "FAILED", "失败");
        s.end(batch);
        assertEquals("ENDED", opened().get(batch).state);
    }

    @Test
    void replacePackageOnlyAfterEndingPriorBatchOfSameType() throws Exception {
        PackageBatchService s = opened();
        ready(s);
        String second = UUID.randomUUID().toString();
        assertThrows(IllegalArgumentException.class, () -> s.create(second, "WAR", "new.war", 8,
                Collections.singletonList(new PackageBatchService.Target(a, "A", "1"))));
        String front = UUID.randomUUID().toString();
        s.create(front, "FRONTEND", "other.zip", 8, Collections.singletonList(new PackageBatchService.Target(a, "A", "1")));
        s.end(batch);
        s.create(second, "WAR", "new.war", 8, Collections.singletonList(new PackageBatchService.Target(a, "A", "1")));
    }

    @Test
    void aDefiniteRejectionOfRecoveryAllowsADifferentRecoveryAction() throws Exception {
        PackageBatchService s = opened();
        ready(s);
        String first = UUID.randomUUID().toString();
        s.begin(batch, b, "START", first);
        s.observe(batch, first, "FAILED", "失败");
        String denied = UUID.randomUUID().toString();
        s.begin(batch, b, "RETRY", denied);
        s.submitting(batch, denied);
        assertEquals("FAILED", s.rejected(batch, denied, "须先回退").state);
        assertEquals("NOT_ADMITTED", s.get(batch).targets.get(0).attempts.get(1).status);
        s.begin(batch, b, "ROLLBACK", UUID.randomUUID().toString());
    }

    @Test
    void cleaningOnlyAnEndedBatchPreservesTheHashAndFullExecutionHistory() throws Exception {
        PackageBatchService service = opened();
        ready(service);
        assertThrows(IllegalArgumentException.class, () -> service.cleanArtifact(batch));
        String request = UUID.randomUUID().toString();
        service.begin(batch, b, "START", request);
        service.observe(batch, request, "FAILED", "启动失败");
        String digest = service.get(batch).sha256;
        service.end(batch);
        service.cleanArtifact(batch);
        assertFalse(java.nio.file.Files.exists(service.artifact(batch)));
        assertNotNull(service.cleanArtifact(batch).cleanedAt);
        PackageBatchService.Batch archived = opened().get(batch);
        assertEquals(digest, archived.sha256);
        assertEquals("FAILED", archived.targets.get(0).attempts.get(0).status);
        assertTrue(archived.targets.get(1).attempts.isEmpty());
    }

    @Test
    void brokenUploadRemainsReplaceableAndFrozenBytesCannotChange() throws Exception {
        PackageBatchService s = opened();
        s.create(batch, "WAR", "HR.war", 3, Collections.singletonList(new PackageBatchService.Target(a, "A", "1")));
        assertThrows(IllegalArgumentException.class, () -> s.file(batch, new ByteArrayInputStream(new byte[] {
            1
        })));
        assertThrows(IllegalArgumentException.class, () -> s.begin(batch, a, "START", UUID.randomUUID().toString()));
        s.file(batch, new ByteArrayInputStream(new byte[] {
            1, 2, 3
        }));
        assertThrows(IllegalArgumentException.class, () -> s.file(batch, new ByteArrayInputStream(new byte[] {
            3, 2, 1
        })));
        assertEquals(64, s.get(batch).sha256.length());
    }

}
