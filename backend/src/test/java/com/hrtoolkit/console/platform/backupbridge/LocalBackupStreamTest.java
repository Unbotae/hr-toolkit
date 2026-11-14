package com.hrtoolkit.console.platform.backupbridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@EnabledOnOs(OS.LINUX)
class LocalBackupStreamTest {
    @Test void authenticatesBothEndsAndReadsUntilPeerCloses() throws Exception {
        int uid = uid();
        byte[] request = request();
        try (LocalBackupStream.Receiver receiver = LocalBackupStream.listen(request, uid, deadline(), () -> true);
             LocalBackupStream producer = LocalBackupStream.connect(request, uid, deadline(), () -> true);
             LocalBackupStream consumer = receiver.accept()) {
            producer.output().write(new byte[]{4, 5, 6});
            producer.close();
            assertThat(consumer.input().read()).isEqualTo(4);
            assertThat(consumer.input().read()).isEqualTo(5);
            assertThat(consumer.input().read()).isEqualTo(6);
            assertThat(consumer.input().read()).isEqualTo(-1);
        }
    }

    @Test void bothSidesRejectWrongPeerUid() throws Exception {
        int uid = uid();
        int other = uid == 0 ? 1 : 0;
        byte[] request = request();
        try (LocalBackupStream.Receiver receiver = LocalBackupStream.listen(request, uid, deadline(), () -> true)) {
            assertThatThrownBy(() -> LocalBackupStream.connect(request, other, deadline(), () -> true))
                    .isInstanceOf(IOException.class).hasMessageContaining("identity");
        }
        try (LocalBackupStream.Receiver receiver = LocalBackupStream.listen(request, other, deadline(), () -> true);
             LocalBackupStream producer = LocalBackupStream.connect(request, uid, deadline(), () -> true)) {
            assertThatThrownBy(receiver::accept).isInstanceOf(IOException.class).hasMessageContaining("identity");
        }
    }

    @Test void cancellationAndDeadlinesBoundSocketWaits() throws Exception {
        byte[] request = request();
        int uid = uid();
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            try (LocalBackupStream.Receiver receiver = LocalBackupStream.listen(request, uid,
                    System.nanoTime() + Duration.ofMillis(250).toNanos(), () -> true)) {
                assertThatThrownBy(receiver::accept).isInstanceOf(IOException.class).hasMessageContaining("expired");
            }
            AtomicBoolean eligible = new AtomicBoolean(true);
            try (LocalBackupStream.Receiver receiver = LocalBackupStream.listen(request, uid, deadline(), eligible::get);
                 LocalBackupStream producer = LocalBackupStream.connect(request, uid, deadline(), () -> true);
                 LocalBackupStream consumer = receiver.accept()) {
                eligible.set(false);
                assertThatThrownBy(() -> consumer.input().read()).isInstanceOf(IOException.class)
                        .hasMessageContaining("cancelled");
            }
        });
    }

    @Test void stalledReaderCannotHoldWriterPastDeadline() throws Exception {
        int uid = uid();
        byte[] request = request();
        assertTimeoutPreemptively(Duration.ofSeconds(4), () -> {
            try (LocalBackupStream.Receiver receiver = LocalBackupStream.listen(request, uid, deadline(), () -> true);
                 LocalBackupStream producer = LocalBackupStream.connect(request, uid,
                         System.nanoTime() + Duration.ofMillis(500).toNanos(), () -> true);
                 LocalBackupStream consumer = receiver.accept()) {
                byte[] block = new byte[65536];
                assertThatThrownBy(() -> {
                    for (int n = 0; n < 256; n++) producer.output().write(block);
                }).isInstanceOf(IOException.class).hasMessageContaining("expired");
            }
        });
    }

    private static int uid() throws IOException {
        return (Integer) Files.getAttribute(Paths.get("/proc/self"), "unix:uid");
    }

    private static byte[] request() {
        byte[] digest = new byte[32];
        new Random().nextBytes(digest);
        return digest;
    }

    private static long deadline() {
        return System.nanoTime() + Duration.ofSeconds(10).toNanos();
    }
}
