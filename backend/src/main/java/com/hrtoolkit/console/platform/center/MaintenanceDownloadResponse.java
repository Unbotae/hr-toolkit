package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.platform.transport.BackupDownloadBroker;
import com.hrtoolkit.console.platform.maintenance.CenterSqlObservations.PreparedDownload;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.*;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** A one-request attachment. The machine worker writes at most one pending chunk to the browser. */
final class MaintenanceDownloadResponse extends DefaultFullHttpResponse implements CenterHttpServer.StreamResponse {
    private final BackupDownloadBroker broker;
    private final String taskId;
    private final String fileName;
    private final PreparedDownload previous;
    private final long size;
    private final BooleanSupplier active;
    private final BooleanSupplier authorized;
    private final Runnable retire;

    MaintenanceDownloadResponse(BackupDownloadBroker broker, String taskId, String attemptId, long size, boolean mysql,
                                BooleanSupplier active, BooleanSupplier authorized, Runnable retire) {
        super(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        this.broker = broker;
        this.taskId = taskId;
        this.fileName = "backup-" + attemptId + (mysql ? ".sql" : ".dmp");
        this.previous = null;
        this.size = size;
        this.active = active;
        this.authorized = authorized;
        this.retire = retire;
    }

    MaintenanceDownloadResponse(BackupDownloadBroker broker, PreparedDownload previous, String taskId, Operation operation) {
        super(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        this.broker = broker;
        this.previous = previous;
        this.taskId = taskId;
        this.size = previous.size;
        this.fileName = "previous-" + taskId + (operation == Operation.FRONTEND_PUBLISH ? ".zip"
                : operation == Operation.WAR_PUBLISH ? ".war" : ".jar");
        this.active = previous.active;
        this.authorized = () -> true;
        this.retire = () -> { };
    }

    @Override public void abandon() { retire.run(); }

    @Override public void start(ChannelHandlerContext ctx) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        BrowserBody body = new BrowserBody(ctx, deadline);
        if (previous != null) {
            startPrevious(ctx, body, deadline);
            return;
        }
        BackupDownloadBroker.WaitingDownload waiting;
        try {
            waiting = broker.awaitDispatch(taskId, body, deadline, () -> ctx.channel().isActive() && active.getAsBoolean());
        } catch (IOException unavailable) {
            body.finish(false);
            retire.run();
            return;
        }
        ctx.channel().closeFuture().addListener(ignored -> waiting.close());
        io.netty.util.concurrent.ScheduledFuture<?> timeout =
                ctx.channel().eventLoop().schedule(waiting::close, 90, TimeUnit.SECONDS);
        waiting.completion().whenComplete((success, failure) -> {
            timeout.cancel(false);
            waiting.close();
            ctx.channel().eventLoop().execute(() -> body.finish(Boolean.TRUE.equals(success)));
            if (!Boolean.TRUE.equals(success)) ctx.executor().execute(retire);
        });
    }

    private void startPrevious(ChannelHandlerContext ctx, BrowserBody body, long deadline) {
        BooleanSupplier connected = () -> ctx.channel().isActive() && active.getAsBoolean();
        BackupDownloadBroker.Transfer transfer;
        try {
            transfer = broker.reservePreviousPackage(previous.ticket, previous.node, size, previous.sha256(),
                    body, deadline, connected);
        } catch (IOException unavailable) {
            body.finish(false);
            return;
        }
        ChannelFutureListener onClose = ignored -> transfer.close();
        ctx.channel().closeFuture().addListener(onClose);
        io.netty.util.concurrent.ScheduledFuture<?> timeout =
                ctx.channel().eventLoop().schedule(transfer::close, 90, TimeUnit.SECONDS);
        transfer.completion().whenComplete((success, failure) -> {
            timeout.cancel(false);
            ctx.channel().closeFuture().removeListener(onClose);
            transfer.close();
            ctx.channel().eventLoop().execute(() -> body.finish(Boolean.TRUE.equals(success)));
        });
        try {
            previous.start(connected).whenComplete((accepted, failure) -> {
                if (!Boolean.TRUE.equals(accepted)) transfer.close();
            });
        } catch (RuntimeException unavailable) {
            transfer.close();
        }
    }

    private final class BrowserBody extends OutputStream {
        private final ChannelHandlerContext ctx;
        private final long deadline;
        private boolean started;
        private boolean finished;

        private BrowserBody(ChannelHandlerContext ctx, long deadline) {
            this.ctx = ctx;
            this.deadline = deadline;
        }

        @Override public void write(int value) throws IOException {
            write(new byte[]{(byte) value});
        }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            if (!active.getAsBoolean() || !authorized.getAsBoolean()) throw new IOException("Download authorization ended");
            ChannelFuture write;
            synchronized (this) {
                if (finished || !ctx.channel().isActive()) throw new IOException("Download receiver closed");
                if (!started) {
                    started = true;
                    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                    response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/octet-stream");
                    response.headers().set(HttpHeaderNames.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"");
                    response.headers().set(HttpHeaderNames.CONTENT_LENGTH, size);
                    response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
                    response.headers().set("X-Content-Type-Options", "nosniff");
                    response.headers().set(HttpHeaderNames.CONNECTION, "close");
                    ctx.write(response);
                }
                write = ctx.writeAndFlush(new DefaultHttpContent(Unpooled.copiedBuffer(bytes, offset, length)));
            }
            try {
                long limit = Math.min(TimeUnit.SECONDS.toNanos(5), deadline - System.nanoTime());
                if (limit <= 0 || !write.await(limit, TimeUnit.NANOSECONDS) || !write.isSuccess()) {
                    ctx.close();
                    throw new IOException("Backup download write did not complete");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                ctx.close();
                throw new IOException("Backup download interrupted", interrupted);
            }
        }

        private synchronized void finish(boolean complete) {
            if (finished) return;
            finished = true;
            if (!ctx.channel().isActive()) return;
            if (complete) {
                ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT).addListener(ChannelFutureListener.CLOSE);
            } else if (started) {
                ctx.close();
            } else {
                FullHttpResponse error = previous == null
                        ? CenterRoutes.error(503, "BACKUP_DOWNLOAD_UNAVAILABLE", "备份下载未完成，请重试")
                        : CenterRoutes.error(503, "PACKAGE_DOWNLOAD_UNAVAILABLE", "旧包下载未完成，请重试");
                HttpUtil.setContentLength(error, error.content().readableBytes());
                error.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
                error.headers().set(HttpHeaderNames.CONNECTION, "close");
                ctx.writeAndFlush(error).addListener(ChannelFutureListener.CLOSE);
            }
        }
    }
}
