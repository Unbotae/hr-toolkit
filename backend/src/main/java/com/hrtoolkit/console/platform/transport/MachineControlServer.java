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
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;

/** Dedicated TLS machine listener. Browser cookies never authorize this channel. */
public final class MachineControlServer implements AutoCloseable {
    private static final long LEASE_SECONDS = 30;

    /** Optional trusted machine operation, present only when supplied by a separate runtime. */
    public interface LeasedEndpoint {
        String path();
        JsonNode poll(String nodeId, String centerEpoch, BooleanSupplier leaseCurrent) throws SQLException;
        default boolean requiresPayload() { return false; }
        default boolean permitsRenewal() { return false; }
        default JsonNode poll(String nodeId, String centerEpoch, String leaseId, JsonNode payload, BooleanSupplier leaseCurrent)
                throws SQLException {
            return poll(nodeId, centerEpoch, leaseCurrent);
        }
    }

    public interface LeasedSubmission {
        String path();
        boolean submit(String nodeId, JsonNode payload, BooleanSupplier leaseCurrent) throws SQLException;
    }

    public interface BackupStreamReceiver {
        void receive(String node, String dispatchId, java.io.InputStream body, BooleanSupplier eligible)
                throws java.io.IOException;
    }

    private BackupStreamReceiver backupStreamReceiver;
    private java.util.concurrent.ExecutorService backupStreamWorkers;
    private final TlsIdentity identity;
    private final BiPredicate<String, String> authenticate;
    private com.hrtoolkit.console.platform.registration.NodeRegistrationService registration;
    private NodeProbeBroker probes;
    private final String session = UUID.randomUUID().toString();
    private final ConcurrentHashMap<String, Heartbeat> heartbeats = new ConcurrentHashMap<>();
    private LongSupplier nanoTime = System::nanoTime;
    public static final String OBSERVATION_PATH = "/v1/maintenance/observation";
    private LeasedEndpoint leasedEndpoint;
    private LeasedEndpoint observationEndpoint;
    private LeasedSubmission leasedSubmission;
    private BooleanSupplier enrollmentOpen = () -> true;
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

    public MachineControlServer(TlsIdentity identity,
            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration,
            NodeProbeBroker probes, LeasedEndpoint endpoint) {
        this(identity, registration, endpoint, System::nanoTime);
        this.probes = Objects.requireNonNull(probes, "probes");
    }

    public MachineControlServer(TlsIdentity identity,
            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration,
            NodeProbeBroker probes, LeasedEndpoint endpoint, LeasedSubmission submission,
            BooleanSupplier enrollmentOpen) {
        this(identity, registration, endpoint, submission, System::nanoTime);
        this.probes = Objects.requireNonNull(probes, "probes");
        this.enrollmentOpen = Objects.requireNonNull(enrollmentOpen, "enrollmentOpen");
    }

    MachineControlServer(TlsIdentity identity,
            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration,
            LeasedEndpoint endpoint, LongSupplier nanoTime) {
        this(identity, registration);
        this.leasedEndpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    MachineControlServer(TlsIdentity identity,
            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration,
            LeasedEndpoint endpoint, LeasedSubmission submission, LongSupplier nanoTime) {
        this(identity, registration, endpoint, nanoTime);
        this.leasedSubmission = Objects.requireNonNull(submission, "submission");
        if (endpoint.path().equals(submission.path())) throw new IllegalArgumentException("Duplicate machine path");
    }

    /** Installs the fixed maintenance observation route before the machine listener starts. */
    public synchronized void enableObservationEndpoint(LeasedEndpoint endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        if (listener != null || observationEndpoint != null || leasedEndpoint == null
                || !OBSERVATION_PATH.equals(endpoint.path())
                || OBSERVATION_PATH.equals(leasedEndpoint.path())
                || (leasedSubmission != null && OBSERVATION_PATH.equals(leasedSubmission.path()))) {
            throw new IllegalStateException("Machine observation endpoint cannot be installed");
        }
        observationEndpoint = endpoint;
    }

    public synchronized void enableBackupStream(BackupStreamReceiver receiver) {
        if (listener != null || backupStreamReceiver != null || leasedEndpoint == null || !leasedEndpoint.permitsRenewal()) {
            throw new IllegalStateException("Backup streams require the maintenance lease listener");
        }
        backupStreamReceiver = Objects.requireNonNull(receiver);
    }

    private int receiveBackupStream(HttpHeaders headers, java.io.InputStream body, BooleanSupplier connected)
            throws java.io.IOException {
        String node = oneHeader(headers, "X-HR-Node");
        String epoch = oneHeader(headers, "X-HR-Center-Epoch");
        String lease = oneHeader(headers, "X-HR-Lease");
        String dispatch = oneHeader(headers, "X-HR-Dispatch");
        String authorization = oneHeader(headers, "Authorization");
        if (node == null || !node.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
                || authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 1024
                || !authenticate.test(node, authorization.substring(7))) return 401;
        Heartbeat issued = heartbeats.get(node);
        if (dispatch == null || !dispatch.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) return 400;
        if (!session.equals(epoch) || issued == null || !issued.continuity.toString().equals(lease)
                || !leaseContinues(node, issued)) return 409;
        backupStreamReceiver.receive(node, dispatch, body, () -> connected.getAsBoolean()
                && leaseContinues(node, issued));
        return 200;
    }

    private static String oneHeader(HttpHeaders headers, String name) {
        java.util.List<String> values = headers.getAll(name);
        return values.size() == 1 ? values.get(0) : null;
    }

    public synchronized void start(InetSocketAddress address) throws Exception {
        if (listener != null) throw new IllegalStateException("Machine listener already started");
        final javax.net.ssl.SSLContext tls = identity.serverContext();
        boss = new NioEventLoopGroup(1, new DefaultThreadFactory("machine-accept"));
        io = new NioEventLoopGroup(2, new DefaultThreadFactory("machine-io"));
        workers = new DefaultEventExecutorGroup(4, new DefaultThreadFactory("machine-work"),
                128, RejectedExecutionHandlers.reject());
        if (backupStreamReceiver != null) {
            backupStreamWorkers = new java.util.concurrent.ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>(), new DefaultThreadFactory("machine-backup-stream"));
        }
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
                            if (backupStreamWorkers != null) {
                                // Leave room below the stream buffer cap for TLS records already read in this event.
                                FixedRecvByteBufAllocator receive = new FixedRecvByteBufAllocator(16 * 1024);
                                receive.maxMessagesPerRead(1);
                                channel.config().setRecvByteBufAllocator(receive);
                                channel.pipeline().addLast(new MachineBackupStream(backupStreamWorkers,
                                        MachineControlServer.this::receiveBackupStream));
                            }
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
        LeasedEndpoint poll = leasedEndpoint != null && leasedEndpoint.path().equals(request.uri()) ? leasedEndpoint : null;
        if (observationEndpoint != null && OBSERVATION_PATH.equals(request.uri())) poll = observationEndpoint;
        boolean leasedSubmit = leasedSubmission != null && leasedSubmission.path().equals(request.uri());
        boolean leasedOperation = poll != null || leasedSubmit;
        try {
            if (!request.decoderResult().isSuccess() || request.method() != HttpMethod.POST) {
                status = 400; result.put("message", "Invalid machine request");
            } else if ("/v1/pair".equals(request.uri()) && registration != null && !enrollmentOpen.getAsBoolean()) {
                status = 409; result.put("message", "Machine enrollment is closed");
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
            } else if (!leasedOperation && !"/v1/heartbeat".equals(request.uri())
                    && !(probes != null && ("/v1/probe/poll".equals(request.uri()) || "/v1/probe/result".equals(request.uri())))) {
                status = 404; result.put("message", "Unknown machine operation");
            } else {
                String header = request.headers().get(HttpHeaderNames.AUTHORIZATION, "");
                JsonNode body = json.readTree(request.content().toString(StandardCharsets.UTF_8));
                String node = body != null && body.path("nodeId").isTextual() ? body.path("nodeId").asText() : "";
                if (node.isEmpty() || node.length() > 128 || !header.startsWith("Bearer ") || header.length() > 1024
                        || (leasedOperation && request.headers().getAll(HttpHeaderNames.AUTHORIZATION).size() != 1)
                        || !authenticate.test(node, header.substring(7))) {
                    status = 401; result.put("message", "Node authentication required");
                } else if ("/v1/heartbeat".equals(request.uri())) {
                    if (registration != null && !registration.recordHeartbeat(node))
                        throw new SecurityException("Node revoked before heartbeat renewal");
                    Heartbeat heartbeat = heartbeats.compute(node, (ignored, previous) -> {
                        long now = nanoTime.getAsLong();
                        long next = previous == null ? 1 : Math.addExact(previous.sequence, 1);
                        boolean continuous = previous != null && previous.validAt(now);
                        return new Heartbeat(next, now, continuous ? previous.firstSequence : next,
                                continuous ? previous.continuity : UUID.randomUUID());
                    });
                    result.put("centerSessionId", session);
                    result.put("sequence", heartbeat.sequence);
                    result.put("leaseTimeoutSeconds", LEASE_SECONDS);
                    if (leasedEndpoint != null && leasedEndpoint.permitsRenewal()) {
                        result.put("leaseId", heartbeat.continuity.toString());
                    }
                } else if (leasedOperation) {
                    status = handleLeased(node, body, result, poll, leasedSubmit);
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

    private int handleLeased(String node, JsonNode body, ObjectNode result, LeasedEndpoint poll,
                             boolean submitting) throws SQLException {
        JsonNode sequence = body.path("sequence");
        boolean requiresPayload = submitting || poll.requiresPayload();
        if (body.size() != (requiresPayload ? 4 : 3) || (requiresPayload && !body.path("payload").isObject())
                || !body.path("centerSessionId").isTextual()
                || !sequence.isIntegralNumber() || !sequence.canConvertToLong() || sequence.asLong() < 1) {
            result.put("message", "Invalid lease request");
            return 400;
        }
        Heartbeat issued = heartbeats.get(node);
        boolean permitRenewal = !submitting && poll.permitsRenewal();
        long requestedSequence = sequence.longValue();
        BooleanSupplier eligible = permitRenewal ? () -> leaseContinues(node, issued) : () -> leaseCurrent(node, issued);
        if (!session.equals(body.path("centerSessionId").asText()) || issued == null
                || requestedSequence > issued.sequence
                || requestedSequence < (permitRenewal ? issued.firstSequence : issued.sequence)
                || !eligible.getAsBoolean()) {
            result.put("message", "Node lease is no longer current");
            return 409;
        }
        JsonNode reply = submitting
                ? com.fasterxml.jackson.databind.node.BooleanNode.valueOf(leasedSubmission.submit(node, body.get("payload"), eligible))
                : poll.poll(node, session, issued.continuity.toString(), body.get("payload"), eligible);
        if (!eligible.getAsBoolean()) {
            result.put("message", "Node lease is no longer current");
            return 409;
        }
        result.put("leaseSequence", requestedSequence);
        result.set(submitting ? "acknowledged" : "claim", reply);
        return 200;
    }

    private boolean leaseCurrent(String node, Heartbeat issued) {
        return heartbeats.get(node) == issued && issued.validAt(nanoTime.getAsLong());
    }

    private boolean leaseContinues(String node, Heartbeat issued) {
        Heartbeat current = heartbeats.get(node);
        return current != null && current.continuity == issued.continuity && current.validAt(nanoTime.getAsLong());
    }

    private static final class Heartbeat {
        private final long sequence;
        private final long issuedAt;
        private final long firstSequence;
        private final UUID continuity;

        private Heartbeat(long sequence, long issuedAt, long firstSequence, UUID continuity) {
            this.sequence = sequence;
            this.issuedAt = issuedAt;
            this.firstSequence = firstSequence;
            this.continuity = continuity;
        }

        private boolean validAt(long now) {
            long elapsed = now - issuedAt;
            return elapsed >= 0 && elapsed < TimeUnit.SECONDS.toNanos(LEASE_SECONDS);
        }
    }

    /** Captures the executor lease for a center-originated observation request. */
    public java.util.Optional<ObservationLease> observationLease(String node) {
        Heartbeat issued = heartbeats.get(node);
        if (observationEndpoint == null || issued == null || !leaseContinues(node, issued)) return java.util.Optional.empty();
        return java.util.Optional.of(new ObservationLease(session, issued.continuity.toString(), issued.sequence,
                () -> leaseContinues(node, issued)));
    }

    public static final class ObservationLease {
        public final String epoch;
        public final String id;
        public final long sequence;
        public final BooleanSupplier current;

        private ObservationLease(String epoch, String id, long sequence, BooleanSupplier current) {
            this.epoch = epoch;
            this.id = id;
            this.sequence = sequence;
            this.current = current;
        }
    }

    public synchronized int port() {
        if (listener == null || !listener.isActive()) throw new IllegalStateException("Machine listener is offline");
        return ((InetSocketAddress) listener.localAddress()).getPort();
    }

    @Override public synchronized void close() {
        heartbeats.clear();
        if (listener != null) listener.close().awaitUninterruptibly();
        channels.close().awaitUninterruptibly();
        if (backupStreamWorkers != null) backupStreamWorkers.shutdownNow();
        // Drain network lifecycle callbacks before terminating offloaded route handlers.
        if (boss != null) boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
        if (io != null) io.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
        if (workers != null) workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
    }
}
