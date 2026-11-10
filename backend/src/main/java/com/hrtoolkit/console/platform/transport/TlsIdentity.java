package com.hrtoolkit.console.platform.transport;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import javax.net.ssl.*;
import java.io.*;
import java.math.BigInteger;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.Locale;

/** Pinned machine-channel identity; never an OS login credential or browser TLS bypass. */
public final class TlsIdentity {
    private static final Object CREATION_LOCK = new Object();
    private final KeyStore keys;
    private final X509Certificate certificate;

    private TlsIdentity(KeyStore keys) throws GeneralSecurityException {
        this.keys = keys;
        this.certificate = (X509Certificate) keys.getCertificate("node-channel");
        if (certificate == null || !keys.isKeyEntry("node-channel"))
            throw new KeyStoreException("Machine channel identity is incomplete");
        certificate.checkValidity();
    }

    public static TlsIdentity loadOrCreate(Path directory) throws Exception {
        Path root = directory.toAbsolutePath().normalize();
        synchronized (CREATION_LOCK) {
            Files.createDirectories(root);
            restrict(root, true);
            Path file = root.resolve("identity.p12");
            Path lock = root.resolve("identity.lock");
            if (Files.isSymbolicLink(file) || Files.isSymbolicLink(lock))
                throw new IOException("Identity files must not be symbolic links");
            try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                restrict(lock, false);
                KeyStore store = KeyStore.getInstance("PKCS12");
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    restrict(file, false);
                    try (InputStream input = Files.newInputStream(file)) { store.load(input, new char[0]); }
                } else {
                    store.load(null, new char[0]);
                    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                    generator.initialize(3072);
                    KeyPair pair = generator.generateKeyPair();
                    long now = System.currentTimeMillis();
                    X500Name subject = new X500Name("CN=HR Toolkit Machine Channel");
                    X509Certificate cert = new JcaX509CertificateConverter().getCertificate(
                            new JcaX509v3CertificateBuilder(subject, new BigInteger(159, new SecureRandom()).add(BigInteger.ONE),
                                    new Date(now - 300000L), new Date(now + 5L * 365 * 86400000L), subject, pair.getPublic())
                                    .build(new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate())));
                    cert.verify(pair.getPublic());
                    store.setKeyEntry("node-channel", pair.getPrivate(), new char[0],
                            new java.security.cert.Certificate[]{cert});
                    Path temporary = Files.createTempFile(root, ".identity-", ".tmp");
                    try {
                        restrict(temporary, false);
                        try (OutputStream output = Files.newOutputStream(temporary)) { store.store(output, new char[0]); }
                        try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE)) { output.force(true); }
                        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
                    } finally { Files.deleteIfExists(temporary); }
                }
                return new TlsIdentity(store);
            }
        }
    }

    public String fingerprint() throws GeneralSecurityException { return fingerprint(certificate); }

    public SSLContext serverContext() throws GeneralSecurityException {
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, new char[0]);
        SSLContext context = SSLContext.getInstance("TLSv1.2");
        context.init(factory.getKeyManagers(), null, new SecureRandom());
        return context;
    }

    public static SSLContext pinnedClient(String expectedFingerprint) throws GeneralSecurityException {
        if (expectedFingerprint == null || !expectedFingerprint.matches("[0-9a-fA-F]{64}"))
            throw new IllegalArgumentException("A SHA-256 machine certificate fingerprint is required");
        final String expected = expectedFingerprint.toLowerCase(Locale.ROOT);
        X509TrustManager trust = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Client authentication is not supported by this trust manager");
            }
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing server certificate");
                chain[0].checkValidity();
                try {
                    if (!MessageDigest.isEqual(expected.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                            fingerprint(chain[0]).getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
                        throw new CertificateException("Machine certificate fingerprint mismatch");
                } catch (GeneralSecurityException exception) {
                    throw new CertificateException("Machine certificate verification failed", exception);
                }
            }
        };
        SSLContext context = SSLContext.getInstance("TLSv1.2");
        context.init(null, new TrustManager[]{trust}, new SecureRandom());
        return context;
    }

    private static String fingerprint(X509Certificate cert) throws GeneralSecurityException {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
        StringBuilder value = new StringBuilder(64);
        for (byte item : hash) value.append(String.format(Locale.ROOT, "%02x", item & 255));
        return value.toString();
    }

    private static void restrict(Path path, boolean directory) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView("posix"))
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
    }
}
