package com.hrtoolkit.console.platform.backupbridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackupDownloadFramesTest {
    @Test void relaysBoundedFramesWithAnExplicitSuccessMarker() throws Exception {
        byte[] bytes = new byte[180_123];
        new Random(7).nextBytes(bytes);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        BackupDownloadFrames.Writer writer = new BackupDownloadFrames.Writer(wire, bytes.length, () -> true);
        writer.write(bytes);
        writer.finish();
        assertThatThrownBy(writer::finish).isInstanceOf(IOException.class);
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        BackupDownloadFrames.relay(new ByteArrayInputStream(wire.toByteArray()), result, bytes.length, () -> true);
        assertThat(result.toByteArray()).isEqualTo(bytes);
    }

    @Test void missingSuccessMarkerCannotDeliverTheFinalBytes() throws Exception {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        BackupDownloadFrames.Writer writer = new BackupDownloadFrames.Writer(wire, 65_539, () -> true);
        writer.write(new byte[65_539]);
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        assertThatThrownBy(() -> BackupDownloadFrames.relay(
                new ByteArrayInputStream(wire.toByteArray()), result, 65_539, () -> true)).isInstanceOf(IOException.class);
        assertThat(result.size()).isEqualTo(65_536);
    }

    @Test void rejectsOversizedNegativePrematureAndTruncatedFrames() throws Exception {
        for (int invalid : Arrays.asList(65_537, -1, 0, 9, 4)) {
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            new DataOutputStream(wire).writeInt(invalid);
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            assertThatThrownBy(() -> BackupDownloadFrames.relay(
                    new ByteArrayInputStream(wire.toByteArray()), result, 8, () -> true)).isInstanceOf(IOException.class);
            assertThat(result.size()).isZero();
        }
    }

    @Test void failedProducerAndRevokedConsumerCannotDeliverSuccess() throws Exception {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        BackupDownloadFrames.Writer writer = new BackupDownloadFrames.Writer(wire, 4, () -> true);
        writer.write(new byte[]{1, 2});
        assertThatThrownBy(writer::finish).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> writer.write(new byte[]{3, 4, 5})).isInstanceOf(IOException.class);
        assertThat(wire.size()).isEqualTo(6);
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        assertThatThrownBy(() -> BackupDownloadFrames.relay(
                new ByteArrayInputStream(wire.toByteArray()), result, 4, () -> false)).isInstanceOf(IOException.class);
        assertThat(result.size()).isZero();
    }

    @Test void revocationWhileReadingTheSuccessMarkerWithholdsTheFinalChunk() throws Exception {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        BackupDownloadFrames.Writer writer = new BackupDownloadFrames.Writer(wire, 4, () -> true);
        writer.write(new byte[4]);
        writer.finish();
        ByteArrayInputStream source = new ByteArrayInputStream(wire.toByteArray());
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        assertThatThrownBy(() -> BackupDownloadFrames.relay(source, result, 4, () -> source.available() > 0))
                .isInstanceOf(IOException.class);
        assertThat(result.size()).isZero();
    }
}
