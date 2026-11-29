package com.hrtoolkit.console.platform.transport;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.AttributeKey;
import com.hrtoolkit.console.platform.auth.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class NodeEnrollmentServer implements AutoCloseable {
    public static final AttributeKey<Session> OPERATOR = AttributeKey.valueOf("hr-toolkit-node-operator");
    static final String ENROLL_PATH = "/node/v2/enrollment";
    static final String STATUS_PATH = "/node/v2/status";
    private static final Logger LOG = LoggerFactory.getLogger(NodeEnrollmentServer.class);
    private static final String BINDING_FILE = "center.sha256";
    private static final Duration CODE_LIFETIME = Duration.ofMinutes(20);

    private final PeerIdentity identity;
    private final Path bindingFile;
    private final Clock clock;
    private final Instant codeExpiry;
    private final byte[] secret = new byte[NodeEnrollmentCode.SECRET_LENGTH];
    private final Channel channel;
    private final EventLoopGroup listener;
    private final EventLoopGroup connections;
    private volatile byte[] registeredCenter;

    public static NodeEnrollmentServer open(InetSocketAddress address, Path directory, Clock clock) throws Exception {
        return open(address, directory, clock, null);
    }

    public static NodeEnrollmentServer open(InetSocketAddress address, Path directory, Clock clock,
                                            Consumer<ChannelPipeline> workbench) throws Exception {
        PeerIdentity identity = PeerIdentity.loadOrCreate(directory);
        return new NodeEnrollmentServer(address, identity, directory.resolve(BINDING_FILE), clock, workbench);
    }

    private NodeEnrollmentServer(InetSocketAddress address, PeerIdentity identity, Path bindingFile, Clock clock,
                                 Consumer<ChannelPipeline> workbench)
            throws Exception {
        this.identity = identity;
        this.bindingFile = bindingFile;
        this.clock = clock;
        registeredCenter = readBinding(bindingFile);
        codeExpiry = clock.instant().plus(CODE_LIFETIME);
        if (registeredCenter == null) new SecureRandom().nextBytes(secret);
        SSLContext tls = identity.enrollmentContext(() -> registeredCenter);
        listener = new NioEventLoopGroup(1, new DefaultThreadFactory("node-listener", true));
        connections = new NioEventLoopGroup(2, new DefaultThreadFactory("node-connection", true));
        boolean started = false;
        try {
            channel = new ServerBootstrap().group(listener, connections).channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel socket) {
                            SSLEngine engine = tls.createSSLEngine();
                            engine.setUseClientMode(false);
                            engine.setSSLParameters(PeerTls.serverParameters());
                            SslHandler ssl = new SslHandler(engine);
                            ssl.setHandshakeTimeoutMillis(8000L);
                            socket.pipeline().addLast(ssl, new ReadTimeoutHandler(12), new HttpServerCodec(),
                                    new HttpObjectAggregator(NodeRoutePolicy.DATABASE_UPGRADE_CHUNK_BYTES), new ChunkedWriteHandler(),
                                    new Requests(workbench != null));
                            if (workbench != null) workbench.accept(socket.pipeline());
                        }
                    }).bind(address).syncUninterruptibly().channel();
            started = true;
        } finally {
            if (!started) stopGroups();
        }
    }

    public synchronized Optional<String> registrationCode() {
        if (registeredCenter != null || !clock.instant().isBefore(codeExpiry)) return Optional.empty();
        return Optional.of(NodeEnrollmentCode.encode(fingerprint(), secret));
    }

    public byte[] fingerprint() { return identity.fingerprint(); }

    public InetSocketAddress address() { return (InetSocketAddress) channel.localAddress(); }

    public void awaitClose() throws InterruptedException { channel.closeFuture().sync(); }

    public static void resetBinding(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Node identity directory does not exist or is not a regular directory");
        }
        Files.deleteIfExists(directory.resolve(BINDING_FILE));
    }

    private static byte[] readBinding(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.size(file) != NodeEnrollmentCode.FINGERPRINT_LENGTH) {
            throw new IOException("Saved center fingerprint is invalid");
        }
        return Files.readAllBytes(file);
    }

    private synchronized HttpResponseStatus enroll(byte[] caller, byte[] presentedSecret) throws IOException {
        if (registeredCenter != null) {
            return isRegistered(caller) ? HttpResponseStatus.CONFLICT : HttpResponseStatus.FORBIDDEN;
        }
        if (!clock.instant().isBefore(codeExpiry) || !MessageDigest.isEqual(secret, presentedSecret)) {
            return HttpResponseStatus.FORBIDDEN;
        }
        PeerIdentity.writePrivateFile(bindingFile, caller);
        registeredCenter = caller;
        Arrays.fill(secret, (byte) 0);
        return HttpResponseStatus.NO_CONTENT;
    }

    private boolean isRegistered(byte[] caller) {
        byte[] current = registeredCenter;
        return current != null && MessageDigest.isEqual(current, caller);
    }

    @Override
    public void close() {
        channel.close().syncUninterruptibly();
        stopGroups();
    }

    private void stopGroups() {
        listener.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        connections.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }

    private final class Requests extends SimpleChannelInboundHandler<FullHttpRequest> {
        private final boolean workbench;

        private Requests(boolean workbench) { this.workbench = workbench; }

        @Override
        protected void channelRead0(ChannelHandlerContext context, FullHttpRequest request) throws Exception {
            if (context.channel().attr(OPERATOR).get() != null) {
                context.close();
                return;
            }
            HttpResponseStatus status = HttpResponseStatus.NOT_FOUND;
            String path = new QueryStringDecoder(request.uri()).rawPath();
            String method = request.method().name();
            if (request.content().readableBytes() > 64 * 1024 && !NodeRoutePolicy.isDatabaseUpgradeChunk(method, path)) {
                status = HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE;
            } else if (!request.decoderResult().isSuccess()) {
                status = HttpResponseStatus.BAD_REQUEST;
            } else if (ENROLL_PATH.equals(request.uri()) && HttpMethod.POST.equals(request.method())) {
                if (request.content().readableBytes() != NodeEnrollmentCode.SECRET_LENGTH) {
                    status = HttpResponseStatus.BAD_REQUEST;
                } else {
                    byte[] presented = new byte[NodeEnrollmentCode.SECRET_LENGTH];
                    request.content().readBytes(presented);
                    try {
                        status = enroll(principal(context), presented);
                    } catch (IOException failure) {
                        LOG.warn("Could not persist node enrollment", failure);
                        status = HttpResponseStatus.INTERNAL_SERVER_ERROR;
                    } finally {
                        Arrays.fill(presented, (byte) 0);
                    }
                }
            } else if (STATUS_PATH.equals(request.uri()) && HttpMethod.GET.equals(request.method())) {
                status = isRegistered(principal(context)) ? HttpResponseStatus.NO_CONTENT : HttpResponseStatus.FORBIDDEN;
            } else if (workbench && NodeRoutePolicy.allows(method, path)) {
                if (isRegistered(principal(context))) {
                    Session operator = operator(request.headers().get(NodeRoutePolicy.OPERATOR_HEADER),
                            request.headers().get(NodeRoutePolicy.DELEGATED_SESSION_HEADER));
                    if (operator != null && context.channel().attr(OPERATOR).compareAndSet(null, operator)) {
                        HttpUtil.setKeepAlive(request, false);
                        context.pipeline().remove(ReadTimeoutHandler.class);
                        context.fireChannelRead(request.retain());
                        return;
                    }
                }
                status = HttpResponseStatus.FORBIDDEN;
            }
            FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            if (!HttpResponseStatus.NO_CONTENT.equals(status)) response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
            context.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }

        private Session operator(String encoded, String delegatedSession) {
            if (encoded == null || encoded.length() > 768 || delegatedSession == null
                    || !delegatedSession.matches("[A-Za-z0-9_-]{43}")) return null;
            try {
                String username = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
                return username.trim().isEmpty() || username.chars().anyMatch(Character::isISOControl)
                        ? null : Session.nodeOperator(username, delegatedSession);
            } catch (IllegalArgumentException invalid) {
                return null;
            }
        }

        private byte[] principal(ChannelHandlerContext context) throws Exception {
            X509Certificate certificate = (X509Certificate) context.pipeline().get(SslHandler.class)
                    .engine().getSession().getPeerCertificates()[0];
            certificate.checkValidity();
            return PeerTls.fingerprint(certificate);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable failure) {
            context.close();
        }
    }
}
