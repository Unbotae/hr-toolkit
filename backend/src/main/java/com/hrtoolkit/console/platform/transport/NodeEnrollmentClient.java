package com.hrtoolkit.console.platform.transport;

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
import java.util.Arrays;
import java.util.Objects;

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
        validateAddress(address);
        HttpsURLConnection connection = (HttpsURLConnection) address.resolve(path).toURL().openConnection(Proxy.NO_PROXY);
        connection.setSSLSocketFactory(identity.pinnedContext(fingerprint).getSocketFactory());
        connection.setHostnameVerifier((hostname, session) -> matchesFingerprint(session, fingerprint));
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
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
