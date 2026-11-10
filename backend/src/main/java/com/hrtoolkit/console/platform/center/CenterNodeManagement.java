package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeInventoryEntry;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URISyntaxException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Admin node DTO adapter only. Routes must derive actorId from the CURRENT authenticated session,
 * enforce CSRF on mutations and protect invitation/download responses with no-store; never log codes
 * or enrollment contents. No HTTP listener, OS credentials, module initialization or file writes.
 */
public final class CenterNodeManagement {
    private static final Duration INVITATION_TTL = Duration.ofMinutes(10);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AccountService accounts;
    private final NodeRegistrationService registration;
    private final String fingerprint;
    private final Supplier<Instant> now;

    public CenterNodeManagement(AccountService accounts, NodeRegistrationService registration, String machineFingerprint) {
        this(accounts, registration, machineFingerprint, Instant::now);
    }

    public CenterNodeManagement(AccountService accounts, NodeRegistrationService registration,
                                String machineFingerprint, Supplier<Instant> now) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.registration = Objects.requireNonNull(registration, "registration");
        this.now = Objects.requireNonNull(now, "now");
        if (machineFingerprint == null || !machineFingerprint.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("A SHA-256 machine certificate fingerprint is required");
        }
        fingerprint = machineFingerprint.toLowerCase(Locale.ROOT);
    }

    public List<NodeSummary> listNodes(String actorId) throws SQLException {
        requireAdmin(actorId);
        List<NodeInventoryEntry> inventory = registration.listInventory();
        Instant at = Objects.requireNonNull(now.get(), "Clock returned null");
        List<NodeSummary> result = new ArrayList<>();
        for (NodeInventoryEntry entry : inventory) result.add(new NodeSummary(entry, at));
        return Collections.unmodifiableList(result);
    }

    /** Only this explicit response contains the one-use code; TTL is not browser-configurable. */
    public InvitationResponse createInvitation(String actorId, String name) throws SQLException {
        requireAdmin(actorId);
        return new InvitationResponse(registration.createInvitation(name, INVITATION_TTL), fingerprint);
    }

    public boolean revoke(String actorId, String nodeId) throws SQLException {
        requireAdmin(actorId);
        return registration.revoke(nodeId);
    }

    /**
     * Pure download-content generator; JSON is valid YAML accepted by NodeRuntime. Use a fixed
     * attachment name such as node-enrollment.json and no-store. Never persist this content centrally.
     * The supplied invitation is not reissued or verified here; only pairing can consume its code.
     */
    public String enrollmentFile(String actorId, String centerUrl, String nodeId, String code) {
        requireAdmin(actorId);
        String root = httpsRoot(centerUrl);
        if (nodeId == null || !nodeId.matches("[A-Za-z0-9_-]{1,128}")
                || code == null || !code.matches("[A-Za-z0-9_-]{43}")) {
            throw new IllegalArgumentException("Invalid node invitation fields");
        }
        Map<String, String> values = new LinkedHashMap<>();
        values.put("centerUrl", root);
        values.put("centerFingerprint", fingerprint);
        values.put("nodeId", nodeId);
        values.put("pairingCode", code);
        try { return JSON.writeValueAsString(values); }
        catch (JsonProcessingException invalid) {
            // Do not attach serialization failures that could include the secret-bearing input.
            throw new IllegalStateException("Cannot generate node enrollment content");
        }
    }

    private void requireAdmin(String actorId) {
        if (actorId == null || !accounts.canManage(actorId)) {
            throw new SecurityException("Current ready administrator authorization required");
        }
    }

    private static String httpsRoot(String value) {
        try {
            if (value == null || value.length() > 2048 || !value.equals(value.trim())) throw new IllegalArgumentException();
            URI uri = new URI(value);
            String path = uri.getRawPath();
            int port = uri.getPort();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawAuthority() == null || uri.getRawAuthority().endsWith(":")
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (path != null && !path.isEmpty() && !"/".equals(path))
                    || port == 0 || port < -1 || port > 65535) throw new IllegalArgumentException();
            return new URI("https", null, uri.getHost().toLowerCase(Locale.ROOT), port, "/", null, null).toASCIIString();
        } catch (URISyntaxException | IllegalArgumentException invalid) {
            // Invalid URLs may contain user-info secrets. Never echo the input or attach its cause.
            throw new IllegalArgumentException("Center URL must be a root HTTPS machine endpoint without user information");
        }
    }

    public static final class NodeSummary {
        private final String id;
        private final String name;
        private final String lifecycle;
        private final String lastSeenAt;
        private final boolean online;

        private NodeSummary(NodeInventoryEntry entry, Instant at) {
            id = entry.getNodeId();
            name = entry.getName();
            lifecycle = entry.getLifecycle().name();
            lastSeenAt = entry.getLastSeenAt() == null ? null : entry.getLastSeenAt().toString();
            online = entry.isOnline(at);
        }
        public String getId() { return id; }
        public String getName() { return name; }
        public String getLifecycle() { return lifecycle; }
        public String getLastSeenAt() { return lastSeenAt; }
        public boolean isOnline() { return online; }
        /** Registration is not evidence of successful application configuration verification. */
        public String getConfigurationStatus() { return "UNVERIFIED"; }
    }

    public static final class InvitationResponse {
        private final String nodeId;
        private final String code;
        private final String expiresAt;
        private final String fingerprint;

        private InvitationResponse(Invitation invitation, String fingerprint) {
            nodeId = invitation.getNodeId();
            code = invitation.getCode();
            expiresAt = invitation.getExpiresAt().toString();
            this.fingerprint = fingerprint;
        }
        public String getNodeId() { return nodeId; }
        public String getCode() { return code; }
        public String getExpiresAt() { return expiresAt; }
        public String getFingerprint() { return fingerprint; }
        @Override public String toString() { return "NodeInvitation[secret redacted]"; }
    }
}
