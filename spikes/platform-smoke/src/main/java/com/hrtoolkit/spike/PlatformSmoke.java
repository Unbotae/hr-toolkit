package com.hrtoolkit.spike;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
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
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.util.CharsetUtil;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

public final class PlatformSmoke {
    private PlatformSmoke() {
    }

    public static String sqliteRoundTrip(Path database, String operationId, String status) throws Exception {
        Class.forName("org.sqlite.JDBC");
        String url = "jdbc:sqlite:" + database.toAbsolutePath();
        try (Connection connection = DriverManager.getConnection(url)) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(
                    "create table if not exists operations (operation_id varchar(128) primary key, status varchar(32) not null)"
                );
            }
            try (PreparedStatement delete = connection.prepareStatement(
                "delete from operations where operation_id = ?"
            )) {
                delete.setString(1, operationId);
                delete.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                "insert into operations(operation_id, status) values (?, ?)"
            )) {
                insert.setString(1, operationId);
                insert.setString(2, status);
                insert.executeUpdate();
            }
            try (PreparedStatement select = connection.prepareStatement(
                "select status from operations where operation_id = ?"
            )) {
                select.setString(1, operationId);
                try (ResultSet resultSet = select.executeQuery()) {
                    if (!resultSet.next()) {
                        throw new IllegalStateException("operation row missing after insert");
                    }
                    return resultSet.getString(1);
                }
            }
        }
    }

    public static ServerHandle startServer(int requestedPort) throws InterruptedException {
        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup workers = new NioEventLoopGroup(1);
        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(boss, workers)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        channel.pipeline().addLast(new HttpServerCodec());
                        channel.pipeline().addLast(new HttpObjectAggregator(1024 * 1024));
                        channel.pipeline().addLast(new RequestHandler());
                    }
                })
                .childOption(ChannelOption.TCP_NODELAY, true);

            Channel channel = bootstrap.bind("127.0.0.1", requestedPort).sync().channel();
            return new ServerHandle(channel, boss, workers);
        } catch (RuntimeException | InterruptedException error) {
            boss.shutdownGracefully();
            workers.shutdownGracefully();
            throw error;
        }
    }

    private static final class RequestHandler extends SimpleChannelInboundHandler<Object> {
        private WebSocketServerHandshaker handshaker;

        @Override
        protected void channelRead0(ChannelHandlerContext context, Object message) {
            if (message instanceof FullHttpRequest) {
                handleHttp(context, (FullHttpRequest) message);
                return;
            }
            if (message instanceof TextWebSocketFrame) {
                TextWebSocketFrame text = (TextWebSocketFrame) message;
                context.writeAndFlush(new TextWebSocketFrame(text.text()));
                return;
            }
            if (message instanceof WebSocketFrame) {
                ((WebSocketFrame) message).release();
            }
        }

        private void handleHttp(ChannelHandlerContext context, FullHttpRequest request) {
            if ("/ws".equals(request.uri())) {
                WebSocketServerHandshakerFactory factory = new WebSocketServerHandshakerFactory(
                    "ws://127.0.0.1/ws",
                    null,
                    true
                );
                handshaker = factory.newHandshaker(request);
                if (handshaker == null) {
                    WebSocketServerHandshakerFactory.sendUnsupportedVersionResponse(context.channel());
                } else {
                    handshaker.handshake(context.channel(), request);
                }
                return;
            }

            if ("/health".equals(request.uri())) {
                ByteBuf body = Unpooled.copiedBuffer("ok\n", CharsetUtil.UTF_8);
                FullHttpResponse response = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1,
                    HttpResponseStatus.OK,
                    body
                );
                response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
                response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.readableBytes());
                writeResponse(context, request, response);
                return;
            }

            FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.NOT_FOUND
            );
            response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
            writeResponse(context, request, response);
        }

        private void writeResponse(
            ChannelHandlerContext context,
            FullHttpRequest request,
            FullHttpResponse response
        ) {
            boolean keepAlive = HttpUtil.isKeepAlive(request);
            if (keepAlive) {
                response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            }
            ChannelFuture future = context.writeAndFlush(response);
            if (!keepAlive) {
                future.addListener(ChannelFutureListener.CLOSE);
            }
        }
    }

    public static final class ServerHandle implements AutoCloseable {
        private final Channel channel;
        private final EventLoopGroup boss;
        private final EventLoopGroup workers;

        private ServerHandle(Channel channel, EventLoopGroup boss, EventLoopGroup workers) {
            this.channel = channel;
            this.boss = boss;
            this.workers = workers;
        }

        public int port() {
            return ((java.net.InetSocketAddress) channel.localAddress()).getPort();
        }

        @Override
        public void close() throws InterruptedException {
            channel.close().sync();
            boss.shutdownGracefully().sync();
            workers.shutdownGracefully().sync();
        }
    }
}
