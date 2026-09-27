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
import io.netty.channel.DefaultFileRegion;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMessage;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;

import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class StreamingTransferServer implements AutoCloseable {
    private final String basePath;
    private final Path uploadDirectory;
    private final long maximumBytes;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    public StreamingTransferServer(String basePath, Path uploadDirectory, long maximumBytes) {
        if (basePath == null || !basePath.startsWith("/") || basePath.endsWith("/")) {
            throw new IllegalArgumentException("Base path must start with / and not end with /");
        }
        this.basePath = basePath;
        this.uploadDirectory = uploadDirectory.toAbsolutePath().normalize();
        this.maximumBytes = maximumBytes;
    }

    public int start() throws Exception {
        Files.createDirectories(uploadDirectory);
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup(2);
        serverChannel = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 16)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        channel.pipeline().addLast(new HttpServerCodec());
                        channel.pipeline().addLast(new TransferHandler());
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

    private final class TransferHandler extends SimpleChannelInboundHandler<HttpObject> {
        private FileOutputStream uploadStream;
        private FileChannel uploadChannel;
        private Path partialFile;
        private Path targetFile;
        private long expectedBytes;
        private long receivedBytes;

        @Override
        protected void channelRead0(ChannelHandlerContext context, HttpObject message) throws Exception {
            if (message instanceof HttpRequest) {
                handleRequest(context, (HttpRequest) message);
            }
            if (message instanceof HttpContent && uploadChannel != null) {
                handleContent(context, (HttpContent) message);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) throws Exception {
            cleanupPartial();
            super.channelInactive(context);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext context) {
            cleanupPartial();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            cleanupPartial();
            context.close();
        }

        private void handleRequest(ChannelHandlerContext context, HttpRequest request) throws Exception {
            String uri = request.uri();
            if (HttpMethod.GET.equals(request.method()) && (basePath + "/health").equals(uri)) {
                sendEmpty(context, HttpResponseStatus.OK);
                return;
            }

            String uploadPrefix = basePath + "/api/files/upload/";
            if (HttpMethod.POST.equals(request.method()) && uri.startsWith(uploadPrefix)) {
                beginUpload(context, request, uri.substring(uploadPrefix.length()));
                return;
            }

            String downloadPrefix = basePath + "/api/files/download/";
            if (HttpMethod.GET.equals(request.method()) && uri.startsWith(downloadPrefix)) {
                sendDownload(context, uri.substring(downloadPrefix.length()));
                return;
            }
            sendEmpty(context, HttpResponseStatus.NOT_FOUND);
        }

        private void beginUpload(ChannelHandlerContext context, HttpMessage request, String fileName)
                throws Exception {
            if (!validFileName(fileName)) {
                sendEmpty(context, HttpResponseStatus.BAD_REQUEST);
                return;
            }
            long contentLength = HttpUtil.getContentLength(request, -1L);
            if (contentLength < 0L) {
                sendEmpty(context, HttpResponseStatus.LENGTH_REQUIRED);
                return;
            }
            if (contentLength > maximumBytes) {
                sendEmpty(context, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
                return;
            }
            expectedBytes = contentLength;
            receivedBytes = 0L;
            targetFile = uploadDirectory.resolve(fileName).normalize();
            if (!targetFile.getParent().equals(uploadDirectory)) {
                sendEmpty(context, HttpResponseStatus.BAD_REQUEST);
                return;
            }
            partialFile = uploadDirectory.resolve(fileName + "." + context.channel().id() + ".part");
            uploadStream = new FileOutputStream(partialFile.toFile());
            uploadChannel = uploadStream.getChannel();
        }

        private void handleContent(ChannelHandlerContext context, HttpContent content) throws Exception {
            ByteBuf bytes = content.content();
            int count = bytes.readableBytes();
            receivedBytes += count;
            if (receivedBytes > maximumBytes || receivedBytes > expectedBytes) {
                cleanupPartial();
                sendEmpty(context, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
                return;
            }
            while (bytes.isReadable()) {
                bytes.readBytes(uploadChannel, bytes.readableBytes());
            }
            if (content instanceof LastHttpContent) {
                if (receivedBytes != expectedBytes) {
                    cleanupPartial();
                    sendEmpty(context, HttpResponseStatus.BAD_REQUEST);
                    return;
                }
                uploadChannel.force(true);
                closeUploadStream();
                moveCompletedUpload();
                sendEmpty(context, HttpResponseStatus.CREATED);
            }
        }

        private void moveCompletedUpload() throws Exception {
            try {
                Files.move(partialFile, targetFile,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(partialFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
            }
            partialFile = null;
            targetFile = null;
        }

        private void sendDownload(final ChannelHandlerContext context, String fileName) throws Exception {
            if (!validFileName(fileName)) {
                sendEmpty(context, HttpResponseStatus.BAD_REQUEST);
                return;
            }
            Path file = uploadDirectory.resolve(fileName).normalize();
            if (!file.getParent().equals(uploadDirectory) || !Files.isRegularFile(file)) {
                sendEmpty(context, HttpResponseStatus.NOT_FOUND);
                return;
            }
            final RandomAccessFile input = new RandomAccessFile(file.toFile(), "r");
            long length = input.length();
            HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, length);
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/octet-stream");
            context.write(response);
            ChannelFuture transfer = context.write(new DefaultFileRegion(input.getChannel(), 0L, length));
            transfer.addListener(new ChannelFutureListener() {
                @Override
                public void operationComplete(ChannelFuture future) throws Exception {
                    input.close();
                }
            });
            context.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                    .addListener(ChannelFutureListener.CLOSE);
        }

        private boolean validFileName(String fileName) {
            return fileName != null
                    && !fileName.isEmpty()
                    && !fileName.equals(".")
                    && !fileName.equals("..")
                    && fileName.matches("[A-Za-z0-9._-]+");
        }

        private void sendEmpty(ChannelHandlerContext context, HttpResponseStatus status) {
            FullHttpResponse response = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, status, Unpooled.EMPTY_BUFFER);
            response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            context.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }

        private void cleanupPartial() {
            closeUploadStream();
            if (partialFile != null) {
                try {
                    Files.deleteIfExists(partialFile);
                } catch (Exception ignored) {
                    // Spike cleanup is verified by the caller.
                }
                partialFile = null;
            }
            targetFile = null;
        }

        private void closeUploadStream() {
            if (uploadChannel != null) {
                try {
                    uploadChannel.close();
                } catch (Exception ignored) {
                    // FileOutputStream close below is the final cleanup attempt.
                }
                uploadChannel = null;
            }
            if (uploadStream != null) {
                try {
                    uploadStream.close();
                } catch (Exception ignored) {
                    // Cleanup remains best effort in the spike.
                }
                uploadStream = null;
            }
        }
    }
}
