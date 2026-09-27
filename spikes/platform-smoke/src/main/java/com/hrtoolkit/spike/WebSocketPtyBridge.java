package com.hrtoolkit.spike;

import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.WinSize;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class WebSocketPtyBridge implements AutoCloseable {
    private static final long DEFAULT_IDLE_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(10L);

    private final long idleTimeoutMillis;
    private final AtomicInteger activeSessions = new AtomicInteger();
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    public WebSocketPtyBridge() {
        this(DEFAULT_IDLE_TIMEOUT_MILLIS);
    }

    WebSocketPtyBridge(long idleTimeoutMillis) {
        if (idleTimeoutMillis <= 0L) {
            throw new IllegalArgumentException("Idle timeout must be positive");
        }
        this.idleTimeoutMillis = idleTimeoutMillis;
    }

    int activeSessionCount() {
        return activeSessions.get();
    }

    public int start() throws Exception {
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup(1);
        serverChannel = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 16)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        channel.pipeline().addLast(new HttpServerCodec());
                        channel.pipeline().addLast(new HttpObjectAggregator(65536));
                        channel.pipeline().addLast(new WebSocketServerProtocolHandler("/terminal", null, true));
                        channel.pipeline().addLast(new TerminalHandler());
                    }
                })
                .bind("127.0.0.1", 0)
                .sync()
                .channel();
        return ((java.net.InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    @Override
    public void close() throws Exception {
        if (serverChannel != null) {
            serverChannel.close().sync();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully().sync();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully().sync();
        }
    }

    private final class TerminalHandler extends SimpleChannelInboundHandler<WebSocketFrame> {
        private PtyProcess process;
        private OutputStream processInput;
        private Thread outputReader;
        private ScheduledFuture<?> idleTimeout;
        private boolean sessionRegistered;

        @Override
        public void userEventTriggered(ChannelHandlerContext context, Object event) throws Exception {
            if (event == WebSocketServerProtocolHandler.ServerHandshakeStateEvent.HANDSHAKE_COMPLETE) {
                startProcess(context);
                resetIdleTimeout(context);
                return;
            }
            super.userEventTriggered(context, event);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext context, WebSocketFrame frame) throws Exception {
            resetIdleTimeout(context);
            if (frame instanceof BinaryWebSocketFrame) {
                byte[] bytes = new byte[frame.content().readableBytes()];
                frame.content().readBytes(bytes);
                processInput.write(bytes);
                processInput.flush();
                return;
            }
            if (frame instanceof TextWebSocketFrame) {
                resize(((TextWebSocketFrame) frame).text());
                return;
            }
            if (frame instanceof PingWebSocketFrame) {
                context.writeAndFlush(new PongWebSocketFrame(frame.content().retain()));
                return;
            }
            if (frame instanceof CloseWebSocketFrame) {
                closeProcess();
                context.close();
            }
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext context) {
            closeProcess();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            closeProcess();
            context.close();
        }

        private void startProcess(final ChannelHandlerContext context) throws Exception {
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            String[] command = windows
                    ? new String[] {"cmd.exe", "/Q"}
                    : new String[] {"/bin/sh", "-i"};
            Map<String, String> environment = new HashMap<String, String>(System.getenv());
            environment.put("TERM", "xterm-256color");
            process = new PtyProcessBuilder(command)
                    .setEnvironment(environment)
                    .setDirectory(new File(".").getCanonicalPath())
                    .setInitialColumns(120)
                    .setInitialRows(32)
                    .setRedirectErrorStream(true)
                    .start();
            processInput = process.getOutputStream();
            activeSessions.incrementAndGet();
            sessionRegistered = true;
            outputReader = new Thread(new Runnable() {
                @Override
                public void run() {
                    copyOutput(context);
                }
            }, "websocket-pty-output");
            outputReader.setDaemon(true);
            outputReader.start();
        }

        private void resetIdleTimeout(final ChannelHandlerContext context) {
            if (idleTimeout != null) {
                idleTimeout.cancel(false);
            }
            idleTimeout = context.executor().schedule(new Runnable() {
                @Override
                public void run() {
                    closeProcess();
                    context.close();
                }
            }, idleTimeoutMillis, TimeUnit.MILLISECONDS);
        }

        private void resize(String message) throws Exception {
            if (!message.startsWith("resize:")) {
                return;
            }
            String[] dimensions = message.substring("resize:".length()).split("x", 2);
            if (dimensions.length != 2) {
                throw new IllegalArgumentException("Invalid resize message");
            }
            int columns = Integer.parseInt(dimensions[0]);
            int rows = Integer.parseInt(dimensions[1]);
            if (columns < 20 || columns > 500 || rows < 5 || rows > 200) {
                throw new IllegalArgumentException("Terminal size is outside allowed bounds");
            }
            process.setWinSize(new WinSize(columns, rows));
        }

        private void copyOutput(ChannelHandlerContext context) {
            try {
                InputStream output = process.getInputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = output.read(buffer)) >= 0) {
                    if (read > 0 && context.channel().isActive()) {
                        context.writeAndFlush(new BinaryWebSocketFrame(
                                Unpooled.copiedBuffer(buffer, 0, read)));
                    }
                }
            } catch (Exception error) {
                if (context.channel().isActive()) {
                    context.close();
                }
            }
        }

        private synchronized void closeProcess() {
            if (idleTimeout != null) {
                idleTimeout.cancel(false);
                idleTimeout = null;
            }
            if (process != null) {
                process.destroy();
                process = null;
            }
            if (sessionRegistered) {
                activeSessions.decrementAndGet();
                sessionRegistered = false;
            }
        }
    }
}
