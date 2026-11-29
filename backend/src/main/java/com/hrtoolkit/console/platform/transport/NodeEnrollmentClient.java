package com.hrtoolkit.console.platform.transport;

import com.hrtoolkit.console.features.database.backup.RemoteDatabaseBackupPlan;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.io.OutputStream;
import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.Map;

public final class NodeEnrollmentClient implements CenterNodeRegistry.Transport {
    private final PeerIdentity identity;

    public NodeEnrollmentClient(PeerIdentity identity) {
        this.identity = Objects.requireNonNull(identity, "identity");
    }

    @Override
    public int enroll(URI address, String code) throws IOException, GeneralSecurityException {
        NodeEnrollmentCode credentials = NodeEnrollmentCode.parse(code);
        try {
            return exchange(address, NodeEnrollmentServer.ENROLL_PATH, credentials.fingerprint(), credentials.secret());
        } finally {
            Arrays.fill(credentials.secret(), (byte) 0);
        }
    }

    @Override
    public int status(URI address, byte[] fingerprint) throws IOException, GeneralSecurityException {
        return exchange(address, NodeEnrollmentServer.STATUS_PATH, fingerprint, null);
    }

    private int exchange(URI address, String path, byte[] fingerprint, byte[] payload)
            throws IOException, GeneralSecurityException {
        HttpsURLConnection connection = connect(address, path, fingerprint);
        try {
            if (payload != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(payload.length);
                connection.setRequestProperty("Content-Type", "application/octet-stream");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(payload);
                }
            }
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }

    public HttpsURLConnection forward(URI address, byte[] fingerprint, String method, String path,
                                      String query, byte[] body, String operator, Map<String, String> authorization)
            throws IOException, GeneralSecurityException {
        if (!NodeRoutePolicy.allows(method, path)) throw new IllegalArgumentException("节点不支持此操作");
        HttpsURLConnection connection = connect(address, query == null ? path : path + "?" + query, fingerprint);
        boolean prepared = false;
        try {
            connection.setRequestMethod(method);
            connection.setRequestProperty("Connection", "close");
            connection.setRequestProperty(NodeRoutePolicy.OPERATOR_HEADER,
                    Base64.getUrlEncoder().withoutPadding().encodeToString(operator.getBytes(StandardCharsets.UTF_8)));
            authorization.forEach(connection::setRequestProperty);
            if ("POST".equals(method) && "/api/security/unlock".equals(path)) {
                // Leave room for password verification, the worker's readiness deadline and startup cleanup.
                connection.setReadTimeout(65000);
            } else if (NodeRoutePolicy.BACKUP_SCHEDULE.equals(path) || NodeRoutePolicy.BACKUP_AUTOMATIC_HISTORY.equals(path)) {
                connection.setReadTimeout(120_000);
            } else if (NodeRoutePolicy.isScheduledBackupPresence(method, path)) {
                connection.setReadTimeout(1500);
            } else if (NodeRoutePolicy.isScheduledBackupDownload(path)) {
                connection.setReadTimeout(RemoteDatabaseBackupPlan.DOWNLOAD_TIMEOUT + 20_000);
            } else if (NodeRoutePolicy.BACKUP_VERIFY.equals(path)) {
                connection.setReadTimeout(100_000);
            } else if (NodeRoutePolicy.DATABASE_RELATIONS.equals(path) || NodeRoutePolicy.SQL_DEBUG.equals(path)) {
                connection.setReadTimeout(45_000);
            } else if (NodeRoutePolicy.isUpgrade(method, path)) {
                connection.setReadTimeout(NodeRoutePolicy.isPackageUpgrade(method, path) ? 118_000 : 95_000);
            } else if (NodeRoutePolicy.isMaintenance(method, path)) {
                connection.setReadTimeout(25000);
            }
            if (body != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                connection.setRequestProperty("Content-Type", NodeRoutePolicy.isUpgradeChunk(method, path)
                        ? "application/octet-stream" : "application/json; charset=UTF-8");
                try (OutputStream output = connection.getOutputStream()) { output.write(body); }
            }
            prepared = true;
            return connection;
        } finally {
            if (!prepared) connection.disconnect();
        }
    }

    private HttpsURLConnection connect(URI address, String target, byte[] fingerprint)
            throws IOException, GeneralSecurityException {
        validateAddress(address);
        HttpsURLConnection connection = (HttpsURLConnection) address.resolve(target).toURL().openConnection(Proxy.NO_PROXY);
        connection.setSSLSocketFactory(identity.pinnedContext(fingerprint).getSocketFactory());
        connection.setHostnameVerifier((hostname, session) -> matchesFingerprint(session, fingerprint));
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        return connection;
    }

    private static boolean matchesFingerprint(SSLSession session, byte[] fingerprint) {
        try {
            return MessageDigest.isEqual(fingerprint,
                    PeerTls.fingerprint((X509Certificate) session.getPeerCertificates()[0]));
        } catch (SSLPeerUnverifiedException | CertificateEncodingException failure) {
            return false;
        }
    }

    static void validateAddress(URI address) {
        if (!"https".equalsIgnoreCase(address.getScheme()) || address.getHost() == null || address.getPort() < 1
                || address.getPort() > 65535 || address.getRawUserInfo() != null || address.getRawQuery() != null
                || address.getRawFragment() != null || !(address.getRawPath().isEmpty() || "/".equals(address.getRawPath()))) {
            throw new IllegalArgumentException("节点地址必须为 HTTPS 主机和监听端口");
        }
    }
}
