package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.registration.*;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.NodeProbeBroker;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.*;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import static org.assertj.core.api.Assertions.*;

class CenterHostProbesTest {
    @TempDir Path root;
    private ToolkitDatabase database;
    private AccountService accounts;
    private NodeRegistrationService registration;
    private NodeProbeBroker broker;
    private CenterHostProbes service;
    private String admin;
    private String node;
    private String other;
    private String operator;

    @BeforeEach void open() throws Exception {
        database = new ToolkitDatabase(root);
        accounts = new AccountService(new JdbcAccountRepository(database), new SecretHasher(), id -> { });
        admin = accounts.initializeAdministrator("administrator", "fixture-initial-admin").getId();
        accounts.changeLoginPassword(admin, "fixture-initial-admin", "fixture-ready-admin");
        accounts.setSecondaryPassword(admin, "fixture-ready-admin", "fixture-secondary");
        registration = new NodeRegistrationService(database, () -> Instant.EPOCH);
        node = online("application A"); other = online("application B");
        broker = new NodeProbeBroker(() -> 0L);
        service = new CenterHostProbes(accounts, registration, broker, () -> Instant.EPOCH);
        operator = accounts.createOperator(admin, "user01", "fixture-initial-user",
                Collections.singleton(node), Collections.singleton("host.read")).getId();
        accounts.changeLoginPassword(operator, "fixture-initial-user", "fixture-ready-user");
        accounts.setSecondaryPassword(operator, "fixture-ready-user", "fixture-secondary");
    }

    @AfterEach void close() throws Exception { broker.close(); database.close(); }

    @Test void collectsOnlyTheSelectedRemoteNodeAndOmitsPrivateOrIrrelevantFields() throws Exception {
        CompletableFuture<com.fasterxml.jackson.databind.JsonNode> result = service.request(operator, node);
        assertThat(broker.poll(other)).isEmpty();
        NodeProbeBroker.Request claimed = broker.poll(node).get();
        ObjectNode sample = sample("NODE_A");
        ((ObjectNode) sample.get("javaRuntime")).put("inputArguments", "PRIVATE_ARGUMENT");
        sample.put("credential", "PRIVATE_MACHINE_SECRET");
        assertThat(broker.complete(node, claimed.getId(), sample)).isTrue();
        assertThat(result.join().path("system").path("hostname").asText()).isEqualTo("NODE_A");
        assertThat(result.join().toString()).doesNotContain("PRIVATE_");
    }

    @Test void unauthorizedNodeAndRevokedFeatureNeverEnterTheQueue() {
        assertThatThrownBy(() -> service.request(operator, other)).isInstanceOf(SecurityException.class);
        accounts.replaceGrants(admin, operator, Collections.singleton(node), Collections.emptySet());
        assertThatThrownBy(() -> service.request(operator, node)).isInstanceOf(SecurityException.class);
        assertThat(broker.poll(node)).isEmpty();
        assertThat(broker.poll(other)).isEmpty();
    }

    @Test void rechecksPermissionsBeforeReleasingAnAlreadyCollectedSample() {
        CompletableFuture<com.fasterxml.jackson.databind.JsonNode> result = service.request(operator, node);
        NodeProbeBroker.Request claimed = broker.poll(node).get();
        accounts.replaceGrants(admin, operator, Collections.singleton(node), Collections.emptySet());
        broker.complete(node, claimed.getId(), sample("NODE_A"));
        assertThatThrownBy(result::join).hasCauseInstanceOf(SecurityException.class);
    }

    @Test void offlineNodeAndInvalidOrFailedSamplesAreNotPresentedAsSuccess() throws Exception {
        registration.revoke(other);
        assertThatThrownBy(() -> service.request(admin, other)).isInstanceOf(CenterHostProbes.Unavailable.class);
        assertThat(broker.poll(other)).isEmpty();
        CompletableFuture<com.fasterxml.jackson.databind.JsonNode> result = service.request(operator, node);
        NodeProbeBroker.Request claimed = broker.poll(node).get();
        broker.complete(node, claimed.getId(), new ObjectMapper().createObjectNode().put("failed", true));
        assertThatThrownBy(result::join).hasCauseInstanceOf(CenterHostProbes.Unavailable.class);
    }

    private String online(String name) throws Exception {
        Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(10));
        registration.pair(invitation.getNodeId(), invitation.getCode());
        registration.recordHeartbeat(invitation.getNodeId());
        return invitation.getNodeId();
    }

    private ObjectNode sample(String hostname) {
        ObjectNode result = new ObjectMapper().createObjectNode().put("collectedAt", Instant.EPOCH.toString());
        result.putObject("system").put("hostname", hostname);
        result.putObject("hardware").put("cpuCores", 4);
        result.putObject("javaRuntime").put("version", "1.8");
        return result;
    }
}
