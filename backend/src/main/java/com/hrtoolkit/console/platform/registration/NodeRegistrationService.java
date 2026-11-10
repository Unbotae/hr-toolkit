package com.hrtoolkit.console.platform.registration;

import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Trusted center service, not an authorization/HTTP boundary. Invitation, inventory and revoke callers
 * must already be administrators. Pairing and bearer credentials MUST use TLS with verified/pinned
 * center identity; never expose these operations over plaintext transport or log secret responses.
 */
public final class NodeRegistrationService {
    private static final Pattern SECRET = Pattern.compile("[A-Za-z0-9_-]{43}");
    private final ToolkitDatabase database;
    private final Supplier<Instant> now;
    private final SecureRandom random = new SecureRandom();

    public NodeRegistrationService(ToolkitDatabase database) { this(database, Instant::now); }
    public NodeRegistrationService(ToolkitDatabase database, Supplier<Instant> now) {
        this.database = Objects.requireNonNull(database, "database");
        this.now = Objects.requireNonNull(now, "now");
    }

    /** Creates a new explicit enrollment. Codes have 256 random bits; no administrator-chosen secret. */
    public Invitation createInvitation(String name, Duration ttl) throws SQLException {
        if (name == null || name.trim().isEmpty() || name.trim().length() > 300) {
            throw new IllegalArgumentException("Node name must contain 1 to 300 characters");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) throw new IllegalArgumentException("Invitation TTL must be positive");
        Instant createdAt = instant();
        Instant expiresAt;
        try { expiresAt = createdAt.plus(ttl); }
        catch (DateTimeException | ArithmeticException invalid) { throw new IllegalArgumentException("Invitation TTL is out of range", invalid); }
        String nodeId = UUID.randomUUID().toString();
        String code = secret();
        return database.transaction(c -> {
            try (PreparedStatement s = c.prepareStatement("INSERT INTO nodes(id, display_name, created_at) VALUES (?, ?, ?)")) {
                s.setString(1, nodeId);
                s.setString(2, name.trim());
                s.setObject(3, utc(createdAt));
                s.executeUpdate();
            }
            try (PreparedStatement s = c.prepareStatement("INSERT INTO node_enrollments(node_id, enrollment_state, invitation_hash, created_at, invitation_expires_at) VALUES (?, ?, ?, ?, ?)")) {
                s.setString(1, nodeId);
                s.setString(2, NodeLifecycle.PENDING.name());
                s.setBytes(3, hash("invitation", nodeId, code));
                s.setObject(4, utc(createdAt));
                s.setObject(5, utc(expiresAt));
                s.executeUpdate();
            }
            return new Invitation(nodeId, code, expiresAt);
        });
    }

    /** One successful transaction only. A committed credential cannot be retrieved/reissued by retry. */
    public NodeCredential pair(String nodeId, String code) throws SQLException {
        if (!validNodeId(nodeId) || !validSecret(code)) throw invalidInvitation();
        return database.transaction(c -> {
            Enrollment enrollment = lock(c, nodeId);
            // Read the clock after obtaining the lock: waiting must not extend an expired invitation.
            if (enrollment == null || enrollment.lifecycle != NodeLifecycle.PENDING
                    || !instant().isBefore(enrollment.expiresAt)
                    || !MessageDigest.isEqual(enrollment.invitationHash, hash("invitation", nodeId, code))) {
                throw invalidInvitation();
            }
            String credential = secret();
            try (PreparedStatement s = c.prepareStatement("UPDATE node_enrollments SET enrollment_state = ?, invitation_hash = NULL, credential_hash = ?, paired_at = ? WHERE node_id = ?")) {
                s.setString(1, NodeLifecycle.PAIRED.name());
                s.setBytes(2, hash("credential", nodeId, credential));
                s.setObject(3, utc(instant()));
                s.setString(4, nodeId);
                s.executeUpdate();
            }
            return new NodeCredential(nodeId, credential);
        });
    }

    /** Checks this request only; deliberately does not record a heartbeat or refresh online status. */
    public boolean authenticate(String nodeId, String token) throws SQLException {
        if (!validNodeId(nodeId) || !validSecret(token)) return false;
        return database.transaction(c -> {
            Enrollment enrollment = lock(c, nodeId);
            return enrollment != null && enrollment.lifecycle == NodeLifecycle.PAIRED
                    && MessageDigest.isEqual(enrollment.credentialHash, hash("credential", nodeId, token));
        });
    }

    /**
     * Trusted heartbeat handler only, AFTER authenticating this request over pinned TLS. The node ID
     * alone is not proof of authentication. Rechecks paired state under lock to serialize revocation.
     * Returns false for unknown/pending/revoked nodes; true may be a no-op for duplicate/older time.
     */
    public boolean recordHeartbeat(String nodeId) throws SQLException {
        if (!validNodeId(nodeId)) return false;
        return database.transaction(c -> {
            Enrollment enrollment = lock(c, nodeId);
            if (enrollment == null || enrollment.lifecycle != NodeLifecycle.PAIRED) return false;
            OffsetDateTime seenAt = utc(instant());
            try (PreparedStatement s = c.prepareStatement("UPDATE node_enrollments SET last_seen_at = ? WHERE node_id = ? AND (last_seen_at IS NULL OR last_seen_at < ?)")) {
                s.setObject(1, seenAt);
                s.setString(2, nodeId);
                s.setObject(3, seenAt);
                s.executeUpdate();
            }
            return true;
        });
    }

    /** True only for a new revocation. Unknown/already revoked returns false; rows are never deleted. */
    public boolean revoke(String nodeId) throws SQLException {
        if (!validNodeId(nodeId)) return false;
        return database.transaction(c -> {
            Enrollment enrollment = lock(c, nodeId);
            if (enrollment == null || enrollment.lifecycle == NodeLifecycle.REVOKED) return false;
            try (PreparedStatement s = c.prepareStatement("UPDATE node_enrollments SET enrollment_state = ?, invitation_hash = NULL, credential_hash = NULL, revoked_at = ? WHERE node_id = ?")) {
                s.setString(1, NodeLifecycle.REVOKED.name());
                s.setObject(2, utc(instant()));
                s.setString(3, nodeId);
                s.executeUpdate();
            }
            return true;
        });
    }

    /** Only explicitly enrolled nodes; contains neither codes, credentials nor their hashes. */
    public List<NodeInventoryEntry> listInventory() throws SQLException {
        return database.transaction(c -> {
            List<NodeInventoryEntry> entries = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement("SELECT e.node_id, n.display_name, e.enrollment_state, e.created_at, e.invitation_expires_at, e.paired_at, e.revoked_at, e.last_seen_at FROM node_enrollments e JOIN nodes n ON n.id = e.node_id ORDER BY e.created_at, e.node_id");
                 ResultSet r = s.executeQuery()) {
                while (r.next()) entries.add(new NodeInventoryEntry(r.getString(1), r.getString(2),
                        NodeLifecycle.valueOf(r.getString(3)), readInstant(r, 4), readInstant(r, 5), readInstant(r, 6), readInstant(r, 7), readInstant(r, 8)));
            }
            return Collections.unmodifiableList(entries);
        });
    }

    private static Enrollment lock(Connection c, String nodeId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT enrollment_state, invitation_hash, invitation_expires_at, credential_hash FROM node_enrollments WHERE node_id = ? FOR UPDATE")) {
            s.setString(1, nodeId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                return new Enrollment(NodeLifecycle.valueOf(r.getString(1)), r.getBytes(2), readInstant(r, 3), r.getBytes(4));
            }
        }
    }

    private Instant instant() { return Objects.requireNonNull(now.get(), "Clock returned null"); }
    private static OffsetDateTime utc(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }
    private static Instant readInstant(ResultSet r, int index) throws SQLException {
        OffsetDateTime value = r.getObject(index, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
    private static boolean validNodeId(String nodeId) { return nodeId != null && !nodeId.isEmpty() && nodeId.length() <= 128; }
    private static boolean validSecret(String value) { return value != null && SECRET.matcher(value).matches(); }
    private static SecurityException invalidInvitation() { return new SecurityException("Invalid or unavailable node invitation"); }

    private String secret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] hash(String domain, String nodeId, String secret) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(("hr-toolkit-node-" + domain + ":v1").getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(nodeId.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            return digest.digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is unavailable", impossible); }
    }

    private static final class Enrollment {
        final NodeLifecycle lifecycle;
        final byte[] invitationHash;
        final Instant expiresAt;
        final byte[] credentialHash;

        Enrollment(NodeLifecycle lifecycle, byte[] invitationHash, Instant expiresAt, byte[] credentialHash) {
            this.lifecycle = lifecycle;
            this.invitationHash = invitationHash;
            this.expiresAt = expiresAt;
            this.credentialHash = credentialHash;
        }
    }
}
