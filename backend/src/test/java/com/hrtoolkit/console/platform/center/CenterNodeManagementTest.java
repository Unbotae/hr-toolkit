package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeCredential;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class CenterNodeManagementTest {
    private static final String PIN = String.join("", Collections.nCopies(64, "a"));
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-01T00:00:00Z"));
    private ToolkitDatabase db;
    private AccountService accounts;
    private NodeRegistrationService registration;
    private CenterNodeManagement management;
    private String admin;
    private String initial;

    @BeforeEach void open() throws Exception {
        db = new ToolkitDatabase(directory);
        accounts = new AccountService(new JdbcAccountRepository(db), new SecretHasher(), id -> { });
        initial = UUID.randomUUID().toString();
        admin = accounts.initializeAdministrator("administrator", initial).getId();
        registration = new NodeRegistrationService(db, now::get);
        management = new CenterNodeManagement(accounts, registration, PIN, now::get);
    }

    @AfterEach void close() throws Exception { if (db != null) db.close(); }

    @Test
    void requiresCurrentReadyAdministratorForEveryOperation() throws Exception {
        assertDenied(null);
        assertDenied("unknown");
        assertDenied(admin);
        readyAdministrator();
        Invitation node = registration.createInvitation("operator scope", Duration.ofMinutes(1));
        String password = UUID.randomUUID().toString();
        String operator = accounts.createOperator(admin, "operator", password,
                Collections.singleton(node.getNodeId()), Collections.emptySet()).getId();
        String changed = UUID.randomUUID().toString();
        accounts.changeLoginPassword(operator, password, changed);
        accounts.setSecondaryPassword(operator, changed, UUID.randomUUID().toString());
        assertDenied(operator);
        assertThat(management.listNodes(admin)).hasSize(1);
        db.transaction(c -> {
            try (java.sql.PreparedStatement s = c.prepareStatement("UPDATE accounts SET secondary_reset_required = ? WHERE id = ?")) {
                s.setBoolean(1, true);
                s.setString(2, admin);
                s.executeUpdate();
            }
            return null;
        });
        assertDenied(admin);
    }

    @Test
    void createsFixedTenMinuteInvitationWithStringTimesAndNoInventorySecret() throws Exception {
        readyAdministrator();
        CenterNodeManagement.InvitationResponse invitation = management.createInvitation(admin, "  HR node  ");
        assertThat(invitation.getNodeId()).isNotBlank();
        assertThat(invitation.getCode()).matches("[A-Za-z0-9_-]{43}");
        assertThat(invitation.getExpiresAt()).isEqualTo(now.get().plusSeconds(600).toString());
        assertThat(invitation.getFingerprint()).isEqualTo(PIN);
        JsonNode encoded = JSON.readTree(JSON.writeValueAsString(invitation));
        assertThat(fields(encoded)).containsExactlyInAnyOrder("nodeId", "code", "expiresAt", "fingerprint");
        assertThat(encoded.get("expiresAt").isTextual()).isTrue();
        String list = JSON.writeValueAsString(management.listNodes(admin));
        assertThat(list).doesNotContain(invitation.getCode(), "credential", "password", "hash");
        assertThat(invitation.toString()).doesNotContain(invitation.getCode());
        assertThat(management.listNodes(admin).get(0).getName()).isEqualTo("HR node");
    }

    @Test
    void inventoryUsesActualHeartbeatNotPairedAndNeverClaimsInitialized() throws Exception {
        readyAdministrator();
        CenterNodeManagement.InvitationResponse invitation = management.createInvitation(admin, "inventory");
        CenterNodeManagement.NodeSummary pending = management.listNodes(admin).get(0);
        assertThat(pending.getLifecycle()).isEqualTo("PENDING");
        assertThat(pending.getLastSeenAt()).isNull();
        assertThat(pending.isOnline()).isFalse();
        assertThat(pending.getConfigurationStatus()).isEqualTo("UNVERIFIED");
        NodeCredential credential = registration.pair(invitation.getNodeId(), invitation.getCode());
        assertThat(registration.authenticate(credential.getNodeId(), credential.getCredential())).isTrue();
        assertThat(management.listNodes(admin).get(0).getLifecycle()).isEqualTo("PAIRED");
        assertThat(management.listNodes(admin).get(0).isOnline()).isFalse();
        registration.recordHeartbeat(invitation.getNodeId());
        List<CenterNodeManagement.NodeSummary> online = management.listNodes(admin);
        assertThat(online.get(0).isOnline()).isTrue();
        assertThat(online.get(0).getLastSeenAt()).isEqualTo(now.get().toString());
        assertThat(online.get(0).getConfigurationStatus()).isEqualTo("UNVERIFIED");
        JsonNode body = JSON.readTree(JSON.writeValueAsString(online)).get(0);
        assertThat(fields(body)).containsExactlyInAnyOrder("id", "name", "lifecycle", "lastSeenAt", "online", "configurationStatus");
        assertThatThrownBy(online::clear).isInstanceOf(UnsupportedOperationException.class);
        now.set(now.get().plusSeconds(30));
        assertThat(management.listNodes(admin).get(0).isOnline()).isFalse();
    }

    @Test
    void enrollmentFileMatchesNodeBootstrapWithoutOsOrLongLivedCredentials() throws Exception {
        readyAdministrator();
        CenterNodeManagement.InvitationResponse invitation = management.createInvitation(admin, "download");
        String file = management.enrollmentFile(admin, "HTTPS://Example.COM:9443/", invitation.getNodeId(), invitation.getCode());
        JsonNode parsed = new ObjectMapper(new YAMLFactory()).readTree(file);
        assertThat(fields(parsed)).containsExactlyInAnyOrder("centerUrl", "centerFingerprint", "nodeId", "pairingCode");
        assertThat(parsed.get("centerUrl").asText()).isEqualTo("https://example.com:9443/");
        assertThat(parsed.get("centerFingerprint").asText()).isEqualTo(PIN);
        assertThat(parsed.get("nodeId").asText()).isEqualTo(invitation.getNodeId());
        assertThat(parsed.get("pairingCode").asText()).isEqualTo(invitation.getCode());
        assertThat(file).doesNotContain("password", "username", "credential");
        assertThat(management.listNodes(admin).get(0).getLifecycle()).isEqualTo("PENDING");
    }

    @Test
    void rejectsNonRootOrCredentialBearingCenterUrlsWithoutEchoingInput() throws Exception {
        readyAdministrator();
        CenterNodeManagement.InvitationResponse invitation = management.createInvitation(admin, "bad url");
        for (String url : Arrays.asList(null, "", "http://host/", "//host/", "https:///", "https://user:must-not-appear@host/",
                "https://host/path", "https://host//", "https://host/./", "https://host/%2f", "https://host/?query",
                "https://host/#fragment", "https://host:0/", "https://host:65536/", "https://host:/", " https://host/", "https://host/\n")) {
            assertThatThrownBy(() -> management.enrollmentFile(admin, url, invitation.getNodeId(), invitation.getCode()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("must-not-appear");
        }
        String ipv6 = management.enrollmentFile(admin, "https://[::1]:9443", invitation.getNodeId(), invitation.getCode());
        assertThat(JSON.readTree(ipv6).get("centerUrl").asText()).isEqualTo("https://[::1]:9443/");
    }

    @Test
    void rejectsMalformedFingerprintNodeIdAndCode() throws Exception {
        readyAdministrator();
        for (String pin : Arrays.asList(null, "", "not-a-fingerprint", PIN + "a")) {
            assertThatThrownBy(() -> new CenterNodeManagement(accounts, registration, pin, now::get)).isInstanceOf(IllegalArgumentException.class);
        }
        CenterNodeManagement.InvitationResponse invitation = management.createInvitation(admin, "safe fields");
        assertThatThrownBy(() -> management.enrollmentFile(admin, "https://host", "../node", invitation.getCode())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> management.enrollmentFile(admin, "https://host", invitation.getNodeId(), "invalid\ncode")).isInstanceOf(IllegalArgumentException.class);
        CenterNodeManagement upper = new CenterNodeManagement(accounts, registration, PIN.toUpperCase(java.util.Locale.ROOT), now::get);
        assertThat(upper.createInvitation(admin, "normalized pin").getFingerprint()).isEqualTo(PIN);
    }

    @Test
    void revokeDelegatesDurablyAndImmediatelyProjectsOffline() throws Exception {
        readyAdministrator();
        CenterNodeManagement.InvitationResponse invitation = management.createInvitation(admin, "revoke");
        NodeCredential credential = registration.pair(invitation.getNodeId(), invitation.getCode());
        registration.recordHeartbeat(invitation.getNodeId());
        assertThat(management.listNodes(admin).get(0).isOnline()).isTrue();
        assertThat(management.revoke(admin, invitation.getNodeId())).isTrue();
        assertThat(management.revoke(admin, invitation.getNodeId())).isFalse();
        assertThat(registration.authenticate(credential.getNodeId(), credential.getCredential())).isFalse();
        CenterNodeManagement.NodeSummary revoked = management.listNodes(admin).get(0);
        assertThat(revoked.getLifecycle()).isEqualTo("REVOKED");
        assertThat(revoked.isOnline()).isFalse();
        assertThat(revoked.getConfigurationStatus()).isEqualTo("UNVERIFIED");
    }

    private void assertDenied(String actor) {
        assertThatThrownBy(() -> management.listNodes(actor)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> management.createInvitation(actor, "denied")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> management.revoke(actor, "unknown")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> management.enrollmentFile(actor, "https://host", "unknown", "invalid")).isInstanceOf(SecurityException.class);
    }

    private void readyAdministrator() {
        String changed = UUID.randomUUID().toString();
        accounts.changeLoginPassword(admin, initial, changed);
        accounts.setSecondaryPassword(admin, changed, UUID.randomUUID().toString());
    }

    private static Set<String> fields(JsonNode object) {
        Set<String> fields = new HashSet<>();
        object.fieldNames().forEachRemaining(fields::add);
        return fields;
    }
}
