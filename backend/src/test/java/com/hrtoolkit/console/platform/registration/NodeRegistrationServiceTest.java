package com.hrtoolkit.console.platform.registration;

import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class NodeRegistrationServiceTest {
    @TempDir Path directory;
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-01T00:00:00Z"));

    @Test
    void onlyExplicitInvitationsCreateNodes() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            assertThat(service.authenticate("unknown", "unknown")).isFalse();
            assertThatThrownBy(() -> service.pair("unknown", "unknown")).isInstanceOf(SecurityException.class);
            assertThat(service.revoke("unknown")).isFalse();
            assertThat(service.listInventory()).isEmpty();
            String name = "node '); DROP TABLE nodes; --";
            Invitation invitation = service.createInvitation("  " + name + "  ", Duration.ofMinutes(5));
            assertThat(invitation.getNodeId()).isNotBlank();
            assertThat(invitation.getCode()).matches("[A-Za-z0-9_-]{43}");
            assertThat(invitation.getExpiresAt()).isEqualTo(now.get().plusSeconds(300));
            assertThat(service.listInventory()).hasSize(1);
            NodeInventoryEntry entry = service.listInventory().get(0);
            assertThat(entry.getNodeId()).isEqualTo(invitation.getNodeId());
            assertThat(entry.getName()).isEqualTo(name);
            assertThat(entry.getLifecycle()).isEqualTo(NodeLifecycle.PENDING);
            assertThat(entry.getCreatedAt()).isEqualTo(now.get());
            assertThat(entry.getPairedAt()).isNull();
            assertThat(entry.getRevokedAt()).isNull();
            assertThat(entry.getInvitationExpiresAt()).isEqualTo(invitation.getExpiresAt());
            assertThatThrownBy(() -> service.listInventory().clear()).isInstanceOf(UnsupportedOperationException.class);
            assertThat(script(db)).doesNotContain(invitation.getCode());
        }
    }

    @Test
    void wrongCodeDoesNotConsumeInvitationAndSuccessfulCodeCannotReplay() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            Invitation invitation = service.createInvitation("node", Duration.ofMinutes(1));
            Invitation another = service.createInvitation("other", Duration.ofMinutes(1));
            assertThat(another.getCode()).isNotEqualTo(invitation.getCode());
            assertThatThrownBy(() -> service.pair(invitation.getNodeId(), another.getCode())).isInstanceOf(SecurityException.class);
            NodeCredential paired = service.pair(invitation.getNodeId(), invitation.getCode());
            assertThat(paired.getNodeId()).isEqualTo(invitation.getNodeId());
            assertThat(paired.getCredential()).matches("[A-Za-z0-9_-]{43}").isNotEqualTo(invitation.getCode());
            assertThat(service.authenticate(paired.getNodeId(), paired.getCredential())).isTrue();
            assertThat(service.authenticate(paired.getNodeId(), invitation.getCode())).isFalse();
            assertThat(service.authenticate(another.getNodeId(), paired.getCredential())).isFalse();
            assertThat(service.authenticate(paired.getNodeId(), another.getCode())).isFalse();
            assertThatThrownBy(() -> service.pair(invitation.getNodeId(), invitation.getCode())).isInstanceOf(SecurityException.class);
            assertThat(service.listInventory().stream().filter(e -> e.getNodeId().equals(paired.getNodeId())).findFirst().get().getLifecycle()).isEqualTo(NodeLifecycle.PAIRED);
            assertThat(invitation.toString()).doesNotContain(invitation.getCode());
            assertThat(paired.toString()).doesNotContain(paired.getCredential());
        }
    }

    @Test
    void expiresExactlyAtInjectedInstantIncludingSubMicrosecondBoundary() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            Invitation first = service.createInvitation("before", Duration.ofNanos(10));
            Invitation second = service.createInvitation("boundary", Duration.ofNanos(10));
            now.set(now.get().plusNanos(9));
            assertThat(service.pair(first.getNodeId(), first.getCode())).isNotNull();
            now.set(now.get().plusNanos(1));
            assertThatThrownBy(() -> service.pair(second.getNodeId(), second.getCode())).isInstanceOf(SecurityException.class);
            now.set(now.get().plusSeconds(1));
            assertThatThrownBy(() -> service.pair(second.getNodeId(), second.getCode())).isInstanceOf(SecurityException.class);
            assertThat(service.listInventory().stream().filter(e -> e.getNodeId().equals(second.getNodeId())).findFirst().get().getLifecycle()).isEqualTo(NodeLifecycle.PENDING);
        }
    }

    @Test
    void reopensPendingInvitationsAndPairedCredentialsWithoutStoringPlaintext() throws Exception {
        Invitation invitation;
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            invitation = service(db).createInvitation("durable", Duration.ofMinutes(2));
            assertThat(script(db)).doesNotContain(invitation.getCode());
        }
        NodeCredential credential;
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            credential = service(db).pair(invitation.getNodeId(), invitation.getCode());
            assertThat(script(db)).doesNotContain(invitation.getCode(), credential.getCredential());
            try (Connection c = db.openConnection(); PreparedStatement s = c.prepareStatement("SELECT invitation_hash, credential_hash FROM node_enrollments WHERE node_id = ?")) {
                s.setString(1, invitation.getNodeId());
                try (ResultSet r = s.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getBytes(1)).isNull();
                    assertThat(r.getBytes(2)).hasSize(32);
                }
            }
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            assertThat(service.authenticate(credential.getNodeId(), credential.getCredential())).isTrue();
            assertThatThrownBy(() -> service.pair(invitation.getNodeId(), invitation.getCode())).isInstanceOf(SecurityException.class);
            assertThat(service.listInventory().get(0).getPairedAt()).isEqualTo(now.get());
            assertThat(script(db)).doesNotContain(invitation.getCode(), credential.getCredential());
        }
        String fileBytes = new String(Files.readAllBytes(directory.resolve("toolkit.mv.db")), StandardCharsets.ISO_8859_1);
        assertThat(fileBytes).doesNotContain(invitation.getCode(), credential.getCredential());
    }

    @Test
    void checksExpiryAfterObtainingTheDatabaseRowLock() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            Invitation invitation = service.createInvitation("wait for lock", Duration.ofSeconds(10));
            ExecutorService pool = Executors.newSingleThreadExecutor();
            CountDownLatch entered = new CountDownLatch(1);
            try (Connection c = db.openConnection(); PreparedStatement s = c.prepareStatement("SELECT node_id FROM node_enrollments WHERE node_id = ? FOR UPDATE")) {
                c.setAutoCommit(false);
                s.setString(1, invitation.getNodeId());
                try (ResultSet r = s.executeQuery()) { assertThat(r.next()).isTrue(); }
                Future<NodeCredential> future = pool.submit(() -> {
                    entered.countDown();
                    return service.pair(invitation.getNodeId(), invitation.getCode());
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> future.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                now.set(invitation.getExpiresAt());
                c.commit();
                assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(SecurityException.class);
                assertThat(service.listInventory().get(0).getLifecycle()).isEqualTo(NodeLifecycle.PENDING);
            } finally {
                pool.shutdownNow();
                assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void concurrentPairingAcrossServiceAndDatabaseHandlesSucceedsExactlyOnce() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory); ToolkitDatabase peer = new ToolkitDatabase(directory)) {
            Invitation invitation = service(db).createInvitation("race", Duration.ofMinutes(1));
            ExecutorService pool = Executors.newFixedThreadPool(10);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<NodeCredential>> futures = new ArrayList<>();
            try {
                for (int i = 0; i < 10; i++) {
                    NodeRegistrationService service = service(i % 2 == 0 ? db : peer);
                    futures.add(pool.submit(() -> {
                        start.await();
                        try { return service.pair(invitation.getNodeId(), invitation.getCode()); }
                        catch (SecurityException expected) { return null; }
                    }));
                }
                start.countDown();
                List<NodeCredential> successes = new ArrayList<>();
                for (Future<NodeCredential> future : futures) {
                    NodeCredential result = future.get(20, TimeUnit.SECONDS);
                    if (result != null) successes.add(result);
                }
                assertThat(successes).hasSize(1);
                assertThat(service(db).authenticate(invitation.getNodeId(), successes.get(0).getCredential())).isTrue();
            } finally {
                start.countDown();
                pool.shutdownNow();
                assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void revokesPendingAndPairedNodesPermanentlyAcrossReopen() throws Exception {
        NodeCredential paired;
        Invitation pending;
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            pending = service.createInvitation("pending", Duration.ofMinutes(1));
            Invitation invited = service.createInvitation("paired", Duration.ofMinutes(1));
            paired = service.pair(invited.getNodeId(), invited.getCode());
            now.set(now.get().plusSeconds(1));
            assertThat(service.revoke(pending.getNodeId())).isTrue();
            assertThat(service.revoke(paired.getNodeId())).isTrue();
            assertThat(service.revoke(paired.getNodeId())).isFalse();
            assertThat(service.authenticate(paired.getNodeId(), paired.getCredential())).isFalse();
            assertThatThrownBy(() -> service.pair(pending.getNodeId(), pending.getCode())).isInstanceOf(SecurityException.class);
            for (NodeInventoryEntry entry : service.listInventory()) {
                assertThat(entry.getLifecycle()).isEqualTo(NodeLifecycle.REVOKED);
                assertThat(entry.getRevokedAt()).isEqualTo(now.get());
            }
            assertThat(script(db)).doesNotContain(pending.getCode(), paired.getCredential());
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            assertThat(service(db).authenticate(paired.getNodeId(), paired.getCredential())).isFalse();
            assertThatThrownBy(() -> service(db).pair(pending.getNodeId(), pending.getCode())).isInstanceOf(SecurityException.class);
        }
    }

    @Test
    void rejectsInvalidInputsWithoutWritingOrAcceptingCredentials() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            for (String name : new String[] { null, "", "  ", String.join("", java.util.Collections.nCopies(301, "x")) }) {
                assertThatThrownBy(() -> service.createInvitation(name, Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
            }
            for (Duration ttl : new Duration[] { null, Duration.ZERO, Duration.ofSeconds(-1), Duration.ofSeconds(Long.MAX_VALUE) }) {
                assertThatThrownBy(() -> service.createInvitation("node", ttl)).isInstanceOf(IllegalArgumentException.class);
            }
            assertThat(service.authenticate(null, null)).isFalse();
            assertThat(service.authenticate("unknown", null)).isFalse();
            assertThatThrownBy(() -> service.pair(null, null)).isInstanceOf(SecurityException.class);
            assertThat(service.revoke(null)).isFalse();
            assertThat(service.listInventory()).isEmpty();
        }
    }

    @Test
    void failedEnrollmentInsertRollsBackNodeCreation() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            sql(db, "ALTER TABLE node_enrollments ADD CONSTRAINT test_insert_failure CHECK(enrollment_state <> 'PENDING')");
            assertThatThrownBy(() -> service(db).createInvitation("rollback", Duration.ofSeconds(60))).isInstanceOf(SQLException.class);
            try (Connection c = db.openConnection(); PreparedStatement s = c.prepareStatement("SELECT COUNT(*) FROM nodes"); ResultSet r = s.executeQuery()) {
                r.next();
                assertThat(r.getInt(1)).isZero();
            }
        }
    }

    @Test
    void failedPairingUpdateDoesNotConsumeInvitation() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            Invitation invitation = service.createInvitation("rollback pair", Duration.ofSeconds(60));
            sql(db, "ALTER TABLE node_enrollments ADD CONSTRAINT test_pair_failure CHECK(enrollment_state <> 'PAIRED')");
            assertThatThrownBy(() -> service.pair(invitation.getNodeId(), invitation.getCode())).isInstanceOf(SQLException.class);
            sql(db, "ALTER TABLE node_enrollments DROP CONSTRAINT test_pair_failure");
            NodeCredential credential = service.pair(invitation.getNodeId(), invitation.getCode());
            assertThat(service.authenticate(credential.getNodeId(), credential.getCredential())).isTrue();
        }
    }

    @Test
    void pairedWithoutHeartbeatIsNotOnlineAndAuthenticationDoesNotCreateHeartbeat() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            Invitation invitation = service.createInvitation("paired is not online", Duration.ofMinutes(1));
            NodeCredential credential = service.pair(invitation.getNodeId(), invitation.getCode());
            assertThat(service.authenticate(credential.getNodeId(), credential.getCredential())).isTrue();
            NodeInventoryEntry paired = service.listInventory().get(0);
            assertThat(paired.getLifecycle()).isEqualTo(NodeLifecycle.PAIRED);
            assertThat(paired.getLastSeenAt()).isNull();
            assertThat(paired.isOnline(now.get())).isFalse();
            assertThat(service.recordHeartbeat(credential.getNodeId())).isTrue();
            NodeInventoryEntry online = service.listInventory().get(0);
            assertThat(online.getLastSeenAt()).isEqualTo(now.get());
            assertThat(online.isOnline(now.get())).isTrue();
            assertThat(online.isOnline(now.get().plusSeconds(30).minusNanos(1))).isTrue();
            assertThat(online.isOnline(now.get().plusSeconds(30))).isFalse();
            assertThat(online.isOnline(now.get().minusNanos(1))).isFalse();
        }
    }

    @Test
    void heartbeatIsDurableMonotonicAndNotRefreshedByOrdinaryAuthentication() throws Exception {
        NodeCredential credential;
        Instant lastSeen = now.get().plusSeconds(1).plusNanos(7);
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            Invitation invitation = service.createInvitation("durable heartbeat", Duration.ofMinutes(1));
            credential = service.pair(invitation.getNodeId(), invitation.getCode());
            now.set(lastSeen);
            assertThat(service.recordHeartbeat(credential.getNodeId())).isTrue();
            assertThat(service.recordHeartbeat(credential.getNodeId())).isTrue();
            now.set(lastSeen.minusSeconds(1));
            assertThat(service.recordHeartbeat(credential.getNodeId())).isTrue();
            assertThat(service.listInventory().get(0).getLastSeenAt()).isEqualTo(lastSeen);
            now.set(lastSeen.plusSeconds(5));
            assertThat(service.authenticate(credential.getNodeId(), credential.getCredential())).isTrue();
            assertThat(service.listInventory().get(0).getLastSeenAt()).isEqualTo(lastSeen);
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeInventoryEntry entry = service(db).listInventory().get(0);
            assertThat(entry.getLastSeenAt()).isEqualTo(lastSeen);
            assertThat(entry.isOnline(now.get())).isTrue();
            now.set(lastSeen.plusSeconds(30));
            assertThat(service(db).listInventory().get(0).isOnline(now.get())).isFalse();
        }
    }

    @Test
    void unknownPendingAndRevokedNodesCannotRecordHeartbeat() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            NodeRegistrationService service = service(db);
            assertThat(service.recordHeartbeat(null)).isFalse();
            assertThat(service.recordHeartbeat("unknown")).isFalse();
            Invitation invitation = service.createInvitation("pending heartbeat", Duration.ofMinutes(1));
            assertThat(service.recordHeartbeat(invitation.getNodeId())).isFalse();
            assertThat(service.listInventory().get(0).getLastSeenAt()).isNull();
            assertThat(service.listInventory().get(0).isOnline(now.get())).isFalse();
            NodeCredential credential = service.pair(invitation.getNodeId(), invitation.getCode());
            assertThat(service.authenticate(credential.getNodeId(), credential.getCredential())).isTrue();
            assertThat(service.recordHeartbeat(credential.getNodeId())).isTrue();
            Instant lastSeen = now.get();
            assertThat(service.revoke(credential.getNodeId())).isTrue();
            now.set(now.get().plusSeconds(1));
            assertThat(service.recordHeartbeat(credential.getNodeId())).isFalse();
            NodeInventoryEntry revoked = service.listInventory().get(0);
            assertThat(revoked.getLastSeenAt()).isEqualTo(lastSeen);
            assertThat(revoked.isOnline(now.get())).isFalse();
        }
    }

    private NodeRegistrationService service(ToolkitDatabase db) { return new NodeRegistrationService(db, now::get); }

    private static String script(ToolkitDatabase db) throws SQLException {
        StringBuilder result = new StringBuilder();
        try (Connection c = db.openConnection(); PreparedStatement s = c.prepareStatement("SCRIPT"); ResultSet r = s.executeQuery()) {
            while (r.next()) result.append(r.getString(1)).append('\n');
        }
        return result.toString();
    }

    private static void sql(ToolkitDatabase db, String sql) throws SQLException {
        try (Connection c = db.openConnection(); PreparedStatement s = c.prepareStatement(sql)) { s.execute(); }
    }
}
