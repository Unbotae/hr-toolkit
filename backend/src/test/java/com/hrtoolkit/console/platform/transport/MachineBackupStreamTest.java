package com.hrtoolkit.console.platform.transport;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class MachineBackupStreamTest {
    @Test void streamsBeyondTheJsonLimitAndKeepsOrdinaryRequestsOnTheOriginalPipeline() throws Exception {
        AtomicReference<byte[]> received = new AtomicReference<>();
        AtomicReference<Runnable> job = new AtomicReference<>();
        EmbeddedChannel channel = new EmbeddedChannel(new MachineBackupStream(job::set, (headers, input, connected) -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int count; (count = input.read(buffer)) >= 0;) out.write(buffer, 0, count);
            received.set(out.toByteArray());
            return 200;
        }));
        try {
            HttpRequest json = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/v1/heartbeat");
            channel.writeInbound(json);
            assertThat((HttpRequest) channel.readInbound()).isSameAs(json);
            HttpRequest stream = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, MachineBackupStream.PATH);
            HttpUtil.setTransferEncodingChunked(stream, true);
            channel.writeInbound(stream);
            assertThat((Object) channel.readInbound()).isNull();
            byte[] data = new byte[8192];
            data[5] = 17;
            for (int i = 0; i < 9; i++) {
                channel.writeInbound(new DefaultHttpContent(io.netty.buffer.Unpooled.wrappedBuffer(data)));
            }
            channel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
            job.get().run();
            channel.runPendingTasks();
            FullHttpResponse response = channel.readOutbound();
            assertThat(response.status().code()).isEqualTo(200);
            response.release();
            assertThat(received.get()).hasSize(73728);
            assertThat(received.get()[8197]).isEqualTo((byte) 17);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test void refusesNonStreamingRequestBeforeInvokingWorker() {
        EmbeddedChannel channel = new EmbeddedChannel(new MachineBackupStream(
                job -> { throw new AssertionError("Unexpected stream worker"); }, (h, i, c) -> 200));
        try {
            HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, MachineBackupStream.PATH);
            request.headers().set(HttpHeaderNames.CONTENT_LENGTH, "1");
            channel.writeInbound(request);
            FullHttpResponse response = channel.readOutbound();
            assertThat(response.status().code()).isEqualTo(400);
            response.release();
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
