package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hrtoolkit.console.platform.backupbridge.BackupDownloadFrames;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackupDownloadBrokerTest {
    private final MaintenanceDispatch dispatch = dispatch("node-a", UUID.randomUUID().toString());

    @Test void acceptsOnlyTheExpectedPeerAndOneStream() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        try (BackupDownloadBroker broker = new BackupDownloadBroker();
             BackupDownloadBroker.Transfer transfer = broker.reserve(dispatch, destination, deadline(), () -> true)) {
            byte[] body = wire(dispatch, true);
            assertThatThrownBy(() -> broker.receive("node-b", dispatch.getDispatchId(), new ByteArrayInputStream(body),
                    () -> true)).isInstanceOf(IOException.class);
            assertThat(destination.size()).isZero();
            broker.receive("node-a", dispatch.getDispatchId(), new ByteArrayInputStream(body), () -> true);
            assertThat(transfer.completion().get(1, TimeUnit.SECONDS)).isTrue();
            assertThat(destination.toByteArray()).containsExactly((byte) 1, (byte) 2, (byte) 3);
            assertThatThrownBy(() -> broker.receive("node-a", dispatch.getDispatchId(), new ByteArrayInputStream(body),
                    () -> true)).isInstanceOf(IOException.class);
        }
    }

    @Test void truncationOrWrongDispatchNeverDeliversTheLastBlock() throws Exception {
        for (byte[] body : new byte[][] {wire(dispatch, false), wire(dispatch("node-a", UUID.randomUUID().toString()), true)}) {
            ByteArrayOutputStream destination = new ByteArrayOutputStream();
            try (BackupDownloadBroker broker = new BackupDownloadBroker();
                 BackupDownloadBroker.Transfer transfer = broker.reserve(dispatch, destination, deadline(), () -> true)) {
                assertThatThrownBy(() -> broker.receive("node-a", dispatch.getDispatchId(),
                        new ByteArrayInputStream(body), () -> true)).isInstanceOf(IOException.class);
                assertThat(transfer.completion().get(1, TimeUnit.SECONDS)).isFalse();
                assertThat(destination.size()).isZero();
            }
        }
    }

    @Test void closedReservationRefusesTheLateProducer() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        try (BackupDownloadBroker broker = new BackupDownloadBroker()) {
            BackupDownloadBroker.Transfer transfer = broker.reserve(dispatch, destination, deadline(), () -> true);
            transfer.close();
            assertThat(transfer.completion().get(1, TimeUnit.SECONDS)).isFalse();
            assertThatThrownBy(() -> broker.receive("node-a", dispatch.getDispatchId(),
                    new ByteArrayInputStream(wire(dispatch, true)), () -> true)).isInstanceOf(IOException.class);
        }
    }

    @Test void bindsOnlyAWaitingTaskAndRejectsRebindingOrLateAuthorization() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        try (BackupDownloadBroker broker = new BackupDownloadBroker()) {
            assertThat(broker.bind(dispatch)).isFalse();
            try (BackupDownloadBroker.WaitingDownload waiting =
                         broker.awaitDispatch(dispatch.getTaskId(), destination, deadline(), () -> true)) {
                assertThat(broker.bind(dispatch)).isTrue();
                assertThat(broker.bind(dispatch)).isTrue();
                assertThat(broker.bind(dispatch("node-a", UUID.randomUUID().toString()))).isFalse();
                assertThatThrownBy(() -> broker.receive("node-a", dispatch.getDispatchId(),
                        new ByteArrayInputStream(wire(dispatch, true)), () -> true)).isInstanceOf(IOException.class);
                assertThat(broker.activate(dispatch.getTaskId(), dispatch.getDispatchId())).isTrue();
                broker.receive("node-a", dispatch.getDispatchId(), new ByteArrayInputStream(wire(dispatch, true)),
                        () -> true);
                assertThat(waiting.completion().get(1, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(broker.bind(dispatch)).isFalse();
        }
    }

    private static byte[] wire(MaintenanceDispatch dispatch, boolean complete) throws IOException {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        BackupDownloadFrames.Writer writer = new BackupDownloadFrames.Writer(wire, 3,
                BackupDownloadBroker.digest(dispatch), () -> true);
        writer.write(new byte[]{1, 2, 3});
        if (complete) writer.finish();
        return wire.toByteArray();
    }

    private static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    }

    private static MaintenanceDispatch dispatch(String node, String id) {
        String task = "f3b29351-9323-4ce2-b998-0235a4020ea8";
        String epoch = "26f129ea-53b5-4402-9536-2c1471419376";
        String scope = String.join("", java.util.Collections.nCopies(64, "a"));
        return new MaintenanceDispatch(task, id, node, 1, "target", "resource", Operation.BACKUP_ARTIFACT_DOWNLOAD,
                epoch, 1, scope, JsonNodeFactory.instance.objectNode().put("attemptId", task)
                        .put("artifactToken", scope).put("sizeBytes", 3));
    }
}
