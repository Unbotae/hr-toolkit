package com.hrtoolkit.console.platform.transport;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Objects;

public final class PeerTls {
    private static final String PROTOCOL = "TLSv1.2";
    private static final int SHA256_LENGTH = 32;

    private PeerTls() {
    }

    public static SSLContext context(KeyStore identity, char[] keyPassword, byte[] peerFingerprint)
            throws GeneralSecurityException {
        Objects.requireNonNull(identity, "identity");
        if (peerFingerprint == null || peerFingerprint.length != SHA256_LENGTH) {
            throw new IllegalArgumentException("A SHA-256 fingerprint is required for the peer certificate");
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(identity, keyPassword);
        SSLContext context = SSLContext.getInstance(PROTOCOL);
        context.init(keys.getKeyManagers(), new TrustManager[]{new PinnedTrust(peerFingerprint)}, null);
        return context;
    }

    public static SSLParameters clientParameters() {
        SSLParameters parameters = new SSLParameters();
        parameters.setProtocols(new String[]{PROTOCOL});
        return parameters;
    }

    public static SSLParameters serverParameters() {
        SSLParameters parameters = clientParameters();
        parameters.setNeedClientAuth(true);
        return parameters;
    }

    public static byte[] fingerprint(X509Certificate certificate) throws CertificateEncodingException {
        try {
            return MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Java runtime failed to provide SHA-256", exception);
        }
    }

    private static final class PinnedTrust implements X509TrustManager {
        private final byte[] expected;

        private PinnedTrust(byte[] expected) {
            this.expected = expected.clone();
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            checkPeer(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            checkPeer(chain);
        }

        private void checkPeer(X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0 || !MessageDigest.isEqual(expected, fingerprint(chain[0]))) {
                throw new CertificateException("Peer certificate does not match the registered fingerprint");
            }
            chain[0].checkValidity();
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            // The registered leaf certificate is the trust anchor, so client key selection needs no CA list.
            return new X509Certificate[0];
        }
    }
}
