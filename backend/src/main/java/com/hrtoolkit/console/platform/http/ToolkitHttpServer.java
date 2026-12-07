package com.hrtoolkit.console.platform.http;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.hrtoolkit.console.features.components.ApplicationComponentsService;
import com.hrtoolkit.console.features.database.upgrade.DatabaseUpgradeService;
import com.hrtoolkit.console.features.database.terminal.DatabaseTerminalService;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.features.database.backup.ScheduledBackupSpool;
import com.hrtoolkit.console.features.files.FileTransferService;
import com.hrtoolkit.console.features.terminal.TerminalService;
import com.hrtoolkit.console.features.host.HostProbe;
import com.hrtoolkit.console.features.host.HostEnvironmentService;
import com.hrtoolkit.console.features.initialization.InitializationPaths;
import com.hrtoolkit.console.features.initialization.InitializationCompletion;
import com.hrtoolkit.console.features.initialization.InitializationProject;
import com.hrtoolkit.console.features.initialization.InitializationService;
import com.hrtoolkit.console.features.initialization.InitializationModuleRequest;
import com.hrtoolkit.console.features.initialization.ConfigurationDriftService;
import com.hrtoolkit.console.features.metrics.MetricRange;
import com.hrtoolkit.console.features.metrics.ResourceMetricsService;
import com.hrtoolkit.console.features.middleware.MiddlewareControlService;
import com.hrtoolkit.console.features.logs.LogCenterService;
import com.hrtoolkit.console.features.logs.LogCleanupRule;
import com.hrtoolkit.console.features.logs.LogCleanupService;
import com.hrtoolkit.console.features.logs.LogSearchRequest;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.packages.PackageUpgradeService;
import com.hrtoolkit.console.features.packages.PackageUpgradeView;
import com.hrtoolkit.console.features.database.relations.DatabaseRelationsQuery;
import com.hrtoolkit.console.features.records.ExecutionRecordFilter;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.platform.usage.UsageJournal;
import com.hrtoolkit.console.platform.usage.UsageRequestTracker;
import com.hrtoolkit.console.features.records.ExecutionStep;
import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.auth.SecondaryUnlockService;
import com.hrtoolkit.console.platform.auth.SecondaryPasswordRecoveryService;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.transport.NodeEnrollmentServer;
import com.hrtoolkit.console.platform.transport.NodeRoutePolicy;
import com.hrtoolkit.console.bootstrap.NodeMaintenance;
import com.hrtoolkit.console.platform.auth.LoginPasswordRecoveryService;
import com.hrtoolkit.console.platform.capability.CapabilityKey;
import com.hrtoolkit.console.platform.capability.CapabilityDecision;
import com.hrtoolkit.console.platform.capability.CapabilityService;
import com.hrtoolkit.console.platform.capability.RiskOperationDeniedException;
import com.hrtoolkit.console.platform.capability.RiskOperationGuard;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.settings.PlatformSettingsService;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class ToolkitHttpServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ToolkitHttpServer.class);
    private final String sessionCookiePrefix;
    private volatile String sessionCookieName;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String host;
    private final int port;
    private final String basePath;
    private UsageJournal usageJournal = UsageJournal.disabled();
    private final ToolkitConfig config;
    private final SessionService sessions;
    private final SecondaryUnlockService unlocks;
    private final SecondaryPasswordRecoveryService recovery;
    private LoginPasswordRecoveryService loginRecovery;
    private final HostProbe hostProbe;
    private final InitializationService initialization;
    private final CapabilityService capabilities;
    private final RiskOperationGuard riskOperations;
    private final ResourceMetricsService metrics;
    private final HostEnvironmentService hostEnvironment;
    private final ApplicationComponentsService components;
    private final NotificationService notifications;
    private final LogCenterService logs;
    private final LogCleanupService logCleanup;
    private final ExecutionRecordService records;
    private final MiddlewareControlService middleware;
    private NodeMaintenance nodeMaintenance;
    private final FileTransferService files;
    private final TerminalService terminal;
    private final DatabaseUpgradeService databaseUpgrade;
    private final DatabaseTerminalService databaseTerminal;
    private final DatabaseBackupService databaseBackup;
    private final PackageUpgradeService packageUpgrade;
    private PlatformSettingsService platformSettings;

    public void nodePlatformSettings(PlatformSettingsService settings) {
        this.platformSettings = settings;
        settings.start();
    }
    private final ConfigurationDriftService configurationDrift;
    private final int httpWorkerThreads;
    private final ThreadPoolExecutor sqlExecutor;
    private final ThreadPoolExecutor debugExecutor=new ThreadPoolExecutor(2,2,0L,TimeUnit.MILLISECONDS,
            new SynchronousQueue<Runnable>(),runnable->{Thread worker=new Thread(runnable,"hr-toolkit-sql-observer");worker.setDaemon(true);return worker;},new ThreadPoolExecutor.AbortPolicy());
    private final AtomicBoolean closing = new AtomicBoolean();
    private final ThreadPoolExecutor relationsExecutor=new ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,
            new SynchronousQueue<Runnable>(),runnable->{Thread worker=new Thread(runnable,"hr-toolkit-relations");worker.setDaemon(true);return worker;},new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor nodeObserverExecutor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
            new SynchronousQueue<Runnable>(), runnable -> {
                Thread worker = new Thread(runnable, "hr-toolkit-node-sql-observer");
                worker.setDaemon(true);
                return worker;
            });
    private final ThreadPoolExecutor nodeUpgradeExecutor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
            new SynchronousQueue<Runnable>(), runnable -> {
                Thread worker = new Thread(runnable, "hr-toolkit-node-database-upgrade");
                worker.setDaemon(true);
                return worker;
            });
    private final ConcurrentMap<String, SqlExecution> sqlExecutions = new ConcurrentHashMap<String, SqlExecution>();
    private final ConcurrentMap<String, BackupDownloadPresence> backupDownloadPresence = new ConcurrentHashMap<>();

    private static final class BackupDownloadPresence {
        private static final long DEADLINE = TimeUnit.SECONDS.toNanos(9);
        private long lastSeen = System.nanoTime();
        private boolean completed;

        synchronized boolean refresh() {
            long now = System.nanoTime();
            if (completed || now - lastSeen >= DEADLINE) return false;
            lastSeen = now;
            return true;
        }

        synchronized boolean finish(boolean expired) {
            if (completed || (System.nanoTime() - lastSeen >= DEADLINE) != expired) return false;
            completed = true;
            return true;
        }
    }
    private final ChannelGroup connections = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE, true);
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel channel;

    public ToolkitHttpServer(String host, int port, String basePath, ToolkitConfig config,
                             SessionService sessions, SecondaryUnlockService unlocks,
                             SecondaryPasswordRecoveryService recovery, HostProbe hostProbe,
                             InitializationService initialization, CapabilityService capabilities,
                             ResourceMetricsService metrics, HostEnvironmentService hostEnvironment,
                             ApplicationComponentsService components, NotificationService notifications,
                             LogCenterService logs, LogCleanupService logCleanup, ExecutionRecordService records,
                             MiddlewareControlService middleware, FileTransferService files, TerminalService terminal,
                             DatabaseUpgradeService databaseUpgrade, DatabaseTerminalService databaseTerminal,
                             DatabaseBackupService databaseBackup, PackageUpgradeService packageUpgrade) {
        this(host, port, basePath, config, sessions, unlocks, recovery, hostProbe, initialization, capabilities,
                metrics, hostEnvironment, components, notifications, logs, logCleanup, records, middleware, files,
                terminal, databaseUpgrade, databaseTerminal, databaseBackup, packageUpgrade, null, null);
    }

    public ToolkitHttpServer(String host, int port, String basePath, ToolkitConfig config,
                             SessionService sessions, SecondaryUnlockService unlocks,
                             SecondaryPasswordRecoveryService recovery, HostProbe hostProbe,
                             InitializationService initialization, CapabilityService capabilities,
                             ResourceMetricsService metrics, HostEnvironmentService hostEnvironment,
                             ApplicationComponentsService components, NotificationService notifications,
                             LogCenterService logs, LogCleanupService logCleanup, ExecutionRecordService records,
                             MiddlewareControlService middleware, FileTransferService files, TerminalService terminal,
                             DatabaseUpgradeService databaseUpgrade, DatabaseTerminalService databaseTerminal,
                             DatabaseBackupService databaseBackup, PackageUpgradeService packageUpgrade,
                             PlatformSettingsService platformSettings, ConfigurationDriftService configurationDrift) {
        this(host, port, basePath, config, sessions, unlocks, recovery, hostProbe, initialization, capabilities,
                metrics, hostEnvironment, components, notifications, logs, logCleanup, records, middleware, files,
                terminal, databaseUpgrade, databaseTerminal, databaseBackup, packageUpgrade,
                platformSettings, configurationDrift, 0, 4);
    }

    ToolkitHttpServer(String host, int port, String basePath, ToolkitConfig config,
                      SessionService sessions, SecondaryUnlockService unlocks,
                      SecondaryPasswordRecoveryService recovery, HostProbe hostProbe,
                      InitializationService initialization, CapabilityService capabilities,
                      ResourceMetricsService metrics, HostEnvironmentService hostEnvironment,
                      ApplicationComponentsService components, NotificationService notifications,
                      LogCenterService logs, LogCleanupService logCleanup, ExecutionRecordService records,
                      MiddlewareControlService middleware, FileTransferService files, TerminalService terminal,
                      DatabaseUpgradeService databaseUpgrade, DatabaseTerminalService databaseTerminal,
                      DatabaseBackupService databaseBackup, PackageUpgradeService packageUpgrade,
                      PlatformSettingsService platformSettings, ConfigurationDriftService configurationDrift,
                      int httpWorkerThreads, int sqlThreads) {
        if (httpWorkerThreads < 0 || sqlThreads < 1) throw new IllegalArgumentException("Invalid HTTP worker counts");
        this.httpWorkerThreads = httpWorkerThreads;
        AtomicInteger workerNumber = new AtomicInteger();
        this.sqlExecutor = new ThreadPoolExecutor(sqlThreads, sqlThreads, 0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<Runnable>(), runnable -> {
                    Thread thread = new Thread(runnable, "hr-toolkit-http-sql-" + workerNumber.incrementAndGet());
                    thread.setDaemon(true); return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.host = host;
        this.port = port;
        this.basePath = basePath == null ? "" : basePath;
        this.config = config;
        String instanceId = config.getInstanceId();
        if (instanceId == null || instanceId.trim().isEmpty()) {
            instanceId = java.util.UUID.randomUUID().toString();
            config.setInstanceId(instanceId);
        }
        this.sessionCookiePrefix = "HR_TOOLKIT_SESSION_"
                + java.util.UUID.fromString(instanceId).toString().replace("-", "");
        this.sessions = sessions;
        this.unlocks = unlocks;
        this.recovery = recovery;
        this.hostProbe = hostProbe;
        this.initialization = initialization;
        this.capabilities = capabilities;
        this.riskOperations = new RiskOperationGuard(unlocks, capabilities);
        this.metrics = metrics;
        this.hostEnvironment = hostEnvironment;
        this.components = components;
        this.notifications = notifications;
        this.logs = logs;
        this.logCleanup = logCleanup;
        this.records = records;
        this.middleware = middleware;
        this.files = files;
        this.terminal = terminal;
        this.databaseUpgrade = databaseUpgrade;
        this.databaseTerminal = databaseTerminal;
        this.databaseBackup = databaseBackup;
        this.packageUpgrade = packageUpgrade;
        this.platformSettings = platformSettings;
        this.configurationDrift = configurationDrift;
    }

    public synchronized int start() throws InterruptedException {
        if (closing.get()) throw new IllegalStateException("HTTP server is closed");
        if (channel != null) {
            return ((InetSocketAddress) channel.localAddress()).getPort();
        }
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup(httpWorkerThreads);
        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_REUSEADDR, true)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel socketChannel) {
                        // Accepted sockets can arrive before the thread waiting on bind() resumes.
                        sessionCookieName = sessionCookiePrefix + "_" + socketChannel.localAddress().getPort();
                        connections.add(socketChannel);
                        socketChannel.pipeline().addLast(new HttpServerCodec());
                        socketChannel.pipeline().addLast(new HttpObjectAggregator(1024 * 1024));
                        socketChannel.pipeline().addLast(new RequestHandler());
                    }
                });
        try {
            ChannelFuture bind = bootstrap.bind(host, port).await();
            if (!bind.isSuccess()) {
                Throwable cause = bind.cause();
                close();
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw new IllegalStateException("HTTP 端口绑定失败: " + host + ":" + port, cause);
            }
            channel = bind.channel();
            int boundPort = ((InetSocketAddress) channel.localAddress()).getPort();
            sessionCookieName = sessionCookiePrefix + "_" + boundPort;
            return boundPort;
        } catch (InterruptedException exception) {
            close();
            Thread.currentThread().interrupt();
            throw exception;
        }
    }

    public static ToolkitHttpServer nodeReadOnly(ToolkitConfig config, HostProbe hostProbe,
            InitializationService initialization, CapabilityService capabilities, ResourceMetricsService metrics,
            HostEnvironmentService hostEnvironment, ApplicationComponentsService components,
            NotificationService notifications, LogCenterService logs, ExecutionRecordService records,
            ConfigurationDriftService configurationDrift, NodeMaintenance nodeMaintenance) {
        ToolkitHttpServer result = new ToolkitHttpServer("127.0.0.1", 0, "", config, null, null, null, hostProbe, initialization,
                capabilities, metrics, hostEnvironment, components, notifications, logs, null, records, null,
                null, null, null, null, null, null, null, configurationDrift);
        result.nodeMaintenance = nodeMaintenance;
        return result;
    }

    public void installNodeRoutes(io.netty.channel.ChannelPipeline pipeline) {
        pipeline.addLast(new RequestHandler());
    }

    public void awaitClose() throws InterruptedException {
        Channel current = channel;
        if (current != null) {
            current.closeFuture().sync();
        }
    }

    @Override
    public synchronized void close() {
        if (!closing.compareAndSet(false, true)) return;
        closeResource("SQL executor admission", sqlExecutor::shutdown);
        closeResource("SQL observer admission", debugExecutor::shutdownNow);
        closeResource("Node observer admission", nodeObserverExecutor::shutdownNow);
        closeResource("Node database upgrade admission", nodeUpgradeExecutor::shutdownNow);
        closeResource("Database relations admission", relationsExecutor::shutdownNow);
        if(databaseRelations!=null)closeResource("Database relations connections",databaseRelations::close);
        if(sqlDebug!=null)closeResource("SQL observer sampling",sqlDebug::close);
        Channel listener = channel; channel = null;
        if (listener != null) closeResource("HTTP listener", () -> listener.close().syncUninterruptibly());
        closeResource("HTTP connections", () -> connections.close().awaitUninterruptibly());
        if (databaseTerminal != null) closeResource("SQL executions", this::closeSqlExecutions);
        if (logCleanup != null) closeResource("log cleanup", logCleanup::close);
        if (middleware != null) closeResource("middleware", middleware::close);
        if (nodeMaintenance != null) closeResource("node maintenance", nodeMaintenance::close);
        if (files != null) closeResource("file transfers", files::close);
        if (terminal != null) closeResource("terminal", terminal::close);
        closeResource("log searches", logs::close);
        if (databaseUpgrade != null) closeResource("database upgrade", databaseUpgrade::close);
        if (databaseBackup != null) closeResource("database backup", databaseBackup::close);
        if (packageUpgrade != null) closeResource("package upgrade", packageUpgrade::close);
        closeResource("metrics", metrics::close);
        if (configurationDrift != null) closeResource("configuration drift", configurationDrift::close);
        if (platformSettings != null) closeResource("platform settings", platformSettings::close);
        EventLoopGroup workers = workerGroup; workerGroup = null;
        if (workers != null) closeResource("HTTP workers",
                () -> workers.shutdownGracefully(0L, 5L, TimeUnit.SECONDS).syncUninterruptibly());
        EventLoopGroup boss = bossGroup; bossGroup = null;
        if (boss != null) closeResource("HTTP acceptor",
                () -> boss.shutdownGracefully(0L, 5L, TimeUnit.SECONDS).syncUninterruptibly());
    }

    private static void closeResource(String name, Runnable close) {
        try { close.run(); }
        catch (Exception exception) { LOG.warn("Failed to close {}", name, exception); }
    }

    private void closeSqlExecutions() {
        // Never close a JDBC connection underneath a worker, or wait forever on a driver ignoring interrupts.
        Thread cleanup = new Thread(() -> {
            try {
                while (!sqlExecutor.isTerminated()) {
                    for (SqlExecution execution : sqlExecutions.values()) {
                        try { databaseTerminal.cancel(execution.sessionId, execution.windowId); }
                        catch (RuntimeException ignored) { /* A worker may not have created its Statement yet. */ }
                    }
                    sqlExecutor.awaitTermination(50L, TimeUnit.MILLISECONDS);
                }
                databaseTerminal.close();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException exception) {
                LOG.warn("Database terminal shutdown failed", exception);
            }
        }, "hr-toolkit-http-sql-close");
        cleanup.setDaemon(true); cleanup.start();
        try { cleanup.join(5000L); }
        catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
        if (cleanup.isAlive()) LOG.warn("Database terminal cleanup is still waiting for an in-flight JDBC operation");
    }

    public void setUsageJournal(UsageJournal journal) { this.usageJournal = journal == null ? UsageJournal.disabled() : journal; }

    private com.hrtoolkit.console.features.database.debug.SqlDebugService sqlDebug;
    private com.hrtoolkit.console.features.database.relations.DatabaseRelationsService databaseRelations;
    public void setDatabaseRelations(com.hrtoolkit.console.features.database.relations.DatabaseRelationsService service) { this.databaseRelations=service; }
    private SecondaryUnlockService.UnlockGrant grantFromCenter(ChannelHandlerContext context, Session session,
                                                              String window, Map<String, String> body) throws IOException {
        if (context.channel().attr(com.hrtoolkit.console.platform.transport.NodeEnrollmentServer.OPERATOR).get() == null
                || !"true".equals(body.get("centerApproved"))) {
            throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请在主控验证二级密码");
        }
        return nodeMaintenance.unlockFromCenter(session, window);
    }

    public void setSqlDebug(com.hrtoolkit.console.features.database.debug.SqlDebugService service) { this.sqlDebug = service;service.setAvailability(()->configurationDrift==null||!configurationDrift.isAffected("DATABASE")); }
    private Map<String,Object> readSqlDebug(Session session,String windowId,String action,String query) {
        Map<String,Object> view;
        try {view=sqlDebug.view(session.getToken()+":"+windowId,action,query);}
        catch(RuntimeException error){if(!"view".equals(action))recordSqlDebugAction(session,action,"FAILED",error.getMessage());throw error;}
        if(!"view".equals(action))recordSqlDebugAction(session,action,Boolean.TRUE.equals(view.get("failed"))?"FAILED":"SUCCEEDED",String.valueOf(view.get("message")));
        return view;
    }
    private void recordSqlDebugAction(Session session,String action,String outcome,String message) {
        com.hrtoolkit.console.features.database.debug.SqlDebugActionHistory.record(records,
                config.getInitialization().getDatabase().getDatabase(), session.getUsername(), action, outcome, message);
    }

    public void setLoginPasswordRecovery(LoginPasswordRecoveryService service) { this.loginRecovery = service; }

    private final class RequestHandler extends SimpleChannelInboundHandler<FullHttpRequest> {
        private final Queue<FullHttpRequest> pending = new ArrayDeque<FullHttpRequest>();
        private boolean sqlInFlight;

        @Override
        public void channelInactive(ChannelHandlerContext context) throws Exception {
            releasePending();
            super.channelInactive(context);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext context) {
            releasePending();
        }

        private void releasePending() {
            FullHttpRequest request;
            while ((request = pending.poll()) != null) ReferenceCountUtil.release(request);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            if (!(cause instanceof java.io.IOException)) {
                LOG.warn("HTTP connection failed", cause);
            }
            context.close();
        }

        @Override
        protected void channelRead0(ChannelHandlerContext context, FullHttpRequest request) {
            if (closing.get()) {
                // A later pipelined request must not send a 503 ahead of an already-running SQL response.
                if (sqlInFlight) context.close();
                else writeJson(context, HttpResponseStatus.SERVICE_UNAVAILABLE,
                        error("SERVER_CLOSING", "工作台正在关闭"), false, null); return;
            }
            if (sqlInFlight) {
                // Only requests already decoded before autoRead=false reach this bounded, event-loop-owned queue.
                if (pending.size() >= 8) { context.close(); return; }
                pending.add(request.retain()); return;
            }
            String path = new QueryStringDecoder(request.uri()).rawPath();
            if (nodeMaintenance != null && NodeRoutePolicy.isMaintenance(request.method().name(), path)
                    && !NodeRoutePolicy.isScheduledBackupPresence(request.method().name(), path)) {
                handleNodeMaintenance(context, request,
                        NodeRoutePolicy.isUpgrade(request.method().name(), path) ? nodeUpgradeExecutor
                                : NodeRoutePolicy.DATABASE_RELATIONS.equals(path) ? relationsExecutor
                                : NodeRoutePolicy.SQL_DEBUG.equals(path) ? nodeObserverExecutor : debugExecutor);
                return;
            }
            handleRequest(context, request);
        }

        private void handleNodeMaintenance(ChannelHandlerContext context, FullHttpRequest request, Executor executor) {
            request.retain();
            try {
                executor.execute(() -> {
                    try {
                        if (!closing.get() && context.channel().isActive()) handleRequest(context, request);
                    } finally {
                        request.release();
                    }
                });
            } catch (RejectedExecutionException busy) {
                request.release();
                writeJson(context, HttpResponseStatus.SERVICE_UNAVAILABLE,
                        error("MAINTENANCE_BUSY", "维护服务繁忙，请稍后重试"), false, null);
            }
        }

        private void handleRequest(ChannelHandlerContext context, FullHttpRequest request) {
            boolean keepAlive = HttpUtil.isKeepAlive(request);
            try (UsageRequestTracker.Binding ignored = trackUsage(context, request)) {
            try {
                route(context, request, keepAlive);
            } catch (SecondaryUnlockService.UnlockDeniedException exception) {
                writeJson(context,
                        exception.isRateLimited() ? HttpResponseStatus.TOO_MANY_REQUESTS : secondaryPasswordRejected(),
                        error(exception.isRateLimited() ? "UNLOCK_RATE_LIMITED" : "INVALID_SECONDARY_PASSWORD",
                                exception.getMessage()), keepAlive, null);
            } catch (SecondaryPasswordRecoveryService.RecoveryDeniedException exception) {
                writeJson(context,
                        exception.isRateLimited() ? HttpResponseStatus.TOO_MANY_REQUESTS : secondaryPasswordRejected(),
                        error(exception.isRateLimited() ? "RECOVERY_RATE_LIMITED" : "INVALID_SECURITY_ANSWER",
                                exception.getMessage()), keepAlive, null);
            } catch (LoginPasswordRecoveryService.RecoveryException exception) {
                writeJson(context, HttpResponseStatus.valueOf(exception.getStatus()),
                        error(exception.getCode(), exception.getMessage()), keepAlive, null);
            } catch (RiskOperationDeniedException exception) {
                writeJson(context, HttpResponseStatus.FORBIDDEN,
                        error(exception.getReasonCode(), exception.getMessage()), keepAlive, null);
            } catch (DatabaseBackupService.TableLookupUnavailable failure) {
                writeJson(context, HttpResponseStatus.SERVICE_UNAVAILABLE,
                        error(DatabaseBackupService.TableLookupUnavailable.CODE, failure.getMessage(), true), keepAlive, null);
            } catch (IllegalArgumentException exception) {
                writeJson(context, HttpResponseStatus.BAD_REQUEST,
                        error("VALIDATION_ERROR", exception.getMessage()), keepAlive, null);
            } catch (Exception exception) {
                writeJson(context, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                        error("INTERNAL_ERROR", "工作台处理请求失败"), keepAlive, null);
            }
            }
        }

        private HttpResponseStatus secondaryPasswordRejected() {
            // The operator is already authenticated. Send an authorization rejection across the node hop.
            return nodeMaintenance == null ? HttpResponseStatus.UNAUTHORIZED : HttpResponseStatus.FORBIDDEN;
        }

        private UsageRequestTracker.Binding trackUsage(ChannelHandlerContext context, FullHttpRequest request) {
            try {
                QueryStringDecoder decoder = new QueryStringDecoder(request.uri());
                String path = decoder.path();
                if (nodeMaintenance != null && HttpMethod.GET.equals(request.method()) && belongsToBasePath(path)
                        && NodeRoutePolicy.SQL_DEBUG.equals(stripBasePath(path))) {
                    return UsageRequestTracker.activate(null);
                }
                if (HttpMethod.GET.equals(request.method()) && belongsToBasePath(path)
                        && "/api/database/relations".equals(stripBasePath(path))) {
                    String query = firstQueryParameter(decoder.parameters(), "query");
                    if (query == null || query.trim().isEmpty()) return UsageRequestTracker.activate(null);
                }
                String actor = currentSession(context, request).map(Session::getUsername).orElse("");
                return UsageRequestTracker.begin(usageJournal, request.method().name(),
                        belongsToBasePath(path) ? stripBasePath(path) : "", actor);
            } catch (IllegalArgumentException ignored) {
                // Routing retains ownership of malformed URI and cookie responses.
                return UsageRequestTracker.activate(null);
            }
        }

        private void executeSql(ChannelHandlerContext context, String sessionId, String windowId,
                                String unlockToken, String sql, int pageSize, boolean keepAlive) {
            SqlExecution execution = new SqlExecution(this, context, sessionId, windowId, unlockToken, sql, pageSize, keepAlive);
            if (sqlExecutions.putIfAbsent(execution.key, execution) != null)
                throw new IllegalArgumentException("当前连接正在执行 SQL");
            sqlInFlight = true;
            context.channel().config().setAutoRead(false);
            try { sqlExecutor.execute(execution); }
            catch (RejectedExecutionException exception) {
                sqlExecutions.remove(execution.key, execution);
                completeSql(context, keepAlive, null, exception);
            }
        }

        private void observeSql(ChannelHandlerContext context,String sessionId,String windowId,String unlockToken,
                                String action,String query,boolean keepAlive) {
            UsageRequestTracker.Scope scope=UsageRequestTracker.current();
            sqlInFlight=true;context.channel().config().setAutoRead(false);
            try {debugExecutor.execute(()->{
                Object result=null;Throwable failure=null;
                try(UsageRequestTracker.Binding ignored=UsageRequestTracker.activate(scope)) {
                    try {
                        if(closing.get())throw new RejectedExecutionException("Server closing");
                        Session session=sessions.find(sessionId).orElse(null);
                        riskOperations.require(session,windowId,unlockToken,CapabilityKey.DB_TERMINAL);
                        result=readSqlDebug(session,windowId,action,query);
                    }catch(Throwable error){failure=error;}
                }
                final Object response=result;final Throwable error=failure;
                try {context.executor().execute(()->{
                    try(UsageRequestTracker.Binding ignored=UsageRequestTracker.activate(scope)) {completeSql(context,keepAlive,response,error);}
                });}catch(RejectedExecutionException ignored){/* Channel has already closed. */}
            });}catch(RejectedExecutionException error){completeSql(context,keepAlive,null,error);}
        }

        private void inspectRelations(ChannelHandlerContext context,String sessionId,String windowId,String unlockToken,
                                      DatabaseRelationsQuery query,boolean keepAlive) {
            UsageRequestTracker.Scope scope=UsageRequestTracker.current();
            java.util.function.BooleanSupplier allowed=()->{
                if(closing.get()||!context.channel().isActive())return false;
                riskOperations.require(sessions.find(sessionId).orElse(null),windowId,unlockToken,CapabilityKey.DB_TERMINAL);
                if(configurationDrift!=null&&configurationDrift.isAffected("DATABASE"))throw new RiskOperationDeniedException("CONFIG_DRIFT_DETECTED","数据库配置已变更，请重新验证");
                return true;
            };
            sqlInFlight=true;context.channel().config().setAutoRead(false);
            try {relationsExecutor.execute(()->{
                Object result=null;Throwable failure=null;
                try {
                    if(closing.get())throw new RejectedExecutionException("Server closing");
                    Session session=sessions.find(sessionId).orElse(null);
                    riskOperations.require(session,windowId,unlockToken,CapabilityKey.DB_TERMINAL);
                    if(configurationDrift!=null&&configurationDrift.isAffected("DATABASE"))throw new RiskOperationDeniedException("CONFIG_DRIFT_DETECTED","数据库配置已变更，请重新验证");
                    result=query.inspect(databaseRelations,allowed);
                }catch(Throwable error){failure=error;}
                final Object response=result;final Throwable error=failure;
                try {context.executor().execute(()->{
                    try(UsageRequestTracker.Binding ignored=UsageRequestTracker.activate(scope)){
                        try {if(error==null&&!allowed.getAsBoolean())throw new IllegalArgumentException("数据库关系查询授权已失效");completeSql(context,keepAlive,response,error);}
                        catch(RuntimeException revoked){completeSql(context,keepAlive,null,revoked);}
                    }
                });}catch(RejectedExecutionException ignored){}
            });}catch(RejectedExecutionException error){completeSql(context,keepAlive,null,error);}
        }

        private void completeSql(ChannelHandlerContext context, boolean keepAlive, Object result, Throwable failure) {
            if (!context.channel().isActive()) { releasePending(); return; }
            if (failure == null) writeJson(context, HttpResponseStatus.OK, result, keepAlive, null);
            else if (failure instanceof RejectedExecutionException)
                writeJson(context, HttpResponseStatus.SERVICE_UNAVAILABLE,
                        error("SQL_EXECUTOR_BUSY", "SQL 执行资源忙，请稍后重试"), keepAlive, null);
            else if (failure instanceof RiskOperationDeniedException) {
                RiskOperationDeniedException denied = (RiskOperationDeniedException) failure;
                writeJson(context, "AUTH_REQUIRED".equals(denied.getReasonCode())
                                ? HttpResponseStatus.UNAUTHORIZED : HttpResponseStatus.FORBIDDEN,
                        error(denied.getReasonCode(), denied.getMessage()), keepAlive, null);
            } else if (failure instanceof IllegalArgumentException)
                writeJson(context, HttpResponseStatus.BAD_REQUEST,
                        error("VALIDATION_ERROR", failure.getMessage()), keepAlive, null);
            else writeJson(context, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                        error("INTERNAL_ERROR", "工作台处理请求失败"), keepAlive, null);
            sqlInFlight = false;
            if (!keepAlive || closing.get()) { releasePending(); return; }
            FullHttpRequest next;
            while (!sqlInFlight && context.channel().isActive() && (next = pending.poll()) != null) {
                boolean nextKeepAlive = HttpUtil.isKeepAlive(next);
                try { handleRequest(context, next); }
                finally { ReferenceCountUtil.release(next); }
                if (!nextKeepAlive) { releasePending(); return; }
            }
            if (!sqlInFlight && context.channel().isActive()) context.channel().config().setAutoRead(true);
        }
    }

    private final class SqlExecution implements Runnable {
        private final UsageRequestTracker.Scope usageScope;
        private final RequestHandler handler;
        private final ChannelHandlerContext context;
        private final String key, sessionId, windowId, unlockToken, sql;
        private final int pageSize;
        private final boolean keepAlive;

        private SqlExecution(RequestHandler handler, ChannelHandlerContext context, String sessionId, String windowId,
                             String unlockToken, String sql, int pageSize, boolean keepAlive) {
            this.handler = handler; this.context = context; this.sessionId = sessionId; this.windowId = windowId;
            this.key = sessionId + ':' + windowId; this.unlockToken = unlockToken; this.sql = sql;
            this.pageSize = pageSize; this.keepAlive = keepAlive;
            this.usageScope = UsageRequestTracker.current();
        }

        @Override public void run() {
            Object result = null; Throwable failure = null;
            try (UsageRequestTracker.Binding ignored = UsageRequestTracker.activate(usageScope)) {
            try {
                if (closing.get()) throw new RejectedExecutionException("Server closing");
                Session session = sessions.find(sessionId).orElse(null);
                riskOperations.require(session, windowId, unlockToken, CapabilityKey.DB_TERMINAL);
                result = databaseTerminal.execute(sessionId, windowId, sql, pageSize, session.getUsername());
            } catch (Throwable exception) { failure = exception; }
            finally { sqlExecutions.remove(key, this); }
            }
            final Object response = result; final Throwable error = failure;
            try { context.executor().execute(() -> {
                try (UsageRequestTracker.Binding ignored = UsageRequestTracker.activate(usageScope)) {
                    handler.completeSql(context, keepAlive, response, error);
                }
            }); }
            catch (RejectedExecutionException ignored) { /* No response ByteBuf exists when the channel executor is gone. */ }
        }
    }

    private Object nodeDriftView(Object drift) throws IOException {
        if (nodeMaintenance == null) return drift;
        com.fasterxml.jackson.databind.node.ObjectNode response=JSON.valueToTree(drift);
        boolean stopped = nodeMaintenance.backupStopPending();
        response.put("backupStopPending",stopped);
        if (stopped && notifications != null) notifications.publishWarningOnce("DB_BACKUP_STOPPED","自动备份","数据库绑定已变化，旧自动备份计划已停止。请重新验证并启用计划，或确认保持停用。");
        return response;
    }

    private void route(ChannelHandlerContext context, FullHttpRequest request, boolean keepAlive) throws Exception {
        QueryStringDecoder decoder = new QueryStringDecoder(request.uri());
        String rawPath = decoder.path();
        if (!belongsToBasePath(rawPath)) {
            writeJson(context, HttpResponseStatus.NOT_FOUND, error("NOT_FOUND", "请求地址不存在"), keepAlive, null);
            return;
        }
        String path = stripBasePath(rawPath);
        String initPath = path.startsWith("/api/settings/initialization")
                ? "/api/init" + path.substring("/api/settings/initialization".length()) : path;
        if (path.startsWith("/api/init/") && !HttpMethod.GET.equals(request.method())
                && "READY".equals(config.getInitializationState())) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) return;
            writeJson(context, HttpResponseStatus.FORBIDDEN,
                    error("INITIALIZATION_ALREADY_COMPLETED", "初始化已完成，请通过设置重新验证"), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/terminal/ws".equals(path)) {
            String ticket = requiredQueryParameter(decoder.parameters(), "ticket", "终端票据不能为空");
            int columns = (int) parseLong(firstQueryParameter(decoder.parameters(), "columns"), 120L, "终端列数无效");
            int rows = (int) parseLong(firstQueryParameter(decoder.parameters(), "rows"), 32L, "终端行数无效");
            openTerminalWebSocket(context, request, ticket, columns, rows);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/health".equals(path)) {
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("status", "UP");
            body.put("version", "2.0.0");
            writeJson(context, HttpResponseStatus.OK, body, keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/readiness".equals(path)) {
            writeJson(context, HttpResponseStatus.OK, Collections.<String, Object>singletonMap("status", "READY"), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/bootstrap".equals(path)) {
            Optional<Session> session = currentSession(context, request);
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("authenticated", session.isPresent());
            body.put("initializationState", config.getInitializationState());
            if (session.isPresent()) {
                body.put("username", session.get().getUsername());
                body.put("csrfToken", session.get().getCsrfToken());
            }
            writeJson(context, HttpResponseStatus.OK, body, keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/capabilities".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) {
                return;
            }
            writeJson(context, HttpResponseStatus.OK, capabilities.snapshot(), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/settings/platform".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            if (platformSettings == null) throw new IllegalArgumentException("平台设置服务未启用");
            writeJson(context, HttpResponseStatus.OK, platformSettings.view(), keepAlive, null); return;
        }
        if (HttpMethod.PUT.equals(request.method()) && "/api/settings/thresholds".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE);
            if (!session.isPresent()) return;
            if (platformSettings == null) throw new IllegalArgumentException("平台设置服务未启用");
            Map<String, Object> body = readObjectBody(request);
            PlatformSettingsService.ThresholdInput input = new PlatformSettingsService.ThresholdInput();
            input.cpuReminder = requiredDouble(body, "cpuReminder", "CPU 提醒阈值无效");
            input.cpuWarning = requiredDouble(body, "cpuWarning", "CPU 警告阈值无效");
            input.memoryReminder = requiredDouble(body, "memoryReminder", "内存提醒阈值无效");
            input.memoryWarning = requiredDouble(body, "memoryWarning", "内存警告阈值无效");
            input.diskReminder = requiredDouble(body, "diskReminder", "磁盘提醒阈值无效");
            input.diskWarning = requiredDouble(body, "diskWarning", "磁盘警告阈值无效");
            writeJson(context, HttpResponseStatus.OK,
                    platformSettings.saveThresholds(input, session.get().getUsername()), keepAlive, null); return;
        }
        if (HttpMethod.PUT.equals(request.method()) && "/api/settings/retention".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE);
            if (!session.isPresent()) return;
            if (platformSettings == null) throw new IllegalArgumentException("平台设置服务未启用");
            Map<String, Object> body = readObjectBody(request);
            PlatformSettingsService.RetentionInput input = new PlatformSettingsService.RetentionInput();
            input.executionRecordDays = requiredInt(body, "executionRecordDays", "执行记录保留天数无效");
            input.notificationDays = requiredInt(body, "notificationDays", "提醒记录保留天数无效");
            writeJson(context, HttpResponseStatus.OK,
                    platformSettings.saveRetention(input, session.get().getUsername()), keepAlive, null); return;
        }
        if (nodeMaintenance != null && HttpMethod.GET.equals(request.method()) && "/api/database/identity".equals(path)) {
            if (!requireSession(context,request,keepAlive).isPresent()) return;
            boolean matched = configurationDrift != null && configurationDrift.checkNow().getComponents().stream()
                    .anyMatch(c -> "DATABASE".equals(c.getKey()) && "MATCHED".equals(c.getStatus()));
            writeJson(context,HttpResponseStatus.OK,nodeMaintenance.databaseIdentity(matched),keepAlive,null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/settings/configuration".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            if (configurationDrift == null) throw new IllegalArgumentException("配置检查服务未启用");
            writeJson(context, HttpResponseStatus.OK, nodeDriftView(configurationDrift.view()), keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/settings/configuration/check".equals(path)) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) return;
            if (configurationDrift == null) throw new IllegalArgumentException("配置检查服务未启用");
            writeJson(context, HttpResponseStatus.OK, nodeDriftView(configurationDrift.checkNow()), keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/settings/configuration/revalidate".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE);
            if (!session.isPresent()) return;
            if (configurationDrift == null) throw new IllegalArgumentException("配置检查服务未启用");
            java.time.Instant startedAt = java.time.Instant.now();
            com.fasterxml.jackson.databind.JsonNode choice = request.content().isReadable()
                    ? JSON.readTree(request.content().toString(StandardCharsets.UTF_8)) : null;
            Object result = configurationDrift.revalidate(choice == null ? null : choice.path("component").asText(null));
            records.record(new ExecutionRecordInput("PLATFORM", "核心配置", "重新验证", "application.yml",
                    session.get().getUsername(), "SUCCEEDED", "核心配置重新验证完成", null,
                    Collections.<String, String>emptyMap(), Collections.<String, String>emptyMap(),
                    Collections.<ExecutionStep>emptyList(), "configuration revalidated",
                    Collections.<String>emptyList(), Collections.<com.hrtoolkit.console.features.records.ExecutionArtifact>emptyList(),
                    startedAt, java.time.Instant.now()));
            writeJson(context, HttpResponseStatus.OK, nodeDriftView(result), keepAlive, null); return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/metrics".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) {
                return;
            }
            String requestedRange = firstQueryParameter(decoder.parameters(), "range");
            MetricRange range = MetricRange.parse(requestedRange == null ? "10m" : requestedRange);
            writeJson(context, HttpResponseStatus.OK, metrics.view(range), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/metrics/refresh".equals(path)) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) {
                return;
            }
            metrics.refresh();
            writeJson(context, HttpResponseStatus.OK, metrics.view(MetricRange.TEN_MINUTES), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/host/environment".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) {
                return;
            }
            writeJson(context, HttpResponseStatus.OK, hostEnvironment.collect(), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/host/environment/refresh".equals(path)) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) {
                return;
            }
            writeJson(context, HttpResponseStatus.OK, hostEnvironment.collect(), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/components".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) {
                return;
            }
            writeJson(context, HttpResponseStatus.OK, components.collect(), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/components/refresh".equals(path)) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) {
                return;
            }
            writeJson(context, HttpResponseStatus.OK, components.collect(), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/middleware".equals(path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) return;
            Object view = nodeMaintenance == null ? middleware.view() : nodeMaintenance.middlewareStatus(session.get(),
                    request.headers().get(NodeRoutePolicy.WINDOW_HEADER), request.headers().get(NodeRoutePolicy.UNLOCK_HEADER),
                    "1".equals(firstQueryParameter(decoder.parameters(), "poll")));
            writeJson(context, HttpResponseStatus.OK, view, keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && path.startsWith("/api/middleware/tomcat/")) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.TOMCAT_CONTROL);
            if (!session.isPresent()) return;
            String action = path.substring("/api/middleware/tomcat/".length()).toUpperCase(java.util.Locale.ROOT);
            Object result = nodeMaintenance == null ? middleware.startTomcat(action, session.get().getUsername())
                    : nodeMaintenance.startTomcat(session.get(), request.headers().get(NodeRoutePolicy.WINDOW_HEADER),
                        request.headers().get(NodeRoutePolicy.UNLOCK_HEADER), action);
            writeJson(context, HttpResponseStatus.OK, result, keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/middleware/redis/flush".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.REDIS_FLUSHDB);
            if (!session.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            if (!Boolean.TRUE.equals(body.get("confirmed"))) {
                throw new IllegalArgumentException("请确认后再清理 Redis 缓存");
            }
            Object result = nodeMaintenance == null ? middleware.flushRedis(session.get().getUsername())
                    : nodeMaintenance.flushRedis(session.get(), request.headers().get(NodeRoutePolicy.WINDOW_HEADER),
                        request.headers().get(NodeRoutePolicy.UNLOCK_HEADER));
            writeJson(context, HttpResponseStatus.OK, result, keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/files".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            writeJson(context, HttpResponseStatus.OK,
                    files.browse(firstQueryParameter(decoder.parameters(), "path")), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/files/search".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String root = requiredQueryParameter(decoder.parameters(), "path", "搜索目录不能为空");
            String query = requiredQueryParameter(decoder.parameters(), "query", "请输入搜索关键字");
            boolean recursive = Boolean.parseBoolean(firstQueryParameter(decoder.parameters(), "recursive"));
            writeJson(context, HttpResponseStatus.OK, files.search(root, query, recursive), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/files/preview".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String file = requiredQueryParameter(decoder.parameters(), "path", "文件路径不能为空");
            writeJson(context, HttpResponseStatus.OK,
                    files.preview(file, firstQueryParameter(decoder.parameters(), "encoding")), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/files/download".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.FILE_BROWSE);
            if (!session.isPresent()) return;
            String file = requiredQueryParameter(decoder.parameters(), "path", "文件路径不能为空");
            writeFileDownload(context, files.download(file, session.get().getUsername()),
                    "application/octet-stream", keepAlive);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/files/rename".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.FILE_WRITE);
            if (!session.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            writeJson(context, HttpResponseStatus.OK, files.rename(String.valueOf(body.get("path")),
                    String.valueOf(body.get("newName")), session.get().getUsername()), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/files/upload/init".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.FILE_WRITE);
            if (!session.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            Object size = body.get("size");
            if (!(size instanceof Number)) throw new IllegalArgumentException("文件大小无效");
            writeJson(context, HttpResponseStatus.OK, files.beginUpload(String.valueOf(body.get("directory")),
                    String.valueOf(body.get("name")), ((Number) size).longValue(),
                    Boolean.TRUE.equals(body.get("overwrite")), session.get().getUsername()), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && path.startsWith("/api/files/upload/")) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.FILE_WRITE);
            if (!session.isPresent()) return;
            String suffix = path.substring("/api/files/upload/".length());
            int separator = suffix.indexOf('/');
            if (separator <= 0) throw new IllegalArgumentException("上传会话无效");
            String uploadId = suffix.substring(0, separator);
            String action = suffix.substring(separator + 1);
            Object result;
            if ("chunk".equals(action)) {
                long offset = parseLong(firstQueryParameter(decoder.parameters(), "offset"), -1L, "上传偏移无效");
                if (offset < 0L) throw new IllegalArgumentException("上传偏移无效");
                byte[] bytes = new byte[request.content().readableBytes()];
                request.content().getBytes(request.content().readerIndex(), bytes);
                result = files.appendUpload(uploadId, offset, bytes);
            } else if ("complete".equals(action)) result = files.completeUpload(uploadId);
            else if ("cancel".equals(action)) result = files.cancelUpload(uploadId);
            else throw new IllegalArgumentException("未知上传操作");
            writeJson(context, HttpResponseStatus.OK, result, keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/terminal/ticket".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.SHELL_OPEN);
            if (!session.isPresent()) return;
            writeJson(context, HttpResponseStatus.OK, terminal.issueTicket(session.get().getUsername()), keepAlive, null);
            return;
        }
        if (nodeMaintenance != null && NodeRoutePolicy.isDatabaseUpgrade(request.method().name(), path)) {
            routeNodeDatabaseUpgrade(context, request, decoder, path, keepAlive);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/database/upgrade".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            writeJson(context, HttpResponseStatus.OK, databaseUpgrade.view(), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/database/upgrade/upload/init".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_UPDATE);
            if (!session.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            Object size = body.get("size"); if (!(size instanceof Number)) throw new IllegalArgumentException("文件大小无效");
            writeJson(context, HttpResponseStatus.OK, databaseUpgrade.beginUpload(String.valueOf(body.get("name")),
                    ((Number) size).longValue(), session.get().getUsername()), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && path.startsWith("/api/database/upgrade/upload/")) {
            if (!requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_UPDATE).isPresent()) return;
            String suffix = path.substring("/api/database/upgrade/upload/".length());
            int separator = suffix.indexOf('/'); if (separator <= 0) throw new IllegalArgumentException("上传会话无效");
            String id = suffix.substring(0, separator); String action = suffix.substring(separator + 1); Object result;
            if ("chunk".equals(action)) {
                long offset = parseLong(firstQueryParameter(decoder.parameters(), "offset"), -1L, "上传偏移无效");
                if (offset < 0L) throw new IllegalArgumentException("上传偏移无效");
                byte[] bytes = new byte[request.content().readableBytes()];
                request.content().getBytes(request.content().readerIndex(), bytes);
                result = databaseUpgrade.appendUpload(id, offset, bytes);
            } else if ("complete".equals(action)) result = databaseUpgrade.completeUpload(id);
            else if ("cancel".equals(action)) result = databaseUpgrade.cancelUpload(id);
            else throw new IllegalArgumentException("未知上传操作");
            writeJson(context, HttpResponseStatus.OK, result, keepAlive, null); return;
        }
        if (HttpMethod.DELETE.equals(request.method()) && "/api/database/upgrade/file".equals(path)) {
            if (!requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_UPDATE).isPresent()) return;
            writeJson(context, HttpResponseStatus.OK, databaseUpgrade.removeFile(), keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/database/upgrade/start".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_UPDATE);
            if (!session.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            writeJson(context, HttpResponseStatus.OK, databaseUpgrade.start(String.valueOf(body.get("mode")),
                    nullableString(body.get("begin")), nullableString(body.get("end")), session.get().getUsername()),
                    keepAlive, null); return;
        }
        if (HttpMethod.GET.equals(request.method()) && path.startsWith("/api/database/upgrade/jobs/")) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String suffix = path.substring("/api/database/upgrade/jobs/".length());
            if (suffix.endsWith("/log")) writeFileDownload(context,
                    databaseUpgrade.fullLog(suffix.substring(0, suffix.length() - 4)), "text/plain; charset=utf-8", keepAlive);
            else if (suffix.endsWith("/failures")) writeFileDownload(context,
                    databaseUpgrade.failureLog(suffix.substring(0, suffix.length() - 9)), "text/plain; charset=utf-8", keepAlive);
            else throw new IllegalArgumentException("日志地址无效");
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/database/backup".equals(path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) return;
            Object view = nodeMaintenance == null ? databaseBackup.view() : nodeMaintenance.backupHistory(session.get(),
                    request.headers().get(NodeRoutePolicy.WINDOW_HEADER), request.headers().get(NodeRoutePolicy.UNLOCK_HEADER),
                    decoder.parameters().containsKey("poll"));
            writeJson(context, HttpResponseStatus.OK, view, keepAlive, null); return;
        }
        if (nodeMaintenance != null && HttpMethod.GET.equals(request.method()) && NodeRoutePolicy.BACKUP_SCHEDULE.equals(path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) return;
            Object view = nodeMaintenance.backupSchedule(session.get(), request.headers().get(NodeRoutePolicy.WINDOW_HEADER),
                    request.headers().get(NodeRoutePolicy.UNLOCK_HEADER));
            writeJson(context, HttpResponseStatus.OK, view, keepAlive, null); return;
        }
        if (nodeMaintenance != null && HttpMethod.GET.equals(request.method()) && NodeRoutePolicy.BACKUP_AUTOMATIC_HISTORY.equals(path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) return;
            Object history = nodeMaintenance.scheduledBackupHistory(session.get(), request.headers().get(NodeRoutePolicy.WINDOW_HEADER),
                    request.headers().get(NodeRoutePolicy.UNLOCK_HEADER));
            writeJson(context, HttpResponseStatus.OK, history, keepAlive, null); return;
        }
        if (nodeMaintenance != null && NodeRoutePolicy.isScheduledBackupPresence(request.method().name(), path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) return;
            String window = request.headers().get(NodeRoutePolicy.WINDOW_HEADER);
            String token = request.headers().get(NodeRoutePolicy.UNLOCK_HEADER);
            if (!nodeMaintenance.hasBackupDownloadGrant(session.get(), window, token)) {
                writeEmpty(context, HttpResponseStatus.FORBIDDEN, keepAlive, null);
                return;
            }
            String key = backupDownloadKey(request, path, session.get(), window, token);
            BackupDownloadPresence presence = key == null ? null : backupDownloadPresence.get(key);
            writeEmpty(context, presence != null && presence.refresh()
                    ? HttpResponseStatus.NO_CONTENT : HttpResponseStatus.GONE, keepAlive, null);
            return;
        }
        if (nodeMaintenance != null && HttpMethod.GET.equals(request.method()) && NodeRoutePolicy.isScheduledBackupDownload(path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) return;
            String suffix = path.substring(NodeRoutePolicy.BACKUP_AUTOMATIC_HISTORY.length() + 1);
            boolean log = suffix.endsWith("/log");
            String window = request.headers().get(NodeRoutePolicy.WINDOW_HEADER);
            String token = request.headers().get(NodeRoutePolicy.UNLOCK_HEADER);
            String key = backupDownloadKey(request, path, session.get(), window, token);
            Path receiver = nodeMaintenance.prepareScheduledBackupDownload(session.get(), window, token);
            io.netty.channel.ChannelFutureListener disconnect =
                    future -> ScheduledBackupSpool.cancel(receiver);
            context.channel().closeFuture().addListener(disconnect);
            boolean handedOff = false;
            BackupDownloadPresence presence = null;
            ScheduledFuture<?> watcher = null;
            try {
                if (key != null) {
                    BackupDownloadPresence candidate = new BackupDownloadPresence();
                    if (backupDownloadPresence.putIfAbsent(key, candidate) != null) {
                        throw new IllegalArgumentException("该下载请求正在处理，请稍后重试");
                    }
                    presence = candidate;
                    watcher = context.channel().eventLoop().scheduleAtFixedRate(() -> {
                        if (candidate.finish(true)) ScheduledBackupSpool.cancel(receiver);
                    }, 1, 1, TimeUnit.SECONDS);
                }
                Path file = nodeMaintenance.scheduledBackupArtifact(session.get(), window, token,
                        suffix.substring(0, suffix.length() - 4), log, receiver);
                if (presence != null && !presence.finish(false)) {
                    throw new IllegalArgumentException("下载连接已中断，请重新下载");
                }
                if (!context.channel().isActive()) return;
                writeFileDownload(context, file, log ? "text/plain; charset=utf-8" : "application/octet-stream", keepAlive, true,
                        () -> ScheduledBackupSpool.release(file));
                handedOff = true;
            } finally {
                if (watcher != null) watcher.cancel(false);
                if (presence != null) backupDownloadPresence.remove(key, presence);
                context.channel().closeFuture().removeListener(disconnect);
                if (!handedOff) ScheduledBackupSpool.discard(receiver);
            }
            return;
        }
        if (nodeMaintenance != null && HttpMethod.POST.equals(request.method())
                && ("/api/init/modules/BACKUP/fingerprint".equals(initPath) || "/api/database/backup/fingerprint".equals(path))) {
            Optional<Session> session=path.startsWith("/api/init/")
                    ? requireMutationSession(context,request,keepAlive)
                    : requireRiskOperation(context,request,keepAlive,CapabilityKey.SETTINGS_WRITE);
            if (!session.isPresent()) return;
            JsonNode fields=JSON.readTree(request.content().toString(StandardCharsets.UTF_8));
            if (!fields.isObject() || fields.has("password") || !fields.path("sshPort").isInt())
                throw new IllegalArgumentException("获取指纹仅需要 SSH 目标和端口");
            Object key=nodeMaintenance.backupHostFingerprint(fields.path("host").asText("").trim(),fields.path("sshPort").asInt(),
                    fields.path("sshHostKeyType").asText(null));
            writeJson(context,HttpResponseStatus.OK,key,keepAlive,null);
            return;
        }
        if (nodeMaintenance != null && NodeRoutePolicy.isBackupMutation(request.method().name(), path)) {
            // A stop changes the existing cron plan only. The worker still requires the window grant and trusted backup connection.
            JsonNode scheduleChange = NodeRoutePolicy.BACKUP_SCHEDULE.equals(path)
                    ? JSON.readTree(request.content().toString(StandardCharsets.UTF_8)) : null;
            boolean stopping = scheduleChange != null
                    && BooleanNode.FALSE.equals(scheduleChange.get("enabled"));
            Optional<Session> session = stopping ? requireMutationSession(context, request, keepAlive)
                    : requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_UPDATE);
            if (!session.isPresent()) return;
            byte[] body = new byte[request.content().readableBytes()];
            request.content().getBytes(request.content().readerIndex(), body);
            Object view = nodeMaintenance.backupAction(session.get(), request.headers().get(NodeRoutePolicy.WINDOW_HEADER),
                    request.headers().get(NodeRoutePolicy.UNLOCK_HEADER), request.method().name(),
                    path.substring("/api/database".length()), body);
            if (scheduleChange != null && notifications != null)
                notifications.resolve("DB_BACKUP_STOPPED", stopping ? "已确认保持自动备份停用" : "新数据库自动备份计划已启用");
            writeJson(context, HttpResponseStatus.OK, view, keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/database/backup/verify".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE);
            if (!session.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            String installationDirectory = nullableString(body.get("installationDirectory"));
            DatabaseBackupService.VerificationInput input = installationDirectory != null && !installationDirectory.trim().isEmpty()
                    ? new DatabaseBackupService.VerificationInput(
                    nullableString(body.get("host")), requiredInt(body, "sshPort", "SSH 端口无效"),
                    nullableString(body.get("username")), nullableString(body.get("password")), installationDirectory,
                    nullableString(body.get("remoteDirectory")), nullableString(body.get("localDirectory")))
                    : new DatabaseBackupService.VerificationInput(
                    nullableString(body.get("host")), requiredInt(body, "sshPort", "SSH 端口无效"),
                    nullableString(body.get("username")), nullableString(body.get("password")),
                    nullableString(body.get("dexpPath")), nullableString(body.get("dimpPath")),
                    nullableString(body.get("remoteDirectory")), nullableString(body.get("localDirectory")));
            writeJson(context, HttpResponseStatus.OK, databaseBackup.verify(input, session.get().getUsername()), keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/database/backup/schema".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_BACKUP_MODE);
            if (!session.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            writeJson(context, HttpResponseStatus.OK, databaseBackup.startSchemaBackup(
                    new DatabaseBackupService.SchemaBackupInput(nullableString(body.get("databaseHost")),
                            nullableInt(body.get("databasePort")), nullableString(body.get("databaseUsername")),
                            nullableString(body.get("databasePassword")), nullableString(body.get("schema")),
                            nullableString(body.get("fileName")), nullableString(body.get("localDirectory")),
                            nullableString(body.get("remoteDirectory")), nullableString(body.get("fileVersion"))),
                    session.get().getUsername()), keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/database/backup/table".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_BACKUP_TABLE);
            if (!session.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            writeJson(context, HttpResponseStatus.OK, databaseBackup.startTableBackup(nullableString(body.get("table")),
                    nullableString(body.get("fileVersion")), session.get().getUsername()), keepAlive, null); return;
        }
        if (HttpMethod.PUT.equals(request.method()) && "/api/database/backup/schedule".equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_BACKUP_SCHEDULE);
            if (!session.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            DatabaseBackupService.ScheduleInput input = new DatabaseBackupService.ScheduleInput();
            input.enabled = Boolean.TRUE.equals(body.get("enabled")); input.cycle = nullableString(body.get("cycle"));
            input.weekday = requiredInt(body, "weekday", "每周备份日期无效"); input.hour = requiredInt(body, "hour", "备份时间无效");
            input.retentionCopies = requiredInt(body, "retentionCopies", "保留份数无效");
            input.retentionDays = requiredInt(body, "retentionDays", "保留天数无效"); input.fileVersion = nullableString(body.get("fileVersion"));
            writeJson(context, HttpResponseStatus.OK, databaseBackup.saveSchedule(input, session.get().getUsername()), keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && path.startsWith("/api/database/backup/records/") && path.endsWith("/restore")) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_RESTORE_TABLE);
            if (!session.isPresent()) return;
            String id = path.substring("/api/database/backup/records/".length(), path.length() - "/restore".length());
            writeJson(context, HttpResponseStatus.OK, databaseBackup.restoreTable(id, session.get().getUsername()), keepAlive, null); return;
        }
        if (HttpMethod.DELETE.equals(request.method()) && path.startsWith("/api/database/backup/records/")) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_BACKUP_MODE);
            if (!session.isPresent()) return;
            String id = path.substring("/api/database/backup/records/".length());
            databaseBackup.deleteBackup(id, session.get().getUsername());
            writeJson(context, HttpResponseStatus.OK, databaseBackup.view(), keepAlive, null); return;
        }
        if (HttpMethod.GET.equals(request.method()) && path.startsWith("/api/database/backup/records/")) {
            Optional<Session> session = nodeMaintenance == null
                    ? requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_BACKUP_MODE)
                    : requireSession(context, request, keepAlive);
            if (!session.isPresent()) return;
            String suffix = path.substring("/api/database/backup/records/".length());
            boolean log = suffix.endsWith("/log");
            if (!log && !suffix.endsWith("/dmp")) throw new IllegalArgumentException("备份文件地址无效");
            String id = suffix.substring(0, suffix.length() - 4);
            Path artifact = nodeMaintenance == null ? (log ? databaseBackup.logFile(id) : databaseBackup.backupFile(id))
                    : nodeMaintenance.backupArtifact(session.get(), request.headers().get(NodeRoutePolicy.WINDOW_HEADER),
                            request.headers().get(NodeRoutePolicy.UNLOCK_HEADER), id, log);
            writeFileDownload(context, artifact, log ? "text/plain; charset=utf-8" : "application/octet-stream",
                    keepAlive, nodeMaintenance != null);
            return;
        }
        if (nodeMaintenance != null && HttpMethod.GET.equals(request.method()) && ("/api/packages/history".equals(path)
                || path.matches("/api/packages/records/" + NodeRoutePolicy.SCHEDULED_BACKUP_ID + "/catalina"))) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String id = path.endsWith("/catalina") ? path.substring("/api/packages/records/".length(), path.lastIndexOf('/')) : null;
            writeJson(context, HttpResponseStatus.OK, nodeMaintenance.packageHistory(id), keepAlive, null);
            return;
        }
        if (nodeMaintenance != null && NodeRoutePolicy.isPackageUpgrade(request.method().name(), path)) {
            routeNodePackageUpgrade(context, request, decoder, path, keepAlive);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/packages".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            writeJson(context, HttpResponseStatus.OK, packageUpgrade.view(), keepAlive, null); return;
        }
        if (HttpMethod.PUT.equals(request.method()) && NodeRoutePolicy.INTERFACE_PACKAGE_SETTINGS.equals(path)) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE);
            if (!session.isPresent()) return;
            if (nodeMaintenance != null) {
                InitializationModuleRequest.InterfaceInput input = JSON.convertValue(readObjectBody(request),
                        InitializationModuleRequest.InterfaceInput.class);
                ToolkitConfig.InterfacePackage updated = initialization.saveNodeInterfaceSettings(input);
                PackageUpgradeView.InterfaceSettings settings = new PackageUpgradeView.InterfaceSettings(input.isEnabled(),
                        updated.isVerified(), updated.getJarPath(), updated.getConfigPath(), updated.getStartCommand(),
                        updated.getPort(), updated.getHealthUrl(), updated.getStartupTimeoutSeconds());
                writeJson(context, HttpResponseStatus.OK, Collections.singletonMap("interfaceSettings", settings), keepAlive, null);
                return;
            }
            Map<String, Object> body = readObjectBody(request);
            writeJson(context, HttpResponseStatus.OK, packageUpgrade.saveInterfaceSettings(
                    Boolean.TRUE.equals(body.get("enabled")), nullableString(body.get("jarPath")),
                    nullableString(body.get("configPath")), nullableString(body.get("startCommand")),
                    nullableInt(body.get("port")), nullableString(body.get("healthUrl")),
                    nullableInt(body.get("startupTimeoutSeconds"))), keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/packages/upload/init".equals(path)) {
            Map<String, Object> body = readObjectBody(request);
            Optional<Session> session = requireRiskOperation(context, request, keepAlive,
                    packageCapability(nullableString(body.get("kind"))));
            if (!session.isPresent()) return;
            Object size = body.get("size");
            if (!(size instanceof Number)) throw new IllegalArgumentException("程序包大小无效");
            String requestId = nullableString(body.get("uploadId"));
            writeJson(context, HttpResponseStatus.OK, requestId == null
                    ? packageUpgrade.beginUpload(nullableString(body.get("kind")), nullableString(body.get("name")), ((Number) size).longValue())
                    : packageUpgrade.beginUpload(nullableString(body.get("kind")), nullableString(body.get("name")), ((Number) size).longValue(), requestId),
                    keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && path.startsWith("/api/packages/upload/")) {
            String suffix = path.substring("/api/packages/upload/".length());
            int separator = suffix.indexOf('/');
            if (separator <= 0) throw new IllegalArgumentException("程序包上传会话无效");
            String uploadId = suffix.substring(0, separator);
            String action = suffix.substring(separator + 1);
            String kind = requiredQueryParameter(decoder.parameters(), "kind", "程序包类型不能为空");
            if (!requireRiskOperation(context, request, keepAlive, packageCapability(kind)).isPresent()) return;
            if (!"cancel".equals(action) && !packageUpgrade.uploadKind(uploadId).equalsIgnoreCase(kind)) {
                throw new IllegalArgumentException("程序包上传类型不一致");
            }
            Object result;
            if ("chunk".equals(action)) {
                long offset = parseLong(firstQueryParameter(decoder.parameters(), "offset"), -1L, "上传偏移无效");
                if (offset < 0L) throw new IllegalArgumentException("上传偏移无效");
                byte[] bytes = new byte[request.content().readableBytes()];
                request.content().getBytes(request.content().readerIndex(), bytes);
                result = packageUpgrade.appendUpload(uploadId, offset, bytes);
            } else if ("complete".equals(action)) {
                Map<String, Object> body = readObjectBody(request);
                result = packageUpgrade.completeUpload(uploadId, Boolean.TRUE.equals(body.get("awaitAcknowledgement")));
            } else if ("acknowledge".equals(action)) result = packageUpgrade.acknowledgeUpload(uploadId);
            else if ("cancel".equals(action)) result = packageUpgrade.cancelUpload(uploadId, kind);
            else throw new IllegalArgumentException("未知程序包上传操作");
            writeJson(context, HttpResponseStatus.OK, result, keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && path.startsWith("/api/packages/") && path.endsWith("/start")) {
            String kind = path.substring("/api/packages/".length(), path.length() - "/start".length());
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, packageCapability(kind));
            if (!session.isPresent()) return;
            Map<String, Object> body = readObjectBody(request);
            writeJson(context, HttpResponseStatus.OK, packageUpgrade.start(kind,
                    Boolean.TRUE.equals(body.get("clearRedis")), session.get().getUsername()), keepAlive, null); return;
        }
        if (HttpMethod.POST.equals(request.method()) && path.startsWith("/api/packages/records/") && path.endsWith("/recover")) {
            Map<String,Object> body = readObjectBody(request);
            String kind=nullableString(body.get("kind"));
            Optional<Session> operator = requireRiskOperation(context, request, keepAlive, packageCapability(kind));
            if (!operator.isPresent()) return;
            String id = path.substring("/api/packages/records/".length(), path.length() - "/recover".length());
            writeJson(context, HttpResponseStatus.OK, packageUpgrade.recoverInstalled(kind, id, nullableString(body.get("action")),
                    operator.get().getUsername(), nullableString(body.get("requestId")), () -> {}, null), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && path.startsWith("/api/packages/records/")
                && path.endsWith("/rollback")) {
            String id = path.substring("/api/packages/records/".length(), path.length() - "/rollback".length());
            String kind = nullableString(readObjectBody(request).get("kind"));
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, packageCapability(kind));
            if (!session.isPresent()) return;
            writeJson(context, HttpResponseStatus.OK, packageUpgrade.rollback(id, session.get().getUsername()),
                    keepAlive, null); return;
        }
        if (HttpMethod.GET.equals(request.method()) && path.startsWith("/api/packages/records/")
                && path.endsWith("/log")) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String id = path.substring("/api/packages/records/".length(), path.length() - "/log".length());
            writeFileDownload(context, packageUpgrade.log(id), "text/plain; charset=utf-8", keepAlive); return;
        }
        if (HttpMethod.GET.equals(request.method()) && NodeRoutePolicy.isPackageVersion(path)) {
            String kind = requiredQueryParameter(decoder.parameters(), "kind", "程序包类型不能为空");
            if (!requireRiskOperation(context, request, keepAlive, packageCapability(kind)).isPresent()) return;
            String id = path.substring("/api/packages/records/".length(), path.lastIndexOf('/'));
            Map<String,String> artifact = packageUpgrade.versionArtifact(id, kind);
            writeFileDownload(context, java.nio.file.Paths.get(artifact.get("path")), "application/octet-stream", keepAlive,
                    true, () -> {}, artifact.get("identity"), artifact.get("name"));
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/packages/injected/download".equals(path)) {
            if (!requireRiskOperation(context, request, keepAlive, CapabilityKey.PACKAGE_INJECT).isPresent()) return;
            writeFileDownload(context, packageUpgrade.injectedWar(), "application/java-archive", keepAlive); return;
        }
        if (NodeRoutePolicy.DATABASE_RELATIONS.equals(path)) {
            Optional<Session> session=requireRiskOperation(context,request,keepAlive,CapabilityKey.DB_TERMINAL);
            if(!session.isPresent())return;
            if(!HttpMethod.GET.equals(request.method()))throw new IllegalArgumentException("请求方式无效");
            String window=requiredHeader(request,"X-Browser-Window-Id","浏览器窗口标识不能为空");
            if (nodeMaintenance != null) {
                String token = request.headers().get(NodeRoutePolicy.UNLOCK_HEADER);
                String term = firstQueryParameter(decoder.parameters(), "query");
                // The original page rechecks its binding periodically with an empty query.
                JsonNode result = nodeMaintenance.databaseRelations(session.get(), window, token, decoder.rawQuery(),
                        term != null && !term.trim().isEmpty());
                byte[] response = JSON.writeValueAsBytes(result);
                CapabilityDecision decision = capabilities.decision(CapabilityKey.DB_TERMINAL);
                if (!decision.isAvailable()) throw new RiskOperationDeniedException(decision.getReasonCode(), decision.getReason());
                if (!nodeMaintenance.isUnlocked(session.get(), window, token)) {
                    throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先输入二级密码启用运维功能");
                }
                UsageRequestTracker.responseBody(result);
                writeBytes(context, HttpResponseStatus.OK, response, "application/json; charset=UTF-8", keepAlive);
                return;
            }
            if(databaseRelations==null)throw new IllegalArgumentException("数据库关系服务未启用");
            ((RequestHandler)context.handler()).inspectRelations(context,session.get().getToken(),window,
                    request.headers().get(NodeRoutePolicy.UNLOCK_HEADER), DatabaseRelationsQuery.parse(decoder.parameters()),keepAlive);
            return;
        }
        if (NodeRoutePolicy.SQL_DEBUG.equals(path)) {
            Optional<Session> session=requireRiskOperation(context,request,keepAlive,CapabilityKey.DB_TERMINAL);
            if(!session.isPresent())return;
            String debugWindow=requiredHeader(request,"X-Browser-Window-Id","浏览器窗口标识不能为空");
            String action="view";
            if(HttpMethod.POST.equals(request.method())) {
                Map<String,Object> input=JSON.readValue(request.content().toString(StandardCharsets.UTF_8),new TypeReference<Map<String,Object>>(){});
                action=String.valueOf(input.get("action"));
                if(!"start".equals(action)&&!"stop".equals(action))throw new IllegalArgumentException("调试操作无效");
            } else if(!HttpMethod.GET.equals(request.method()))throw new IllegalArgumentException("请求方式无效");
            if (nodeMaintenance != null) {
                String token = request.headers().get(NodeRoutePolicy.UNLOCK_HEADER);
                JsonNode result = nodeMaintenance.sqlDebug(session.get(), debugWindow, token, action,
                        firstQueryParameter(decoder.parameters(), "q"));
                byte[] response = JSON.writeValueAsBytes(result);
                CapabilityDecision decision = capabilities.decision(CapabilityKey.DB_TERMINAL);
                if (!decision.isAvailable()) throw new RiskOperationDeniedException(decision.getReasonCode(), decision.getReason());
                if (!nodeMaintenance.isUnlocked(session.get(), debugWindow, token)) {
                    throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先输入二级密码启用运维功能");
                }
                writeBytes(context, HttpResponseStatus.OK, response, "application/json; charset=UTF-8", keepAlive);
                return;
            }
            if(sqlDebug==null)throw new IllegalArgumentException("SQL调试服务未启用");
            ((RequestHandler)context.handler()).observeSql(context,session.get().getToken(),debugWindow,
                    request.headers().get("X-Unlock-Token"),action,firstQueryParameter(decoder.parameters(),"q"),keepAlive);return;
        }
        if (path.startsWith("/api/database/terminal")) {
            Optional<Session> session = requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_TERMINAL);
            if (!session.isPresent()) return;
            String windowId = requiredHeader(request, "X-Browser-Window-Id", "浏览器窗口标识不能为空");
            String sessionId = session.get().getToken();
            if (sqlExecutions.containsKey(sessionId + ':' + windowId)
                    && !(HttpMethod.GET.equals(request.method()) && "/api/database/terminal".equals(path))
                    && !(HttpMethod.POST.equals(request.method()) && "/api/database/terminal/cancel".equals(path))) {
                throw new IllegalArgumentException("当前连接正在执行 SQL");
            }
            if (HttpMethod.GET.equals(request.method()) && "/api/database/terminal".equals(path)) {
                writeJson(context, HttpResponseStatus.OK, databaseTerminal.status(sessionId, windowId), keepAlive, null); return;
            }
            if (HttpMethod.GET.equals(request.method()) && "/api/database/terminal/objects".equals(path)) {
                writeJson(context, HttpResponseStatus.OK, databaseTerminal.objects(sessionId, windowId,
                        firstQueryParameter(decoder.parameters(), "q")), keepAlive, null); return;
            }
            if (HttpMethod.GET.equals(request.method()) && "/api/database/terminal/definition".equals(path)) {
                Map<String, Object> result = new LinkedHashMap<String, Object>();
                result.put("definition", databaseTerminal.definition(sessionId, windowId,
                        requiredQueryParameter(decoder.parameters(), "kind", "对象类型不能为空"),
                        requiredQueryParameter(decoder.parameters(), "name", "对象名称不能为空")));
                writeJson(context, HttpResponseStatus.OK, result, keepAlive, null); return;
            }
            if (HttpMethod.GET.equals(request.method()) && path.startsWith("/api/database/terminal/results/")) {
                String resultId = path.substring("/api/database/terminal/results/".length());
                if (resultId.isEmpty() || resultId.indexOf('/') >= 0) throw new IllegalArgumentException("查询结果编号无效");
                String pageSize = firstQueryParameter(decoder.parameters(), "pageSize");
                writeJson(context, HttpResponseStatus.OK, databaseTerminal.page(sessionId, windowId, resultId,
                        Integer.parseInt(requiredQueryParameter(decoder.parameters(), "page", "结果页码不能为空")),
                        pageSize == null ? null : Integer.valueOf(pageSize)),
                        keepAlive, null); return;
            }
            Map<String, Object> body = request.content().isReadable()
                    ? JSON.readValue(request.content().toString(StandardCharsets.UTF_8), new TypeReference<Map<String, Object>>() { })
                    : Collections.<String, Object>emptyMap();
            if (HttpMethod.POST.equals(request.method()) && "/api/database/terminal/connect".equals(path)) {
                boolean temporary = Boolean.TRUE.equals(body.get("temporary"));
                writeJson(context, HttpResponseStatus.OK, temporary
                        ? databaseTerminal.connectTemporary(sessionId, windowId, nullableString(body.get("username")), nullableString(body.get("password")))
                        : databaseTerminal.connectDefault(sessionId, windowId), keepAlive, null); return;
            }
            if (HttpMethod.POST.equals(request.method()) && "/api/database/terminal/disconnect".equals(path)) {
                writeJson(context, HttpResponseStatus.OK, databaseTerminal.disconnect(sessionId, windowId), keepAlive, null); return;
            }
            if (HttpMethod.POST.equals(request.method()) && "/api/database/terminal/execute".equals(path)) {
                String sql = nullableString(body.get("sql"));
                int pageSize = requiredInt(body, "pageSize", "每页条数无效");
                ((RequestHandler) context.handler()).executeSql(context, sessionId, windowId,
                        request.headers().get("X-Unlock-Token"), sql, pageSize, keepAlive); return;
            }
            if (HttpMethod.POST.equals(request.method()) && "/api/database/terminal/export".equals(path)) {
                writeFileDownload(context, databaseTerminal.export(sessionId, windowId,
                        nullableString(body.get("sql")), nullableString(body.get("name"))),
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", keepAlive, true); return;
            }
            if (HttpMethod.POST.equals(request.method()) && "/api/database/terminal/cancel".equals(path)) {
                writeJson(context, HttpResponseStatus.OK, databaseTerminal.cancel(sessionId, windowId), keepAlive, null); return;
            }
            if (HttpMethod.POST.equals(request.method()) && "/api/database/terminal/transaction".equals(path)) {
                writeJson(context, HttpResponseStatus.OK, databaseTerminal.setAutoCommit(sessionId, windowId,
                        Boolean.TRUE.equals(body.get("autoCommit"))), keepAlive, null); return;
            }
            if (HttpMethod.POST.equals(request.method()) && "/api/database/terminal/commit".equals(path)) {
                writeJson(context, HttpResponseStatus.OK, databaseTerminal.commit(sessionId, windowId), keepAlive, null); return;
            }
            if (HttpMethod.POST.equals(request.method()) && "/api/database/terminal/rollback".equals(path)) {
                writeJson(context, HttpResponseStatus.OK, databaseTerminal.rollback(sessionId, windowId), keepAlive, null); return;
            }
            throw new IllegalArgumentException("数据库终端地址无效");
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/notifications".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) {
                return;
            }
            writeJson(context, HttpResponseStatus.OK, notifications.view(), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/notifications/read-all".equals(path)) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) {
                return;
            }
            notifications.markAllRead();
            writeJson(context, HttpResponseStatus.OK, notifications.view(), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && path.startsWith("/api/notifications/")
                && (path.endsWith("/read") || path.endsWith("/handle"))) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) {
                return;
            }
            String suffix = path.endsWith("/read") ? "/read" : "/handle";
            String id = path.substring("/api/notifications/".length(), path.length() - suffix.length());
            if (id.isEmpty() || id.indexOf('/') >= 0) {
                throw new IllegalArgumentException("提醒记录编号无效");
            }
            if ("/read".equals(suffix)) notifications.markRead(id);
            else notifications.handle(id);
            writeJson(context, HttpResponseStatus.OK, notifications.view(), keepAlive, null);
            return;
        }
        if (context.channel().attr(NodeEnrollmentServer.OPERATOR).get() != null && path.startsWith("/api/logs/")
                && !path.startsWith("/api/logs/cleanup") && !(path.startsWith("/api/logs/search/") && path.endsWith("/stop"))) {
            CapabilityDecision decision = capabilities.decision(CapabilityKey.LOGS_READ);
            if (!decision.isAvailable()) throw new RiskOperationDeniedException(decision.getReasonCode(), decision.getReason());
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/logs/sources".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("sources", logs.sources());
            body.put("polledAt", java.time.Instant.now().toString());
            writeJson(context, HttpResponseStatus.OK, body, keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/logs/chunk".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String sourceId = requiredQueryParameter(decoder.parameters(), "sourceId", "日志来源不能为空");
            long offset = parseLong(firstQueryParameter(decoder.parameters(), "offset"), -1L, "日志读取位置无效");
            writeJson(context, HttpResponseStatus.OK, logs.read(sourceId, offset,
                    firstQueryParameter(decoder.parameters(), "fileKey")), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/logs/custom/validate".equals(path)) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) return;
            Map<String, String> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() { });
            String requestedPath = body.get("path");
            if (requestedPath == null || requestedPath.trim().isEmpty()) {
                throw new IllegalArgumentException("自定义日志路径不能为空");
            }
            writeJson(context, HttpResponseStatus.OK,
                    logs.validateCustom(java.nio.file.Paths.get(requestedPath)), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/logs/recent".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String sourceId = requiredQueryParameter(decoder.parameters(), "sourceId", "日志来源不能为空");
            int lines = (int) parseLong(firstQueryParameter(decoder.parameters(), "lines"), 200L, "下载行数无效");
            writeDownload(context, logs.recentLines(sourceId, lines), "text/plain; charset=UTF-8",
                    "recent-log.txt", keepAlive);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/logs/history/files".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("files", logs.historyFiles());
            body.put("polledAt", java.time.Instant.now().toString());
            writeJson(context, HttpResponseStatus.OK, body, keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/logs/history/chunk".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String fileId = requiredQueryParameter(decoder.parameters(), "fileId", "历史日志不能为空");
            long offset = parseLong(firstQueryParameter(decoder.parameters(), "offset"), 0L, "日志读取位置无效");
            writeJson(context, HttpResponseStatus.OK, logs.readHistory(fileId, offset), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/logs/history/find".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String fileId = requiredQueryParameter(decoder.parameters(), "fileId", "历史日志不能为空");
            String query = requiredQueryParameter(decoder.parameters(), "query", "请输入查找内容");
            long fromOffset = parseLong(firstQueryParameter(decoder.parameters(), "fromOffset"), 0L,
                    "日志查找位置无效");
            boolean forward = !"previous".equalsIgnoreCase(firstQueryParameter(decoder.parameters(), "direction"));
            boolean caseSensitive = Boolean.parseBoolean(firstQueryParameter(decoder.parameters(), "caseSensitive"));
            writeJson(context, HttpResponseStatus.OK,
                    logs.findHistory(fileId, query, fromOffset, forward, caseSensitive), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/logs/history/time".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String fileId = requiredQueryParameter(decoder.parameters(), "fileId", "历史日志不能为空");
            String target = requiredQueryParameter(decoder.parameters(), "target", "请输入定位时间");
            writeJson(context, HttpResponseStatus.OK,
                    Collections.<String, Object>singletonMap("offset", logs.findHistoryTime(fileId, target)),
                    keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/logs/history/download".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String fileId = requiredQueryParameter(decoder.parameters(), "fileId", "历史日志不能为空");
            writeFileDownload(context, logs.historyDownload(fileId), "text/plain; charset=UTF-8", keepAlive);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/logs/search".equals(path)) {
            Optional<Session> searchSession = requireMutationSession(context, request, keepAlive);
            if (!searchSession.isPresent()) return;
            LogSearchRequest body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    LogSearchRequest.class);
            writeJson(context, HttpResponseStatus.OK, logs.startSearch(body, searchSession.get().getUsername()), keepAlive, null);
            return;
        }
        if (path.startsWith("/api/logs/search/")) {
            String suffix = path.substring("/api/logs/search/".length());
            boolean stop = suffix.endsWith("/stop");
            String id = stop ? suffix.substring(0, suffix.length() - "/stop".length()) : suffix;
            if (id.isEmpty() || id.indexOf('/') >= 0) throw new IllegalArgumentException("日志检索任务编号无效");
            if (stop && HttpMethod.POST.equals(request.method())) {
                if (!requireMutationSession(context, request, keepAlive).isPresent()) return;
                writeJson(context, HttpResponseStatus.OK, logs.stopSearch(id), keepAlive, null);
                return;
            }
            if (!stop && HttpMethod.GET.equals(request.method())) {
                if (!requireSession(context, request, keepAlive).isPresent()) return;
                writeJson(context, HttpResponseStatus.OK, logs.searchView(id), keepAlive, null);
                return;
            }
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/logs/cleanup".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            writeJson(context, HttpResponseStatus.OK, (nodeMaintenance == null ? logCleanup : nodeMaintenance.cleanupSnapshot()).view(), keepAlive, null);
            return;
        }
        if (path.startsWith("/api/logs/cleanup/")) {
            String suffix = path.substring("/api/logs/cleanup/".length());
            String[] parts = suffix.split("/");
            if (parts.length != 2 || !("app".equals(parts[0]) || "tomcat".equals(parts[0]))) {
                throw new IllegalArgumentException("日志清理请求无效");
            }
            String scope = parts[0];
            String action = parts[1];
            if ("preview".equals(action) && HttpMethod.POST.equals(request.method())) {
                if (!requireMutationSession(context, request, keepAlive).isPresent()) return;
                Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                        new TypeReference<Map<String, Object>>() { });
                writeJson(context, HttpResponseStatus.OK,
                        (nodeMaintenance == null ? logCleanup : nodeMaintenance.cleanupSnapshot()).preview(scope, requiredInt(body, "retentionDays", "保留天数无效")),
                        keepAlive, null);
                return;
            }
            CapabilityKey capability = "app".equals(scope)
                    ? CapabilityKey.LOGS_CLEANUP_APP : CapabilityKey.LOGS_CLEANUP_TOMCAT;
            if (nodeMaintenance != null && NodeRoutePolicy.isMaintenance(request.method().name(), path)) {
                Optional<Session> session = requireRiskOperation(context, request, keepAlive, capability);
                if (!session.isPresent()) return;
                JsonNode result = nodeMaintenance.changeLogCleanup(session.get(),request.headers().get(NodeRoutePolicy.WINDOW_HEADER),
                        request.headers().get(NodeRoutePolicy.UNLOCK_HEADER),scope,action,request.content().toString(StandardCharsets.UTF_8));
                writeJson(context,HttpResponseStatus.OK,result,keepAlive,null);
                return;
            }
            if ("rule".equals(action) && HttpMethod.PUT.equals(request.method())) {
                Optional<Session> session = requireRiskOperation(context, request, keepAlive, capability);
                if (!session.isPresent()) return;
                LogCleanupRule body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                        LogCleanupRule.class);
                Object saved = logCleanup.saveRuleAndRecord(scope,body,session.get().getUsername(),records);
                writeJson(context, HttpResponseStatus.OK, saved, keepAlive, null);
                return;
            }
            if ("run".equals(action) && HttpMethod.POST.equals(request.method())) {
                Optional<Session> session = requireRiskOperation(context, request, keepAlive, capability);
                if (!session.isPresent()) return;
                Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                        new TypeReference<Map<String, Object>>() { });
                if (!Boolean.TRUE.equals(body.get("confirmed"))) {
                    throw new IllegalArgumentException("请确认后再执行日志清理");
                }
                writeJson(context, HttpResponseStatus.OK,
                        logCleanup.runNow(scope, requiredInt(body, "retentionDays", "保留天数无效"), "MANUAL",
                                session.get().getUsername()),
                        keepAlive, null);
                return;
            }
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/records".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            writeJson(context, HttpResponseStatus.OK, records.query(recordFilter(decoder)), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/records/export".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            writeDownload(context, records.exportCsv(recordFilter(decoder)), "text/csv; charset=UTF-8",
                    "execution-records.csv", keepAlive);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && path.startsWith("/api/records/")) {
            if (!requireSession(context, request, keepAlive).isPresent()) return;
            String suffix = path.substring("/api/records/".length());
            boolean log = suffix.endsWith("/log");
            String id = log ? suffix.substring(0, suffix.length() - 4) : suffix;
            if (id.isEmpty() || id.indexOf('/') >= 0) throw new IllegalArgumentException("执行记录编号无效");
            if (log) writeFileDownload(context, records.logFile(id), "text/plain; charset=UTF-8", keepAlive);
            else writeJson(context, HttpResponseStatus.OK, records.detail(id), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && ("/api/auth/recovery/question".equals(path)
                || "/api/auth/recovery/verify".equals(path) || "/api/auth/recovery/reset".equals(path))) {
            String contentType = request.headers().get(HttpHeaderNames.CONTENT_TYPE, "");
            if (!"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].trim())) {
                writeJson(context, HttpResponseStatus.UNSUPPORTED_MEDIA_TYPE,
                        error("JSON_REQUIRED", "请使用 JSON 提交请求"), keepAlive, null);
                return;
            }
            if (loginRecovery == null) {
                writeJson(context, HttpResponseStatus.CONFLICT,
                        error("RECOVERY_UNAVAILABLE", "密码找回服务尚未配置"), keepAlive, null);
                return;
            }
            Map<String, String> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() { });
            if (path.endsWith("/question")) {
                writeJson(context, HttpResponseStatus.OK, Collections.singletonMap("question",
                        loginRecovery.question(body.get("username"))), keepAlive, null);
            } else if (path.endsWith("/verify")) {
                writeJson(context, HttpResponseStatus.OK, Collections.singletonMap("resetToken",
                        loginRecovery.verify(body.get("username"), body.get("answer"))), keepAlive, null);
            } else {
                loginRecovery.reset(body.get("username"), body.get("resetToken"), body.get("newPassword"), body.get("confirmation"));
                writeEmpty(context, HttpResponseStatus.NO_CONTENT, keepAlive, expiredSessionCookie(isSecureProxy(request)));
            }
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/auth/login".equals(path)) {
            Map<String, String> credentials = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() { });
            Optional<Session> session = sessions.login(credentials.get("username"), credentials.get("password"));
            if (!session.isPresent()) {
                writeJson(context, HttpResponseStatus.UNAUTHORIZED,
                        error("INVALID_CREDENTIALS", "用户名或密码错误"), keepAlive, null);
                return;
            }
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("authenticated", true);
            body.put("username", session.get().getUsername());
            body.put("csrfToken", session.get().getCsrfToken());
            body.put("initializationState", config.getInitializationState());
            if (configurationDrift != null) configurationDrift.checkNow();
            writeJson(context, HttpResponseStatus.OK, body, keepAlive,
                    sessionCookie(session.get().getToken(), isSecureProxy(request)));
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/init/host".equals(path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) {
                return;
            }
            writeJson(context, HttpResponseStatus.OK, hostProbe.probe(), keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/init/draft".equals(path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) {
                return;
            }
            writeJson(context, HttpResponseStatus.OK, initialization.view(), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/init/bind".equals(initPath)) {
            Optional<Session> mutation = path.startsWith("/api/settings/initialization")
                    ? requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE)
                    : requireMutationSession(context, request, keepAlive);
            if (!mutation.isPresent()) return;
            Map<String, Object> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            String applicationName = nullableString(body.get("applicationName"));
            String middlewareType = nullableString(body.get("middlewareType"));
            String databaseType = nullableString(body.get("databaseType"));
            boolean interfaceEnabled = Boolean.TRUE.equals(body.get("interfaceEnabled"));
            writeJson(context, HttpResponseStatus.OK, initialization.bindApplication(applicationName, middlewareType,
                    databaseType, interfaceEnabled, java.nio.file.Paths.get(nullableString(body.get("path")))), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && initPath.startsWith("/api/init/modules/")
                && initPath.endsWith("/verify")) {
            Optional<Session> mutation = path.startsWith("/api/settings/initialization")
                    ? requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE)
                    : requireMutationSession(context, request, keepAlive);
            if (!mutation.isPresent()) return;
            String key = initPath.substring("/api/init/modules/".length(), initPath.length() - "/verify".length());
            InitializationModuleRequest moduleRequest = JSON.readValue(
                    request.content().toString(StandardCharsets.UTF_8), InitializationModuleRequest.class);
            if (nodeMaintenance != null && "INTERFACE".equalsIgnoreCase(key) && moduleRequest.getInterfacePackage() != null
                    && moduleRequest.getInterfacePackage().isEnabled()) {
                com.hrtoolkit.console.features.packages.LinuxInterfacePackageRuntime.validateNodeStartup(moduleRequest.getInterfacePackage());
            }
            Runnable backupVerification = null;
            if ("BACKUP".equalsIgnoreCase(key)) {
                backupVerification = () -> {
                    InitializationModuleRequest.BackupInput input = moduleRequest.getBackup();
                    if (input == null) throw new IllegalArgumentException("请填写数据库服务器 SSH 和备份目录");
                    if (nodeMaintenance != null) {
                        try {
                            ToolkitConfig.DatabaseBackup verified=nodeMaintenance.verifyInitializationBackup(mutation.get(),
                                    request.headers().get(NodeRoutePolicy.WINDOW_HEADER),request.headers().get(NodeRoutePolicy.UNLOCK_HEADER),
                                    path.startsWith("/api/settings/initialization"),JSON.writeValueAsBytes(input));
                            config.setDatabaseBackup(verified);
                        } catch (IOException failure) {
                            throw new IllegalArgumentException("数据库备份环境验证失败：" + failure.getMessage(),failure);
                        }
                        return;
                    }
                    DatabaseBackupService.VerificationInput verification = input.getInstallationDirectory() != null
                            && !input.getInstallationDirectory().trim().isEmpty()
                            ? new DatabaseBackupService.VerificationInput(input.getHost(), input.getSshPort(),
                            input.getUsername(), input.getPassword(), input.getInstallationDirectory(),
                            input.getRemoteDirectory(), input.getLocalDirectory())
                            : new DatabaseBackupService.VerificationInput(input.getHost(), input.getSshPort(),
                            input.getUsername(), input.getPassword(), input.getDexpPath(), input.getDimpPath(),
                            input.getRemoteDirectory(), input.getLocalDirectory());
                    databaseBackup.verify(verification, mutation.get().getUsername());
                };
            }
            writeJson(context, HttpResponseStatus.OK,
                    initialization.verifyModule(key, moduleRequest, backupVerification), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && initPath.startsWith("/api/init/modules/")
                && initPath.endsWith("/skip")) {
            Optional<Session> mutation = path.startsWith("/api/settings/initialization")
                    ? requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE)
                    : requireMutationSession(context, request, keepAlive);
            if (!mutation.isPresent()) return;
            String key = initPath.substring("/api/init/modules/".length(), initPath.length() - "/skip".length());
            writeJson(context, HttpResponseStatus.OK, initialization.skipModule(key), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/init/modules/complete".equals(initPath)) {
            Optional<Session> mutation = path.startsWith("/api/settings/initialization")
                    ? requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE)
                    : requireMutationSession(context, request, keepAlive);
            if (!mutation.isPresent()) return;
            com.fasterxml.jackson.databind.JsonNode body = JSON.readTree(request.content().toString(StandardCharsets.UTF_8));
            InitializationCompletion completion = new InitializationCompletion(
                    body.path("secondaryPassword").asText(null),
                    body.path("secondaryPasswordConfirmation").asText(null),
                    body.path("securityQuestion").asText(null),
                    body.path("securityAnswer").asText(null));
            Object completed = (nodeMaintenance != null && nodeMaintenance.centralAuthorization()) || path.startsWith("/api/settings/initialization")
                    ? initialization.confirmModules(body.path("acceptUnavailable").asBoolean(false))
                    : initialization.completeModules(completion, body.path("acceptUnavailable").asBoolean(false));
            metrics.refreshLogUsage();
            if (configurationDrift != null) configurationDrift.checkNow();
            writeJson(context, HttpResponseStatus.OK, completed, keepAlive, null);
            return;
        }
        if (HttpMethod.PUT.equals(request.method()) && "/api/init/project".equals(path)) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) {
                return;
            }
            InitializationProject project = JSON.readValue(
                    request.content().toString(StandardCharsets.UTF_8), InitializationProject.class);
            writeJson(context, HttpResponseStatus.OK, initialization.saveProject(project), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/init/application/detect".equals(path)) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) {
                return;
            }
            Map<String, String> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() { });
            writeJson(context, HttpResponseStatus.OK,
                    initialization.detectApplication(java.nio.file.Paths.get(body.get("path"))), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && ("/api/init/application/select".equals(initPath)
                || "/api/init/select".equals(initPath))) {
            Optional<Session> mutation = path.startsWith("/api/settings/initialization")
                    ? requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE)
                    : requireMutationSession(context, request, keepAlive);
            if (!mutation.isPresent()) {
                return;
            }
            Map<String, String> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() { });
            writeJson(context, HttpResponseStatus.OK,
                    initialization.selectDatabase(body.get("candidateId")), keepAlive, null);
            return;
        }
        if (HttpMethod.PUT.equals(request.method()) && "/api/init/paths".equals(path)) {
            if (!requireMutationSession(context, request, keepAlive).isPresent()) {
                return;
            }
            InitializationPaths paths = JSON.readValue(
                    request.content().toString(StandardCharsets.UTF_8), InitializationPaths.class);
            writeJson(context, HttpResponseStatus.OK,
                    initialization.saveAndValidatePaths(paths), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/init/complete".equals(initPath)) {
            Optional<Session> mutation = path.startsWith("/api/settings/initialization")
                    ? requireRiskOperation(context, request, keepAlive, CapabilityKey.SETTINGS_WRITE)
                    : requireMutationSession(context, request, keepAlive);
            if (!mutation.isPresent()) {
                return;
            }
            InitializationCompletion completion = JSON.readValue(
                    request.content().toString(StandardCharsets.UTF_8), InitializationCompletion.class);
            boolean settingsInitialization = path.startsWith("/api/settings/initialization");
            Object completed = (nodeMaintenance != null && nodeMaintenance.centralAuthorization()) || settingsInitialization
                    ? initialization.confirmModules(completion.isAcceptUnavailable())
                    : initialization.completeModulesIfConfigured(completion);
            metrics.refreshLogUsage();
            if (configurationDrift != null) configurationDrift.checkNow();
            writeJson(context, HttpResponseStatus.OK, completed, keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/security/unlock".equals(path)) {
            Optional<Session> session = requireMutationSession(context, request, keepAlive);
            if (!session.isPresent()) {
                return;
            }
            if (!"READY".equals(config.getInitializationState())) {
                writeJson(context, HttpResponseStatus.CONFLICT,
                        error("INITIALIZATION_REQUIRED", "请先完成工作台初始化"), keepAlive, null);
                return;
            }
            Map<String, String> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() { });
            String window = body.get("windowId");
            String password = body.get("password");
            SecondaryUnlockService.UnlockGrant grant;
            try {
                grant = nodeMaintenance == null ? unlocks.unlock(session.get(), window, password)
                        : nodeMaintenance.centralAuthorization()
                        ? grantFromCenter(context, session.get(), window, body)
                        : nodeMaintenance.unlock(session.get(), window, password);
            } catch (IOException failure) {
                LOG.warn("Could not enable node maintenance", failure);
                writeJson(context, HttpResponseStatus.SERVICE_UNAVAILABLE,
                        error("MAINTENANCE_UNAVAILABLE", failure.getMessage()), keepAlive, null);
                return;
            }
            Map<String, Object> response = new LinkedHashMap<String, Object>();
            response.put("unlocked", true);
            response.put("unlockToken", grant.getToken());
            writeJson(context, HttpResponseStatus.OK, response, keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/security/unlock".equals(path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) {
                return;
            }
            String windowId = firstQueryParameter(decoder.parameters(), "windowId");
            String token = request.headers().get(NodeRoutePolicy.UNLOCK_HEADER);
            boolean unlocked = nodeMaintenance == null ? unlocks.isUnlocked(session.get(), windowId, token)
                    : nodeMaintenance.windowStatus(session.get(), windowId, token);
            writeJson(context, HttpResponseStatus.OK,
                    Collections.<String, Object>singletonMap("unlocked", unlocked), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/security/lock".equals(path)) {
            Optional<Session> session = requireMutationSession(context, request, keepAlive);
            if (!session.isPresent()) {
                return;
            }
            Map<String, String> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() { });
            if (nodeMaintenance == null) unlocks.lock(session.get(), body.get("windowId"));
            else nodeMaintenance.lock(session.get(), body.get("windowId"));
            writeEmpty(context, HttpResponseStatus.NO_CONTENT, keepAlive, null);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/security/recovery-question".equals(path)) {
            if (!requireSession(context, request, keepAlive).isPresent()) {
                return;
            }
            if (!"READY".equals(config.getInitializationState())) {
                writeJson(context, HttpResponseStatus.CONFLICT,
                        error("INITIALIZATION_REQUIRED", "请先完成工作台初始化"), keepAlive, null);
                return;
            }
            writeJson(context, HttpResponseStatus.OK,
                    Collections.<String, Object>singletonMap("question", nodeMaintenance == null ? recovery.question() : nodeMaintenance.recoveryQuestion()), keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/security/reset".equals(path)) {
            Optional<Session> session = requireMutationSession(context, request, keepAlive);
            if (!session.isPresent()) {
                return;
            }
            if (!"READY".equals(config.getInitializationState())) {
                writeJson(context, HttpResponseStatus.CONFLICT,
                        error("INITIALIZATION_REQUIRED", "请先完成工作台初始化"), keepAlive, null);
                return;
            }
            Map<String, String> body = JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() { });
            if (nodeMaintenance == null) {
                recovery.reset(session.get(), body.get("answer"), body.get("newPassword"), body.get("confirmation"));
            } else {
                nodeMaintenance.resetPassword(session.get(), body.get("answer"), body.get("newPassword"), body.get("confirmation"));
            }
            writeEmpty(context, HttpResponseStatus.NO_CONTENT, keepAlive, null);
            return;
        }
        if (HttpMethod.POST.equals(request.method()) && "/api/auth/logout".equals(path)) {
            Optional<Session> session = requireSession(context, request, keepAlive);
            if (!session.isPresent()) {
                return;
            }
            if (!sessions.isValidCsrf(session.get(), request.headers().get("X-CSRF-Token"))) {
                writeJson(context, HttpResponseStatus.FORBIDDEN,
                        error("INVALID_CSRF", "请求校验失败"), keepAlive, null);
                return;
            }
            unlocks.revokeSession(session.get().getToken());
            sessions.logout(session.get().getToken());
            writeEmpty(context, HttpResponseStatus.NO_CONTENT, keepAlive,
                    expiredSessionCookie(isSecureProxy(request)));
            return;
        }
        if (context.channel().attr(NodeEnrollmentServer.OPERATOR).get() == null
                && HttpMethod.GET.equals(request.method()) && serveFrontend(context, path, keepAlive)) {
            return;
        }
        writeJson(context, HttpResponseStatus.NOT_FOUND, error("NOT_FOUND", "请求地址不存在"), keepAlive, null);
    }

    private boolean serveFrontend(ChannelHandlerContext context, String path, boolean keepAlive) throws Exception {
        BrowserAssets.Asset asset = BrowserAssets.load(path, basePath);
        if (asset == null) return false;
        writeBytes(context, HttpResponseStatus.OK, asset.content, asset.type, keepAlive);
        return true;
    }

    private Optional<Session> requireSession(ChannelHandlerContext context, FullHttpRequest request, boolean keepAlive) {
        Optional<Session> session = currentSession(context, request);
        if (!session.isPresent()) {
            writeJson(context, HttpResponseStatus.UNAUTHORIZED,
                    error("AUTH_REQUIRED", "请先登录"), keepAlive, null);
        }
        return session;
    }

    private void openTerminalWebSocket(ChannelHandlerContext context, FullHttpRequest request,
                                       String ticket, int columns, int rows) throws Exception {
        TerminalService.Session session = terminal.open(ticket, columns, rows);
        String location = ("https".equalsIgnoreCase(request.headers().get("X-Forwarded-Proto")) ? "wss://" : "ws://")
                + request.headers().get(HttpHeaderNames.HOST) + request.uri();
        WebSocketServerHandshaker handshaker = new WebSocketServerHandshakerFactory(location, null, true, 1024 * 1024)
                .newHandshaker(request);
        if (handshaker == null) {
            session.close("DISCONNECTED");
            WebSocketServerHandshakerFactory.sendUnsupportedVersionResponse(context.channel());
            return;
        }
        TerminalWebSocketHandler handler = new TerminalWebSocketHandler(session, handshaker);
        context.pipeline().addLast(handler);
        handshaker.handshake(context.channel(), request).addListener(future -> {
            if (!future.isSuccess()) { session.close("DISCONNECTED"); context.close(); }
            else handler.start(context);
        });
    }

    private static final class TerminalWebSocketHandler extends SimpleChannelInboundHandler<WebSocketFrame> {
        private final TerminalService.Session session;
        private final WebSocketServerHandshaker handshaker;
        private TerminalWebSocketHandler(TerminalService.Session session, WebSocketServerHandshaker handshaker) {
            this.session = session; this.handshaker = handshaker;
        }
        private void start(ChannelHandlerContext context) {
            session.streamTo(bytes -> {
                if (context.channel().isActive()) context.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(bytes)));
            }, () -> {
                if (context.channel().isActive()) context.writeAndFlush(new CloseWebSocketFrame(1000, "Shell 已结束"));
            });
        }
        @Override protected void channelRead0(ChannelHandlerContext context, WebSocketFrame frame) throws Exception {
            if (frame instanceof BinaryWebSocketFrame) {
                byte[] bytes = new byte[frame.content().readableBytes()]; frame.content().readBytes(bytes); session.write(bytes); return;
            }
            if (frame instanceof TextWebSocketFrame) {
                String text = ((TextWebSocketFrame) frame).text();
                if (text.startsWith("resize:")) {
                    String[] dimensions = text.substring(7).split("x", 2);
                    if (dimensions.length != 2) throw new IllegalArgumentException("终端尺寸无效");
                    session.resize(Integer.parseInt(dimensions[0]), Integer.parseInt(dimensions[1]));
                }
                return;
            }
            if (frame instanceof PingWebSocketFrame) {
                context.writeAndFlush(new PongWebSocketFrame(frame.content().retain())); return;
            }
            if (frame instanceof CloseWebSocketFrame) {
                session.close("DISCONNECTED"); handshaker.close(context.channel(), ((CloseWebSocketFrame) frame).retain());
            }
        }
        @Override public void handlerRemoved(ChannelHandlerContext context) { session.close("DISCONNECTED"); }
        @Override public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            session.close("DISCONNECTED"); context.close();
        }
    }

    private Optional<Session> requireMutationSession(ChannelHandlerContext context,
                                                     FullHttpRequest request, boolean keepAlive) {
        Optional<Session> session = requireSession(context, request, keepAlive);
        if (!session.isPresent()) {
            return session;
        }
        // The center validates its browser session and CSRF token before the mutual TLS hop.
        if (context.channel().attr(NodeEnrollmentServer.OPERATOR).get() == null
                && !sessions.isValidCsrf(session.get(), request.headers().get("X-CSRF-Token"))) {
            writeJson(context, HttpResponseStatus.FORBIDDEN,
                    error("INVALID_CSRF", "请求校验失败"), keepAlive, null);
            return Optional.empty();
        }
        return session;
    }

    private Optional<Session> requireRiskOperation(ChannelHandlerContext context, FullHttpRequest request,
                                                   boolean keepAlive, CapabilityKey capability) {
        Optional<Session> session = requireMutationSession(context, request, keepAlive);
        if (!session.isPresent()) {
            return session;
        }
        String window = request.headers().get(NodeRoutePolicy.WINDOW_HEADER);
        String token = request.headers().get(NodeRoutePolicy.UNLOCK_HEADER);
        if (nodeMaintenance == null) {
            riskOperations.require(session.get(), window, token, capability);
        } else {
            if (!nodeMaintenance.isUnlocked(session.get(), window, token)) {
                throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先输入二级密码启用运维功能");
            }
            CapabilityDecision decision = capabilities.decision(capability);
            if (!decision.isAvailable()) throw new RiskOperationDeniedException(decision.getReasonCode(), decision.getReason());
        }
        return session;
    }

    private void routeNodeDatabaseUpgrade(ChannelHandlerContext context, FullHttpRequest request,
                                          QueryStringDecoder decoder, String path, boolean keepAlive) throws IOException {
        String method = request.method().name();
        Optional<Session> session;
        if ("GET".equals(method)) session = requireSession(context, request, keepAlive);
        else if (path.endsWith("/cancel")) session = requireMutationSession(context, request, keepAlive);
        else session = requireRiskOperation(context, request, keepAlive, CapabilityKey.DB_UPDATE);
        if (!session.isPresent()) return;
        String window = request.headers().get(NodeRoutePolicy.WINDOW_HEADER);
        String token = request.headers().get(NodeRoutePolicy.UNLOCK_HEADER);
        int size = request.content().readableBytes();
        if (NodeRoutePolicy.isDatabaseUpgradeChunk(method, path)) {
            if (size <= 0 || size > NodeRoutePolicy.UPGRADE_CHUNK_BYTES
                    || !"application/octet-stream".equalsIgnoreCase(request.headers().get(HttpHeaderNames.CONTENT_TYPE))) {
                throw new IllegalArgumentException("升级文件分片无效");
            }
        }
        byte[] body = new byte[size];
        request.content().getBytes(request.content().readerIndex(), body);
        JsonNode result = nodeMaintenance.databaseUpgrade(session.get(), window, token, method, path,
                decoder.rawQuery().isEmpty() ? null : decoder.rawQuery(), body);
        if (NodeRoutePolicy.isDatabaseUpgradeLog(path)) {
            writeFileDownload(context, nodeMaintenance.databaseUpgradeLog(result, path.endsWith("/failures")),
                    "text/plain; charset=UTF-8", keepAlive, true);
        } else {
            writeJson(context, HttpResponseStatus.OK, result, keepAlive, null);
        }
    }

    private void routeNodePackageUpgrade(ChannelHandlerContext context, FullHttpRequest request,
                                         QueryStringDecoder decoder, String path, boolean keepAlive) throws Exception {
        String method = request.method().name();
        String root = NodeRoutePolicy.PACKAGES;
        Optional<Session> session;
        if (NodeRoutePolicy.isPackageVersion(path)) {
            String kind = requiredQueryParameter(decoder.parameters(), "kind", "程序包类型不能为空");
            session = requireRiskOperation(context, request, keepAlive, packageCapability(kind));
        } else if (NodeRoutePolicy.INJECTED_WAR.equals(path)) {
            session = requireRiskOperation(context, request, keepAlive, CapabilityKey.PACKAGE_INJECT);
        } else if ("GET".equals(method)) {
            session = requireSession(context, request, keepAlive);
        } else if (path.endsWith("/cancel")) {
            session = requireMutationSession(context, request, keepAlive);
        } else {
            String kind;
            if (path.equals(root + "/upload/init") || path.endsWith("/rollback") || path.endsWith("/recover")) {
                kind = nullableString(readObjectBody(request).get("kind"));
            } else if (path.startsWith(root + "/upload/")) {
                kind = requiredQueryParameter(decoder.parameters(), "kind", "程序包类型不能为空");
            } else {
                kind = path.substring(root.length() + 1, path.length() - "/start".length());
            }
            session = requireRiskOperation(context, request, keepAlive, packageCapability(kind));
        }
        if (!session.isPresent()) return;
        int size = request.content().readableBytes();
        if (NodeRoutePolicy.isUpgradeChunk(method, path)) {
            if (size <= 0 || size > NodeRoutePolicy.UPGRADE_CHUNK_BYTES
                    || !"application/octet-stream".equalsIgnoreCase(request.headers().get(HttpHeaderNames.CONTENT_TYPE))) {
                throw new IllegalArgumentException("程序包分片无效");
            }
        }
        byte[] body = new byte[size];
        request.content().getBytes(request.content().readerIndex(), body);
        if (path.endsWith("/start") || path.endsWith("/recover")) {
            Map<String,Object> mutation=readObjectBody(request);
            mutation.remove("batchId");
            String origin=request.headers().get(NodeRoutePolicy.PACKAGE_BATCH_HEADER);
            if(origin!=null && context.channel().attr(NodeEnrollmentServer.OPERATOR).get()!=null) {
                if(!origin.matches(NodeRoutePolicy.SCHEDULED_BACKUP_ID)) throw new IllegalArgumentException("批次编号无效");
                mutation.put("batchId",origin);
            }
            body=JSON.writeValueAsBytes(mutation);
        }
        JsonNode result = nodeMaintenance.packageUpgrade(session.get(), request.headers().get(NodeRoutePolicy.WINDOW_HEADER),
                request.headers().get(NodeRoutePolicy.UNLOCK_HEADER), method, path,
                decoder.rawQuery().isEmpty() ? null : decoder.rawQuery(), body);
        if (NodeRoutePolicy.isPackageVersion(path)) {
            String kind = requiredQueryParameter(decoder.parameters(), "kind", "程序包类型不能为空");
            writeFileDownload(context, nodeMaintenance.retainedPackage(result, kind), "application/octet-stream", keepAlive,
                    true, () -> {}, result.path("identity").asText(), result.path("name").asText());
        } else if (NodeRoutePolicy.isPackageArtifact(path)) {
            boolean injected = NodeRoutePolicy.INJECTED_WAR.equals(path);
            String identity = injected ? result.path("identity").asText("") : null;
            writeFileDownload(context, nodeMaintenance.packageArtifact(result, injected),
                    injected ? "application/java-archive" : "text/plain; charset=UTF-8", keepAlive, true, () -> { }, identity);
        } else {
            writeJson(context, HttpResponseStatus.OK, result, keepAlive, null);
        }
    }

    private Optional<Session> currentSession(ChannelHandlerContext context, FullHttpRequest request) {
        Session operator = context.channel().attr(NodeEnrollmentServer.OPERATOR).get();
        if (operator != null) return Optional.of(operator);
        if (sessions == null) return Optional.empty();
        String cookieHeader = request.headers().get(HttpHeaderNames.COOKIE);
        if (cookieHeader == null) {
            return Optional.empty();
        }
        Set<Cookie> cookies = ServerCookieDecoder.STRICT.decode(cookieHeader);
        for (Cookie cookie : cookies) {
            if (sessionCookieName.equals(cookie.name())) {
                return sessions.find(cookie.value());
            }
        }
        return Optional.empty();
    }

    private static String firstQueryParameter(Map<String, List<String>> parameters, String name) {
        List<String> values = parameters.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static String requiredQueryParameter(Map<String, List<String>> parameters, String name, String message) {
        String value = firstQueryParameter(parameters, name);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(message);
        return value;
    }

    private static String nullableString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String requiredHeader(FullHttpRequest request, String name, String message) {
        String value = request.headers().get(name);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(message);
        return value.trim();
    }

    private static long parseLong(String value, long defaultValue, String message) {
        if (value == null || value.trim().isEmpty()) return defaultValue;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(message);
        }
    }

    private static int requiredInt(Map<String, Object> body, String name, String message) {
        Object value = body.get(name);
        if (value instanceof Number) return ((Number) value).intValue();
        throw new IllegalArgumentException(message);
    }

    private static double requiredDouble(Map<String, Object> body, String name, String message) {
        Object value = body.get(name);
        if (value instanceof Number) return ((Number) value).doubleValue();
        throw new IllegalArgumentException(message);
    }

    private static Integer nullableInt(Object value) {
        if (value == null || "".equals(value)) return null;
        if (value instanceof Number) return ((Number) value).intValue();
        try { return Integer.valueOf(String.valueOf(value)); }
        catch (NumberFormatException exception) { throw new IllegalArgumentException("数值格式无效"); }
    }

    private static Map<String, Object> readObjectBody(FullHttpRequest request) throws Exception {
        if (!request.content().isReadable()) return Collections.emptyMap();
        return JSON.readValue(request.content().toString(StandardCharsets.UTF_8),
                new TypeReference<Map<String, Object>>() { });
    }

    private static CapabilityKey packageCapability(String rawKind) {
        String kind = rawKind == null ? "" : rawKind.trim().toUpperCase(java.util.Locale.ROOT);
        if ("FRONTEND".equals(kind)) return CapabilityKey.PACKAGE_FRONTEND;
        if ("WAR".equals(kind)) return CapabilityKey.PACKAGE_WAR;
        if ("INTERFACE".equals(kind)) return CapabilityKey.PACKAGE_INTERFACE;
        if ("INJECT".equals(kind)) return CapabilityKey.PACKAGE_INJECT;
        throw new IllegalArgumentException("程序包类型无效");
    }

    private static ExecutionRecordFilter recordFilter(QueryStringDecoder decoder) {
        Map<String, List<String>> values = decoder.parameters();
        return new ExecutionRecordFilter(firstQueryParameter(values, "from"), firstQueryParameter(values, "to"),
                firstQueryParameter(values, "module"), firstQueryParameter(values, "operation"),
                firstQueryParameter(values, "result"), firstQueryParameter(values, "executor"),
                firstQueryParameter(values, "keyword"),
                (int) parseLong(firstQueryParameter(values, "page"), 1L, "页码无效"),
                (int) parseLong(firstQueryParameter(values, "pageSize"), 50L, "每页数量无效"));
    }

    private boolean belongsToBasePath(String path) {
        return basePath.isEmpty() || path.equals(basePath) || path.startsWith(basePath + "/");
    }

    private String stripBasePath(String path) {
        String stripped = basePath.isEmpty() ? path : path.substring(basePath.length());
        return stripped.isEmpty() ? "/" : stripped;
    }

    private String sessionCookie(String token, boolean secure) {
        return sessionCookieName + "=" + token + "; Path=" + cookiePath()
                + "; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : "");
    }

    private String expiredSessionCookie(boolean secure) {
        return sessionCookieName + "=; Path=" + cookiePath()
                + "; Max-Age=0; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : "");
    }

    private static boolean isSecureProxy(FullHttpRequest request) {
        String value = request.headers().get("X-Forwarded-Proto");
        if (value == null) return false;
        int comma = value.indexOf(',');
        return "https".equalsIgnoreCase((comma < 0 ? value : value.substring(0, comma)).trim());
    }

    private String cookiePath() {
        return basePath.isEmpty() ? "/" : basePath;
    }

    private static Map<String, Object> error(String code, String message) {
        return error(code, message, false);
    }

    private static Map<String, Object> error(String code, String message, boolean retryable) {
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("code", code);
        details.put("message", message);
        details.put("retryable", retryable);
        return Collections.<String, Object>singletonMap("error", details);
    }

    private static void writeJson(ChannelHandlerContext context, HttpResponseStatus status, Object body,
                                  boolean keepAlive, String setCookie) {
        UsageRequestTracker.responseBody(body);
        try {
            byte[] bytes = JSON.writeValueAsBytes(body);
            ByteBuf content = Unpooled.wrappedBuffer(bytes);
            FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, content);
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
            finishResponse(context, response, keepAlive, setCookie);
        } catch (Exception exception) {
            context.close();
        }
    }

    private static void writeEmpty(ChannelHandlerContext context, HttpResponseStatus status,
                                   boolean keepAlive, String setCookie) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.EMPTY_BUFFER);
        finishResponse(context, response, keepAlive, setCookie);
    }

    private static void writeBytes(ChannelHandlerContext context, HttpResponseStatus status, byte[] bytes,
                                   String contentType, boolean keepAlive) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        finishResponse(context, response, keepAlive, null);
    }

    private static void writeDownload(ChannelHandlerContext context, byte[] bytes, String contentType,
                                      String fileName, boolean keepAlive) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(bytes));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        response.headers().set(HttpHeaderNames.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"");
        finishResponse(context, response, keepAlive, null);
    }

    private static void writeFileDownload(ChannelHandlerContext context, Path file, String contentType,
                                          boolean keepAlive) {
        writeFileDownload(context, file, contentType, keepAlive, false);
    }

    private static void writeFileDownload(ChannelHandlerContext context, final Path file, String contentType,
                                          boolean keepAlive, boolean noFollow) {
        writeFileDownload(context, file, contentType, keepAlive, noFollow, () -> { });
    }

    private static void writeFileDownload(ChannelHandlerContext context, final Path file, String contentType,
                                          boolean keepAlive, boolean noFollow, Runnable completionAction) {
        writeFileDownload(context, file, contentType, keepAlive, noFollow, completionAction, null);
    }

    private static void writeFileDownload(ChannelHandlerContext context, final Path file, String contentType,
                                          boolean keepAlive, boolean noFollow, Runnable completionAction,
                                          String packageIdentity) {
        writeFileDownload(context, file, contentType, keepAlive, noFollow, completionAction, packageIdentity, null);
    }

    private static void writeFileDownload(ChannelHandlerContext context, Path file, String contentType,
                                          boolean keepAlive, boolean noFollow, Runnable completionAction,
                                          String packageIdentity, String downloadName) {
        FileChannel input;
        try {
            input = noFollow ? FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
                    : FileChannel.open(file, StandardOpenOption.READ);
        } catch (IOException failure) {
            throw new IllegalArgumentException("文件下载失败：" + failure.getMessage());
        }
        try {
            long length = input.size();
            if (packageIdentity != null && !packageIdentity.equals(PackageUpgradeService.artifactIdentity(file))) {
                throw new IOException("注入后的 WAR 已更新，请重新下载");
            }
            DefaultHttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, length);
            response.headers().set(HttpHeaderNames.CONTENT_DISPOSITION,
                    downloadName == null ? "attachment; filename=\"" + safeDownloadName(file.getFileName().toString()) + "\""
                    : "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(safeDownloadName(downloadName), "UTF-8").replace("+", "%20"));
            response.headers().set("X-Content-Type-Options", "nosniff");
            response.headers().set("X-Frame-Options", "DENY");
            response.headers().set("Cache-Control", "no-store");
            addSecurityHeaders(response);
            if (keepAlive) response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            context.write(response);
            ChannelFuture completion;
            if (context.pipeline().get(io.netty.handler.ssl.SslHandler.class) != null) {
                completion = context.writeAndFlush(new io.netty.handler.codec.http.HttpChunkedInput(
                        new io.netty.handler.stream.ChunkedNioFile(input, 0, length, 8192)));
                UsageRequestTracker.fileResponse(completion, 200, file.getFileName().toString(), length);
            } else {
                ChannelFuture transferred = context.write(new io.netty.channel.DefaultFileRegion(input, 0, length));
                UsageRequestTracker.fileResponse(transferred, 200, file.getFileName().toString(), length);
                completion = context.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
            }
            completion.addListener(future -> {
                try { input.close(); }
                finally {
                    completionAction.run();
                    if (!future.isSuccess()) context.close();
                }
            });
            if (!keepAlive) completion.addListener(io.netty.channel.ChannelFutureListener.CLOSE);
        } catch (Exception exception) {
            try { input.close(); }
            catch (IOException closeFailure) { exception.addSuppressed(closeFailure); }
            throw new IllegalArgumentException("文件下载失败：" + exception.getMessage());
        }
    }

    private static String backupDownloadKey(FullHttpRequest request, String path, Session session, String window, String token) {
        String id = request.headers().get(NodeRoutePolicy.BACKUP_DOWNLOAD_HEADER);
        if (id == null) return null;
        if (!id.matches(NodeRoutePolicy.BACKUP_DOWNLOAD_ID)) throw new IllegalArgumentException("下载标识无效");
        return session.getToken() + ":" + window + ":" + token + ":" + id + ":" + path;
    }

    private static String safeDownloadName(String fileName) {
        return fileName.replace("\\", "_").replace("/", "_").replace("\"", "_")
                .replace("\r", "_").replace("\n", "_");
    }

    private static void finishResponse(ChannelHandlerContext context, FullHttpResponse response,
                                       boolean keepAlive, String setCookie) {
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes());
        response.headers().set("X-Content-Type-Options", "nosniff");
        response.headers().set("X-Frame-Options", "DENY");
        response.headers().set("Cache-Control", "no-store");
        addSecurityHeaders(response);
        if (setCookie != null) {
            response.headers().set(HttpHeaderNames.SET_COOKIE, setCookie);
        }
        if (keepAlive) response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        int bytes = response.content().readableBytes();
        ChannelFuture sent = context.writeAndFlush(response);
        UsageRequestTracker.response(sent, response.status().code(), bytes);
        if (!keepAlive) sent.addListener(io.netty.channel.ChannelFutureListener.CLOSE);
    }

    private static void addSecurityHeaders(HttpResponse response) {
        response.headers().set("Content-Security-Policy",
                "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                        + "img-src 'self' data:; font-src 'self'; connect-src 'self' ws: wss:; "
                        + "object-src 'none'; base-uri 'self'; frame-ancestors 'none'");
        response.headers().set("Referrer-Policy", "no-referrer");
        response.headers().set("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
    }
}
