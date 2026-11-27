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
import java.util.function.Supplier;

public final class PeerTls {
    private static final String PROTOCOL = "TLSv1.2";
    private static final int SHA256_LENGTH = 32;

    private PeerTls() {
    }

    public static SSLContext context(KeyStore identity, char[] keyPassword, byte[] peerFingerprint)
            throws GeneralSecurityException {
        if (peerFingerprint == null || peerFingerprint.length != SHA256_LENGTH) {
            throw new IllegalArgumentException("A SHA-256 fingerprint is required for the peer certificate");
        }
        return createContext(identity, keyPassword, new PinnedTrust(peerFingerprint));
    }

    static SSLContext enrollmentContext(KeyStore identity, char[] keyPassword, Supplier<byte[]> currentCenter)
            throws GeneralSecurityException {
        return createContext(identity, keyPassword, new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                byte[] registered = currentCenter.get();
                if (registered != null) {
                    checkPinned(chain, registered);
                    return;
                }
                if (chain == null || chain.length != 1) {
                    throw new CertificateException("Enrollment requires one machine certificate");
                }
                chain[0].checkValidity();
                try {
                    chain[0].verify(chain[0].getPublicKey());
                } catch (GeneralSecurityException exception) {
                    throw new CertificateException("Invalid machine certificate", exception);
                }
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Node enrollment accepts client identities only");
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        });
    }

    private static SSLContext createContext(KeyStore identity, char[] keyPassword, X509TrustManager trust)
            throws GeneralSecurityException {
        Objects.requireNonNull(identity, "identity");
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(identity, keyPassword);
        SSLContext context = SSLContext.getInstance(PROTOCOL);
        context.init(keys.getKeyManagers(), new TrustManager[]{trust}, null);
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

    private static void checkPinned(X509Certificate[] chain, byte[] expected) throws CertificateException {
        if (chain == null || chain.length == 0 || !MessageDigest.isEqual(expected, fingerprint(chain[0]))) {
            throw new CertificateException("Peer certificate does not match the registered fingerprint");
        }
        chain[0].checkValidity();
    }

    private static final class PinnedTrust implements X509TrustManager {
        private final byte[] expected;

        private PinnedTrust(byte[] expected) {
            this.expected = expected.clone();
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            checkPinned(chain, expected);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            checkPinned(chain, expected);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            // The registered leaf certificate is the trust anchor, so client key selection needs no CA list.
            return new X509Certificate[0];
        }
    }
}
