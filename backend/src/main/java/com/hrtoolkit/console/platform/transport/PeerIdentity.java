package com.hrtoolkit.console.platform.transport;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.function.Supplier;

public final class PeerIdentity {
    private static final String ALIAS = "machine-channel";
    private static final char[] PASSWORD = new char[0];
    private static final SecureRandom RANDOM = new SecureRandom();

    private final KeyStore keys;
    private final byte[] fingerprint;

    private PeerIdentity(KeyStore keys) throws GeneralSecurityException {
        this.keys = keys;
        Certificate entry = keys.getCertificate(ALIAS);
        if (!(entry instanceof X509Certificate) || !keys.isKeyEntry(ALIAS)) {
            throw new GeneralSecurityException("Incomplete machine identity");
        }
        X509Certificate certificate = (X509Certificate) entry;
        certificate.checkValidity();
        fingerprint = PeerTls.fingerprint(certificate);
    }

    public static synchronized PeerIdentity loadOrCreate(Path directory) throws Exception {
        Path root = directory.toAbsolutePath().normalize();
        Files.createDirectories(root);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Machine identity requires a private directory");
        }
        restrict(root, "rwx------");
        Path file = root.resolve("identity.p12");
        KeyStore keys = KeyStore.getInstance("PKCS12");
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Machine identity must be a regular file");
            }
            restrict(file, "rw-------");
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                keys.load(input, PASSWORD);
            }
        } else {
            createIdentity(keys, file);
        }
        return new PeerIdentity(keys);
    }

    private static void createIdentity(KeyStore keys, Path file) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072, RANDOM);
        KeyPair pair = generator.generateKeyPair();
        Instant now = Instant.now();
        X500Name subject = new X500Name("CN=HR Toolkit Machine Channel");
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(
                new JcaX509v3CertificateBuilder(subject, new BigInteger(159, RANDOM).add(BigInteger.ONE),
                        Date.from(now.minus(Duration.ofMinutes(5))), Date.from(now.plus(Duration.ofDays(365 * 5))),
                        subject, pair.getPublic())
                        .build(new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate())));
        keys.load(null, PASSWORD);
        keys.setKeyEntry(ALIAS, pair.getPrivate(), PASSWORD, new Certificate[]{certificate});
        Path temporary = Files.createTempFile(file.getParent(), ".identity-", ".tmp");
        try {
            restrict(temporary, "rw-------");
            try (OutputStream output = Files.newOutputStream(temporary)) {
                keys.store(output, PASSWORD);
            }
            forceAndMove(temporary, file);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public byte[] fingerprint() { return fingerprint.clone(); }

    SSLContext pinnedContext(byte[] peer) throws GeneralSecurityException {
        return PeerTls.context(keys, PASSWORD, peer);
    }

    SSLContext enrollmentContext(Supplier<byte[]> registeredCenter) throws GeneralSecurityException {
        return PeerTls.enrollmentContext(keys, PASSWORD, registeredCenter);
    }

    static void writePrivateFile(Path file, byte[] contents) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), ".binding-", ".tmp");
        try {
            restrict(temporary, "rw-------");
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(contents);
                while (buffer.hasRemaining()) output.write(buffer);
            }
            forceAndMove(temporary, file);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void forceAndMove(Path temporary, Path target) throws IOException {
        try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
            output.force(true);
        }
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void restrict(Path path, String permissions) throws IOException {
        if (Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        }
    }
}
