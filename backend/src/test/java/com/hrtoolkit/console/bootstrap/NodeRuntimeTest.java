package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.registration.*;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

class NodeRuntimeTest {
    @TempDir Path root;

    @Test void nodeEnrollsOverPinnedTlsAndRestartsWithoutReusingInvitation() throws Exception {
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
        TlsIdentity identity = TlsIdentity.loadOrCreate(root.resolve("center-identity"));
        try (ToolkitDatabase database = new ToolkitDatabase(root.resolve("center-data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(database);
            Invitation invitation = registration.createInvitation("测试节点", Duration.ofMinutes(5));
            try (MachineControlServer machine = new MachineControlServer(identity, registration)) {
                machine.start(new InetSocketAddress("127.0.0.1", 0));
                Path file = root.resolve("node.yml");
                Map<String, String> input = new LinkedHashMap<>();
                input.put("centerUrl", "https://127.0.0.1:" + machine.port());
                input.put("centerFingerprint", identity.fingerprint());
                input.put("nodeId", invitation.getNodeId());
                input.put("pairingCode", invitation.getCode());
                yaml.writeValue(file.toFile(), input);
                try (NodeRuntime node = NodeRuntime.start(file)) { awaitLease(node); }
                Map<?, ?> saved = yaml.readValue(file.toFile(), Map.class);
                assertThat(saved.containsKey("pairingCode")).isFalse();
                assertThat(registration.authenticate(invitation.getNodeId(), (String) saved.get("credential"))).isTrue();
                try (NodeRuntime node = NodeRuntime.start(file)) { awaitLease(node); }
            }
        }
    }

    private void awaitLease(NodeRuntime runtime) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!runtime.connector().currentLease().isPresent() && System.nanoTime() < until) Thread.sleep(10);
        assertThat(runtime.connector().currentLease()).isPresent();
    }
}
