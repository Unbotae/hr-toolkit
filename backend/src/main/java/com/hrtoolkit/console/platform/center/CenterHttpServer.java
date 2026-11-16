package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.platform.accounts.AccountService;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.group.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.*;
import io.netty.util.concurrent.*;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.AttributeKey;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import com.hrtoolkit.console.platform.security.RuntimeEdition;

/** Plain HTTP loopback listener for a trusted reverse proxy. Machine TLS lives elsewhere. */
public final class CenterHttpServer implements AutoCloseable {
    public static final int MAX_JSON_BYTES = 1024 * 1024;
    private static final int UPLOAD_WRITE_BATCH_BYTES = 128 * 1024;
    private static final AttributeKey<AtomicBoolean> FINAL_RESPONSE = AttributeKey.valueOf(CenterHttpServer.class, "final-response");
    private final CenterRoutes routes;
    private final ChannelGroup connections = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private EventLoopGroup acceptors;
    private EventLoopGroup io;
    private DefaultEventExecutorGroup work;
    private Channel listener;
    private boolean closed;

    public CenterHttpServer(AccountService accounts, CenterSessionService sessions,
                            CenterStaticAssets assets, CenterNodeDirectory nodes) {
        this(accounts, sessions, assets, nodes, "");
    }

    public CenterHttpServer(AccountService accounts, CenterSessionService sessions,
                            CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath) {
        this(accounts,sessions,assets,nodes,basePath,RuntimeEdition.REGULAR);
    }

    public CenterHttpServer(AccountService accounts, CenterSessionService sessions,
                            CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath, RuntimeEdition edition) {
        routes = new CenterRoutes(accounts, sessions, assets, nodes, basePath, edition);
    }

    public CenterHttpServer(AccountService accounts, CenterSessionService sessions,
                            CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath,
                            CenterNodeManagement management,
                            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration,
                            CenterHostProbes probes) {
        this(accounts,sessions,assets,nodes,basePath,management,registration,probes,RuntimeEdition.REGULAR);
    }

    public CenterHttpServer(AccountService accounts, CenterSessionService sessions,
                            CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath,
                            CenterNodeManagement management,
                            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration,
                            CenterHostProbes probes, RuntimeEdition edition) {
        this(accounts, sessions, assets, nodes, basePath, management, registration, probes, edition, null);
    }

    public CenterHttpServer(AccountService accounts, CenterSessionService sessions,
                            CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath,
                            CenterNodeManagement management,
                            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration,
                            CenterHostProbes probes, RuntimeEdition edition, CenterRoutes.BrowserExtension browserExtension) {
        routes = new CenterRoutes(accounts, sessions, assets, nodes, basePath, management, registration, probes, edition,
                browserExtension);
    }

    public void awaitClose() throws InterruptedException {
        Channel current;
        synchronized (this) {
            current = listener;
            if (current == null) throw new IllegalStateException("Server not started");
        }
        current.closeFuture().sync();
    }

    public synchronized void start(InetSocketAddress bind) throws InterruptedException {
        if (closed || listener != null) throw new IllegalStateException("Server already started or closed");
        if (bind == null || bind.isUnresolved() || !bind.getAddress().isLoopbackAddress())
            throw new IllegalArgumentException("Center browser HTTP must bind a loopback address");
        acceptors = new NioEventLoopGroup(1, new DefaultThreadFactory("center-http-accept"));
        io = new NioEventLoopGroup(2, new DefaultThreadFactory("center-http-io"));
        work = new DefaultEventExecutorGroup(4, new DefaultThreadFactory("center-http-work"),
                128, RejectedExecutionHandlers.reject());
        try {
            listener = new ServerBootstrap().group(acceptors, io).channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.AUTO_READ, true)
                    .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(32768, 65536))
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override protected void initChannel(SocketChannel ch) {
                            connections.add(ch);
                            ch.attr(FINAL_RESPONSE).set(new AtomicBoolean());
                            ch.pipeline().addLast(new HttpServerCodec());
                            // Connection: close accepts one request, including its whole body. This
                            // must precede aggregation: later Expect/oversize/error headers cannot
                            // claim the response while an earlier asynchronous request is pending.
                            ch.pipeline().addLast("center-first-request", new ChannelInboundHandlerAdapter() {
                                private boolean started;
                                private boolean complete;
                                @Override public void channelRead(ChannelHandlerContext ctx, Object message) {
                                    if (complete || (started && message instanceof HttpRequest)) {
                                        ReferenceCountUtil.release(message); return;
                                    }
                                    if (message instanceof HttpRequest) started = true;
                                    if (message instanceof LastHttpContent) {
                                        complete = true;
                                        ctx.channel().config().setAutoRead(false);
                                    }
                                    ctx.fireChannelRead(message);
                                }
                                @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable failure) {
                                    // A decoder failure from a later pipelined request cannot replace
                                    // the completed first request's pending response.
                                    if (!complete) send(ctx, CenterRoutes.error(failure instanceof TooLongFrameException ? 413 : 400,
                                            "INVALID_REQUEST", "请求格式无效或内容过大"));
                                }
                            });
                            ch.pipeline().addLast("center-stream-request", new ChannelInboundHandlerAdapter() {
                                private EventExecutor worker;
                                private boolean streaming;
                                private int pending;
                                private volatile boolean closed;
                                private CenterRoutes.StreamUpload upload;
                                private ByteArrayOutputStream buffered;
                                private ScheduledFuture<?> idle;
                                private ScheduledFuture<?> deadline;

                                @Override public void channelRead(ChannelHandlerContext ctx, Object message) {
                                    if (message instanceof HttpRequest && routes.streamsRequest((HttpRequest) message)) {
                                        streaming = true;
                                        worker = work.next();
                                        HttpRequest request = (HttpRequest) message;
                                        deadline = ctx.executor().schedule(() -> timeout(ctx), 10, TimeUnit.MINUTES);
                                        armIdle(ctx);
                                        dispatch(ctx, () -> {
                                            if (closed) return;
                                            upload = routes.openUpload(request, () -> !closed && ctx.channel().isActive());
                                            if (HttpUtil.is100ContinueExpected(request)) {
                                                ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                                                        HttpResponseStatus.CONTINUE));
                                            }
                                        }, false);
                                        ReferenceCountUtil.release(message);
                                        return;
                                    }
                                    if (!streaming || !(message instanceof HttpContent)) {
                                        ctx.fireChannelRead(message);
                                        return;
                                    }
                                    HttpContent content = (HttpContent) message;
                                    try {
                                        if (closed) return;
                                        if (!content.decoderResult().isSuccess() || pending >= 64) {
                                            timeout(ctx);
                                            return;
                                        }
                                        byte[] bytes = new byte[content.content().readableBytes()];
                                        content.content().getBytes(content.content().readerIndex(), bytes);
                                        boolean last = content instanceof LastHttpContent;
                                        armIdle(ctx);
                                        // A single read can yield many decoder chunks. Authorize each bounded write,
                                        // rather than sending a database lookup for every fragment of the HTTP body.
                                        if (buffered == null) buffered = new ByteArrayOutputStream();
                                        buffered.write(bytes, 0, bytes.length);
                                        if (!last && buffered.size() < UPLOAD_WRITE_BATCH_BYTES) return;
                                        byte[] batch = buffered.toByteArray();
                                        buffered.reset();
                                        dispatch(ctx, () -> {
                                            if (closed || upload == null) return;
                                            if (batch.length > 0) upload.write(batch);
                                            if (last) {
                                                FullHttpResponse response = upload.finish();
                                                closeUpload();
                                                send(ctx, response);
                                            }
                                        }, last);
                                    } finally {
                                        ReferenceCountUtil.release(content);
                                    }
                                }

                                private void dispatch(ChannelHandlerContext ctx, UploadStep step, boolean last) {
                                    ctx.channel().config().setAutoRead(false);
                                    pending++;
                                    try {
                                        worker.execute(() -> {
                                            try {
                                                step.run();
                                            } catch (CenterRoutes.ApiFailure denied) {
                                                closed = true;
                                                send(ctx, CenterRoutes.error(denied.status, denied.code, denied.getMessage()));
                                            } catch (IllegalArgumentException invalid) {
                                                closed = true;
                                                send(ctx, CenterRoutes.error(413, "INVALID_UPLOAD_SIZE", "上传文件大小无效"));
                                            } catch (java.io.IOException | RuntimeException failure) {
                                                closed = true;
                                                send(ctx, CenterRoutes.error(409, "UPLOAD_INTERRUPTED", "上传未完成，请重新上传"));
                                            } finally {
                                                if (closed) closeUpload();
                                                ctx.executor().execute(() -> {
                                                    if (--pending == 0 && !last && !closed && ctx.channel().isActive()) {
                                                        ctx.channel().config().setAutoRead(true);
                                                    }
                                                });
                                            }
                                        });
                                    } catch (RejectedExecutionException busy) {
                                        pending--;
                                        closed = true;
                                        send(ctx, CenterRoutes.error(503, "UPLOAD_BUSY", "上传通道繁忙，请稍后重试"));
                                    }
                                }

                                private void armIdle(ChannelHandlerContext ctx) {
                                    if (idle != null) idle.cancel(false);
                                    idle = ctx.executor().schedule(() -> timeout(ctx), 20, TimeUnit.SECONDS);
                                }

                                private void timeout(ChannelHandlerContext ctx) {
                                    closed = true;
                                    send(ctx, CenterRoutes.error(408, "UPLOAD_TIMEOUT", "上传已中断，请重新上传"));
                                }

                                private void closeUpload() {
                                    if (upload == null) return;
                                    try { upload.close(); } catch (java.io.IOException ignored) { }
                                    upload = null;
                                }

                                @Override public void channelInactive(ChannelHandlerContext ctx) {
                                    closed = true;
                                    buffered = null;
                                    if (idle != null) idle.cancel(false);
                                    if (deadline != null) deadline.cancel(false);
                                    if (streaming) {
                                        try { worker.execute(this::closeUpload); }
                                        catch (RejectedExecutionException busy) {
                                            if (pending == 0) closeUpload();
                                        }
                                    }
                                    ctx.fireChannelInactive();
                                }
                            });
                            ch.pipeline().addLast(new HttpObjectAggregator(MAX_JSON_BYTES, true) {
                                @Override protected void handleOversizedMessage(ChannelHandlerContext ctx, HttpMessage oversized) {
                                    send(ctx, bodyTooLarge());
                                }
                                @Override protected Object newContinueResponse(HttpMessage message, int limit, ChannelPipeline pipeline) {
                                    Object response = super.newContinueResponse(message, limit, pipeline);
                                    if (response instanceof FullHttpResponse
                                            && ((FullHttpResponse) response).status().code() == 413) {
                                        ReferenceCountUtil.release(response);
                                        if (!claimFinalResponse(pipeline.context(this))) return null;
                                        return prepare(bodyTooLarge());
                                    }
                                    return response;
                                }
                            });
                            // Account lookup, PBKDF2, inventory and asset reads must never run on I/O loops.
                            ch.pipeline().addLast(work, "center-browser-routes", new SimpleChannelInboundHandler<FullHttpRequest>() {
                                @Override protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
                                    try {
                                        if (!request.decoderResult().isSuccess()) {
                                            send(ctx, CenterRoutes.error(400, "INVALID_REQUEST", "HTTP 请求格式无效")); return;
                                        }
                                        routes.handleAsync(request, work).whenComplete((response, failure) -> {
                                            FullHttpResponse ready = failure == null ? response
                                                    : CenterRoutes.error(503, "NODE_SERVICE_UNAVAILABLE", "服务繁忙，请稍后重试");
                                            if (ctx.channel().isActive()) send(ctx, ready);
                                            else discard(ready);
                                        });
                                    } catch (RuntimeException failure) {
                                        send(ctx, CenterRoutes.error(500, "INTERNAL_ERROR", "请求处理失败，请稍后重试"));
                                    }
                                }
                                @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    send(ctx, CenterRoutes.error(cause instanceof TooLongFrameException ? 413 : 400,
                                            "INVALID_REQUEST", "请求格式无效或内容过大"));
                                }
                            });
                        }
                    }).bind(bind).sync().channel();
        } catch (InterruptedException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    @FunctionalInterface private interface UploadStep {
        void run() throws java.io.IOException;
    }

    /** Starts an authenticated streaming response after the route has validated the request. */
    interface StreamResponse {
        void start(ChannelHandlerContext ctx);
        void abandon();
    }

    private static void discard(FullHttpResponse response) {
        try {
            if (response instanceof StreamResponse) ((StreamResponse) response).abandon();
        } finally {
            ReferenceCountUtil.release(response);
        }
    }

    private static void send(ChannelHandlerContext ctx, FullHttpResponse response) {
        if (response instanceof StreamResponse) {
            try {
                if (claimFinalResponse(ctx)) ((StreamResponse) response).start(ctx);
                else ((StreamResponse) response).abandon();
            } finally {
                ReferenceCountUtil.release(response);
            }
            return;
        }
        if (!claimFinalResponse(ctx)) { ReferenceCountUtil.release(response); return; }
        ctx.writeAndFlush(prepare(response)).addListener(ChannelFutureListener.CLOSE);
    }

    private static boolean claimFinalResponse(ChannelHandlerContext ctx) {
        return ctx.channel().attr(FINAL_RESPONSE).get().compareAndSet(false, true);
    }

    private static FullHttpResponse bodyTooLarge() {
        return CenterRoutes.error(413, "BODY_TOO_LARGE", "请求内容不能超过 1 MiB");
    }

    private static FullHttpResponse prepare(FullHttpResponse response) {
        if (!response.headers().contains(HttpHeaderNames.CONTENT_TYPE))
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
        if (!response.headers().contains(HttpHeaderNames.CONTENT_LENGTH))
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes());
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
        response.headers().set("X-Content-Type-Options", "nosniff");
        response.headers().set("X-Frame-Options", "DENY");
        response.headers().set("Referrer-Policy", "same-origin");
        response.headers().set(HttpHeaderNames.CONNECTION, "close");
        return response;
    }

    public synchronized int port() {
        if (listener == null || !listener.isActive()) throw new IllegalStateException("Server not listening");
        return ((InetSocketAddress) listener.localAddress()).getPort();
    }

    @Override public synchronized void close() {
        closed = true;
        if (listener != null) listener.close().awaitUninterruptibly();
        connections.close().awaitUninterruptibly();
        if (work != null) work.shutdownGracefully(0, 5, TimeUnit.SECONDS).awaitUninterruptibly();
        if (io != null) io.shutdownGracefully(0, 5, TimeUnit.SECONDS).awaitUninterruptibly();
        if (acceptors != null) acceptors.shutdownGracefully(0, 5, TimeUnit.SECONDS).awaitUninterruptibly();
    }
}
