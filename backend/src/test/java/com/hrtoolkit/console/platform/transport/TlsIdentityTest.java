package com.hrtoolkit.console.platform.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.*;
import javax.net.ssl.*;
import static org.assertj.core.api.Assertions.*;

class TlsIdentityTest {
    @TempDir Path directory;

    @Test void identitySurvivesRestartAndCorruptionNeverRegeneratesTrust() throws Exception {
        TlsIdentity first = TlsIdentity.loadOrCreate(directory);
        assertThat(TlsIdentity.loadOrCreate(directory).fingerprint()).isEqualTo(first.fingerprint());
        Path file = directory.resolve("identity.p12");
        Files.write(file, new byte[]{1, 2, 3});
        assertThatThrownBy(() -> TlsIdentity.loadOrCreate(directory)).isInstanceOf(Exception.class);
        assertThat(Files.readAllBytes(file)).containsExactly(1, 2, 3);
    }

    @Test void loopbackHandshakeRequiresExactPinnedCertificate() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory);
        assertThat(exchange(identity, identity.fingerprint())).isEqualTo(41);
        assertThatThrownBy(() -> exchange(identity, new String(new char[64]).replace('\0', '0')))
                .isInstanceOf(SSLException.class);
    }

    @Test void rejectsMissingOrMalformedPins() {
        assertThatThrownBy(() -> TlsIdentity.pinnedClient(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TlsIdentity.pinnedClient("anything")).isInstanceOf(IllegalArgumentException.class);
    }

    private int exchange(TlsIdentity identity, String pin) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (SSLServerSocket server = (SSLServerSocket) identity.serverContext().getServerSocketFactory()
                .createServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(3000);
            Future<?> task = executor.submit(() -> {
                try (SSLSocket socket = (SSLSocket) server.accept()) {
                    socket.setSoTimeout(3000);
                    socket.getOutputStream().write(41);
                } catch (Exception ignored) { /* Client rejection is asserted on the caller. */ }
            });
            try (SSLSocket client = (SSLSocket) TlsIdentity.pinnedClient(pin).getSocketFactory()
                    .createSocket(java.net.InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                client.setSoTimeout(3000);
                client.startHandshake();
                int value = client.getInputStream().read();
                task.get(5, TimeUnit.SECONDS);
                return value;
            }
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
