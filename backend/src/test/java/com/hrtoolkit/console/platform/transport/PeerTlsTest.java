package com.hrtoolkit.console.platform.transport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PeerTlsTest {
    private static final char[] TEST_PASSWORD = "test-store".toCharArray();
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final int TIMEOUT_MS = 5000;

    @TempDir
    static Path temporaryDirectory;

    private static KeyStore center;
    private static KeyStore node;

    @BeforeAll
    static void generateTestIdentities() throws Exception {
        center = identity("center");
        node = identity("node");
    }

    @Test
    void registeredPeersExchangeDataOverTls12() throws Exception {
        exchange(PeerTls.context(node, TEST_PASSWORD, fingerprint(center, "center")),
                PeerTls.context(center, TEST_PASSWORD, fingerprint(node, "node")), true);
    }

    @Test
    void nodeRejectsClientWithAnUnregisteredCertificate() throws Exception {
        exchange(PeerTls.context(node, TEST_PASSWORD, fingerprint(node, "node")),
                PeerTls.context(center, TEST_PASSWORD, fingerprint(node, "node")), false);
    }

    @Test
    void centerRejectsNodeAtTheAddressWhenTheCertificateChanges() throws Exception {
        exchange(PeerTls.context(node, TEST_PASSWORD, fingerprint(center, "center")),
                PeerTls.context(center, TEST_PASSWORD, fingerprint(center, "center")), false);
    }

    @Test
    void nodeRejectsAConnectionWithoutAClientCertificate() throws Exception {
        KeyStore empty = KeyStore.getInstance("PKCS12");
        empty.load(null, TEST_PASSWORD);
        exchange(PeerTls.context(node, TEST_PASSWORD, fingerprint(center, "center")),
                PeerTls.context(empty, TEST_PASSWORD, fingerprint(node, "node")), false);
    }

    @Test
    void refusesToCreateContextWithoutAValidPeerFingerprint() {
        assertThrows(IllegalArgumentException.class, () -> PeerTls.context(node, TEST_PASSWORD, new byte[0]));
    }

    private static void exchange(SSLContext nodeContext, SSLContext centerContext, boolean expected) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (SSLServerSocket listener = (SSLServerSocket)
                nodeContext.getServerSocketFactory().createServerSocket(0, 1, LOOPBACK)) {
            listener.setSSLParameters(PeerTls.serverParameters());
            listener.setSoTimeout(TIMEOUT_MS);
            Future<Integer> request = worker.submit(() -> {
                try (SSLSocket socket = (SSLSocket) listener.accept()) {
                    socket.setSoTimeout(TIMEOUT_MS);
                    socket.startHandshake();
                    int data = socket.getInputStream().read();
                    socket.getOutputStream().write(data + 1);
                    socket.getOutputStream().flush();
                    return data;
                }
            });
            if (expected) {
                assertEquals(42, clientExchange(centerContext, listener.getLocalPort()));
                assertEquals(41, request.get(TIMEOUT_MS, TimeUnit.MILLISECONDS).intValue());
            } else {
                assertThrows(SSLException.class, () -> clientExchange(centerContext, listener.getLocalPort()));
                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> request.get(TIMEOUT_MS, TimeUnit.MILLISECONDS));
                assertInstanceOf(SSLException.class, failure.getCause());
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private static int clientExchange(SSLContext context, int port) throws Exception {
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(LOOPBACK, port)) {
            socket.setSSLParameters(PeerTls.clientParameters());
            socket.setSoTimeout(TIMEOUT_MS);
            socket.startHandshake();
            assertEquals("TLSv1.2", socket.getSession().getProtocol());
            socket.getOutputStream().write(41);
            socket.getOutputStream().flush();
            return socket.getInputStream().read();
        }
    }

    private static byte[] fingerprint(KeyStore store, String alias) throws Exception {
        return PeerTls.fingerprint((X509Certificate) store.getCertificate(alias));
    }

    private static KeyStore identity(String name) throws Exception {
        Path storeFile = temporaryDirectory.resolve(name + ".p12");
        Path log = temporaryDirectory.resolve(name + ".log");
        String keytool = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Path javaHome = Paths.get(System.getProperty("java.home"));
        Path tool = javaHome.resolve("bin").resolve(keytool);
        if (!Files.isRegularFile(tool)) {
            tool = javaHome.getParent().resolve("bin").resolve(keytool);
        }
        Process process = new ProcessBuilder(tool.toString(), "-genkeypair", "-alias", name,
                "-dname", "CN=" + name, "-validity", "2", "-keyalg", "RSA", "-keysize", "2048",
                "-storetype", "PKCS12", "-keystore", storeFile.toString(), "-storepass",
                new String(TEST_PASSWORD), "-noprompt").redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "test identity generation timed out");
            assertEquals(0, process.exitValue(), () -> "keytool log: " + log);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        KeyStore result = KeyStore.getInstance("PKCS12");
        try (InputStream stream = Files.newInputStream(storeFile)) {
            result.load(stream, TEST_PASSWORD);
        }
        return result;
    }
}
