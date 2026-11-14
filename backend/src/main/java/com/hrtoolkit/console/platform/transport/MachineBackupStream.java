package com.hrtoolkit.console.platform.transport;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.*;
import io.netty.util.ReferenceCountUtil;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Intercepts only backup uploads before the bounded JSON aggregator. */
final class MachineBackupStream extends ChannelInboundHandlerAdapter {
    static final String PATH = "/v1/maintenance/backup-stream";
    private static final int BUFFER_LIMIT = 128 * 1024;
    private static final int PAUSE_AT = 64 * 1024;

    interface Receiver {
        int receive(HttpHeaders headers, InputStream body, BooleanSupplier connected) throws IOException;
    }

    private final Executor executor;
    private final Receiver receiver;
    private Body body;
    private java.util.concurrent.ScheduledFuture<?> timeout;

    MachineBackupStream(Executor executor, Receiver receiver) {
        this.executor = executor;
        this.receiver = receiver;
    }

    @Override public void channelRead(ChannelHandlerContext ctx, Object message) throws Exception {
        if (body == null && (!(message instanceof HttpRequest) || !PATH.equals(((HttpRequest) message).uri()))) {
            ctx.fireChannelRead(message);
            return;
        }
        try {
            if (message instanceof HttpRequest) {
                HttpRequest request = (HttpRequest) message;
                if (body != null || !request.decoderResult().isSuccess() || request.method() != HttpMethod.POST
                        || !request.protocolVersion().equals(HttpVersion.HTTP_1_1)
                        || !request.headers().getAll(HttpHeaderNames.TRANSFER_ENCODING).equals(
                                java.util.Collections.singletonList("chunked"))
                        || request.headers().contains(HttpHeaderNames.CONTENT_LENGTH)
                        || request.headers().contains(HttpHeaderNames.CONTENT_ENCODING)
                        || request.headers().contains(HttpHeaderNames.EXPECT)) {
                    respond(ctx, 400);
                    return;
                }
                body = new Body(ctx);
                HttpHeaders headers = request.headers().copy();
                timeout = ctx.executor().schedule(() -> { ctx.close(); }, 90, TimeUnit.SECONDS);
                try {
                    executor.execute(() -> run(ctx, headers));
                } catch (RejectedExecutionException busy) {
                    body.abort();
                    respond(ctx, 503);
                    return;
                }
            }
            if (message instanceof HttpContent) {
                HttpContent chunk = (HttpContent) message;
                if (!chunk.decoderResult().isSuccess() || !body.offer(chunk)) ctx.close();
            }
        } finally {
            ReferenceCountUtil.release(message);
        }
    }

    private void run(ChannelHandlerContext ctx, HttpHeaders headers) {
        int status;
        try {
            status = receiver.receive(headers, body, ctx.channel()::isActive);
        } catch (IOException failed) {
            status = 409;
        } catch (RuntimeException failed) {
            status = 503;
        } finally {
            body.abort();
        }
        respond(ctx, status);
    }

    private static void respond(ChannelHandlerContext ctx, int status) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status));
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
        response.headers().set(HttpHeaderNames.CONNECTION, "close");
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    @Override public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (timeout != null) timeout.cancel(false);
        if (body != null) body.abort();
        super.channelInactive(ctx);
    }

    @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable failure) { ctx.close(); }

    private static final class Body extends InputStream {
        private final ChannelHandlerContext ctx;
        private final Deque<byte[]> queue = new ArrayDeque<>();
        private int offset;
        private int buffered;
        private boolean ended;
        private boolean aborted;
        private final byte[] single = new byte[1];

        Body(ChannelHandlerContext ctx) { this.ctx = ctx; }

        synchronized boolean offer(HttpContent chunk) {
            int length = chunk.content().readableBytes();
            if (aborted) return true; // A terminal response is already being sent.
            if (ended || length > BUFFER_LIMIT - buffered) return false;
            if (length > 0) {
                byte[] bytes = new byte[length];
                chunk.content().getBytes(chunk.content().readerIndex(), bytes);
                queue.addLast(bytes);
                buffered += length;
                if (buffered >= PAUSE_AT) ctx.channel().config().setAutoRead(false);
            }
            ended = chunk instanceof LastHttpContent;
            notifyAll();
            return true;
        }

        synchronized void abort() {
            aborted = true;
            queue.clear();
            notifyAll();
        }

        @Override public int read() throws IOException {
            return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
        }

        @Override public synchronized int read(byte[] bytes, int start, int length) throws IOException {
            if (start < 0 || length < 0 || start > bytes.length - length) throw new IndexOutOfBoundsException();
            if (length == 0) return 0;
            while (queue.isEmpty() && !ended && !aborted) {
                try {
                    wait();
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Backup upload interrupted", stop);
                }
            }
            if (aborted) throw new IOException("Backup upload closed");
            if (queue.isEmpty()) return -1;
            byte[] current = queue.getFirst();
            int count = Math.min(length, current.length - offset);
            System.arraycopy(current, offset, bytes, start, count);
            offset += count;
            if (offset == current.length) {
                queue.removeFirst();
                offset = 0;
                buffered -= current.length;
                if (!ended && buffered < PAUSE_AT && !ctx.channel().config().isAutoRead()) {
                    ctx.channel().config().setAutoRead(true);
                }
            }
            return count;
        }
    }
}
