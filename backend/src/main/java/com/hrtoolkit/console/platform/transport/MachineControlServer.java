package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.RejectedExecutionHandlers;
import javax.net.ssl.SSLEngine;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;

/** Dedicated TLS machine listener. Browser cookies never authorize this channel. */
public final class MachineControlServer implements AutoCloseable {
    private final TlsIdentity identity;
    private final BiPredicate<String, String> authenticate;
    private com.hrtoolkit.console.platform.registration.NodeRegistrationService registration;
    private NodeProbeBroker probes;
    private final String session = UUID.randomUUID().toString();
    private final ConcurrentHashMap<String, AtomicLong> sequences = new ConcurrentHashMap<>();
    private final ObjectMapper json = new ObjectMapper()
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final ChannelGroup channels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private EventLoopGroup boss;
    private EventLoopGroup io;
    private DefaultEventExecutorGroup workers;
    private Channel listener;

    public MachineControlServer(TlsIdentity identity, BiPredicate<String, String> authenticate) {
        this.identity = java.util.Objects.requireNonNull(identity, "identity");
        this.authenticate = java.util.Objects.requireNonNull(authenticate, "authenticate");
    }

    public MachineControlServer(TlsIdentity identity, BiPredicate<String, String> authenticate, NodeProbeBroker probes) {
        this(identity, authenticate);
        this.probes = java.util.Objects.requireNonNull(probes, "probes");
    }

    public MachineControlServer(TlsIdentity identity,
            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration) {
        this(identity, (node, token) -> {
            try { return registration.authenticate(node, token); }
            catch (java.sql.SQLException failure) { throw new IllegalStateException("Node credential store unavailable"); }
        });
        this.registration = java.util.Objects.requireNonNull(registration, "registration");
    }

    public MachineControlServer(TlsIdentity identity,
            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration, NodeProbeBroker probes) {
        this(identity, registration);
        this.probes = java.util.Objects.requireNonNull(probes, "probes");
    }

    public synchronized void start(InetSocketAddress address) throws Exception {
        if (listener != null) throw new IllegalStateException("Machine listener already started");
        final javax.net.ssl.SSLContext tls = identity.serverContext();
        boss = new NioEventLoopGroup(1, new DefaultThreadFactory("machine-accept"));
        io = new NioEventLoopGroup(2, new DefaultThreadFactory("machine-io"));
        workers = new DefaultEventExecutorGroup(4, new DefaultThreadFactory("machine-work"),
                128, RejectedExecutionHandlers.reject());
        try {
            listener = new ServerBootstrap().group(boss, io).channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(32768, 65536))
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override protected void initChannel(SocketChannel channel) {
                            channels.add(channel);
                            SSLEngine engine = tls.createSSLEngine();
                            engine.setUseClientMode(false);
                            engine.setEnabledProtocols(new String[]{"TLSv1.2"});
                            channel.pipeline().addLast(new SslHandler(engine));
                            channel.pipeline().addLast(new ReadTimeoutHandler(10));
                            channel.pipeline().addLast(new HttpServerCodec());
                            channel.pipeline().addLast(new HttpObjectAggregator(65536));
                            channel.pipeline().addLast(workers, new SimpleChannelInboundHandler<FullHttpRequest>() {
                                @Override protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
                                    respond(ctx, request);
                                }
                                @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    ctx.close();
                                }
                            });
                        }
                    }).bind(address).sync().channel();
        } catch (Exception failure) { close(); throw failure; }
    }

    private void respond(ChannelHandlerContext ctx, FullHttpRequest request) {
        int status = 200;
        ObjectNode result = json.createObjectNode();
        try {
            if (!request.decoderResult().isSuccess() || request.method() != HttpMethod.POST) {
                status = 400; result.put("message", "Invalid machine request");
            } else if ("/v1/pair".equals(request.uri()) && registration != null) {
                JsonNode body = json.readTree(request.content().toString(StandardCharsets.UTF_8));
                if (body == null || !body.isObject() || body.size() != 2
                        || !body.path("nodeId").isTextual() || !body.path("code").isTextual()) {
                    status = 400; result.put("message", "Invalid enrollment request");
                } else {
                    com.hrtoolkit.console.platform.registration.NodeCredential credential =
                            registration.pair(body.path("nodeId").asText(), body.path("code").asText());
                    result.put("nodeId", credential.getNodeId());
                    result.put("credential", credential.getCredential());
                }
            } else if (!"/v1/heartbeat".equals(request.uri())
                    && !(probes != null && ("/v1/probe/poll".equals(request.uri()) || "/v1/probe/result".equals(request.uri())))) {
                status = 404; result.put("message", "Unknown machine operation");
            } else {
                String header = request.headers().get(HttpHeaderNames.AUTHORIZATION, "");
                JsonNode body = json.readTree(request.content().toString(StandardCharsets.UTF_8));
                String node = body != null && body.path("nodeId").isTextual() ? body.path("nodeId").asText() : "";
                if (node.isEmpty() || node.length() > 128 || !header.startsWith("Bearer ") || header.length() > 1024
                        || !authenticate.test(node, header.substring(7))) {
                    status = 401; result.put("message", "Node authentication required");
                } else if ("/v1/heartbeat".equals(request.uri())) {
                    if (registration != null && !registration.recordHeartbeat(node))
                        throw new SecurityException("Node revoked before heartbeat renewal");
                    AtomicLong sequence = sequences.computeIfAbsent(node, ignored -> new AtomicLong());
                    result.put("centerSessionId", session);
                    result.put("sequence", sequence.incrementAndGet());
                    result.put("leaseTimeoutSeconds", 30);
                } else if (!session.equals(body.path("centerSessionId").asText())) {
                    status = 409; result.put("message", "Center epoch changed");
                } else if ("/v1/probe/poll".equals(request.uri())) {
                    java.util.Optional<NodeProbeBroker.Request> probe = probes.poll(node);
                    if (!probe.isPresent()) result.putNull("request");
                    else {
                        ObjectNode command = result.putObject("request");
                        command.put("id", probe.get().getId());
                        command.put("operation", probe.get().getOperation());
                        command.set("arguments", probe.get().getArguments());
                        command.put("centerSessionId", session);
                    }
                } else {
                    boolean accepted = probes.complete(node, body.path("requestId").asText(), body.path("result"));
                    status = accepted ? 200 : 409;
                    result.put("accepted", accepted);
                }
            }
        } catch (SecurityException denied) {
            status = 401; result.removeAll(); result.put("message", "Node enrollment or authentication rejected");
        } catch (java.sql.SQLException unavailable) {
            status = 503; result.removeAll(); result.put("message", "Node credential store unavailable");
        } catch (java.io.IOException | IllegalArgumentException invalid) {
            status = 400; result.removeAll(); result.put("message", "Invalid machine request");
        } catch (RuntimeException failure) {
            status = 503; result.removeAll(); result.put("message", "Machine control unavailable");
        }
        byte[] bytes;
        try { bytes = json.writeValueAsBytes(result); }
        catch (java.io.IOException failure) { ctx.close(); return; }
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(status), Unpooled.wrappedBuffer(bytes));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
        response.headers().set(HttpHeaderNames.CONNECTION, "close");
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    public synchronized int port() {
        if (listener == null || !listener.isActive()) throw new IllegalStateException("Machine listener is offline");
        return ((InetSocketAddress) listener.localAddress()).getPort();
    }

    @Override public synchronized void close() {
        if (listener != null) listener.close().awaitUninterruptibly();
        channels.close().awaitUninterruptibly();
        // Drain network lifecycle callbacks before terminating offloaded route handlers.
        if (boss != null) boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
        if (io != null) io.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
        if (workers != null) workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
    }
}
