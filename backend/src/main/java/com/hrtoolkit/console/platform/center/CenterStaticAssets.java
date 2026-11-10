package com.hrtoolkit.console.platform.center;

import java.util.Objects;
import java.util.Locale;
import java.io.*;
import java.nio.charset.StandardCharsets;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.*;

/** Classpath-only browser assets; never opens a host filesystem path. */
public final class CenterStaticAssets {
    final ClassLoader loader;
    final String root;
    public CenterStaticAssets(ClassLoader loader, String root) {
        this.loader = Objects.requireNonNull(loader, "loader");
        this.root = Objects.requireNonNull(root, "root");
        if (!root.matches("[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*")) throw new IllegalArgumentException("Invalid asset root");
    }

    FullHttpResponse serve(String path, boolean head, String basePath) {
        String relative = path.substring(1);
        boolean spa = relative.isEmpty() || (!relative.startsWith("assets/")
                && relative.lastIndexOf('.') < relative.lastIndexOf('/') + 1);
        if (spa) relative = "index.html";
        String type = contentType(relative);
        if (type == null) return CenterRoutes.error(404, "NOT_FOUND", "资源不存在");
        try (InputStream in = loader.getResourceAsStream(root + "/" + relative)) {
            if (in == null) return CenterRoutes.error(404, "NOT_FOUND", "资源不存在");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192]; int n;
            while ((n = in.read(buffer)) != -1) {
                if (bytes.size() + n > 16 * 1024 * 1024) return CenterRoutes.error(500, "ASSET_TOO_LARGE", "静态资源过大");
                bytes.write(buffer, 0, n);
            }
            byte[] content = bytes.toByteArray();
            if (relative.equals("index.html")) content = prepareIndex(content, basePath);
            FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                    head ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(content));
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, type);
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.length);
            return response;
        } catch (IOException failure) { return CenterRoutes.error(500, "ASSET_UNAVAILABLE", "静态资源读取失败"); }
    }

    private static byte[] prepareIndex(byte[] source, String basePath) {
        String html = new String(source, StandardCharsets.UTF_8);
        String runtimeBase = basePath + "/";
        if (html.contains("<base href=\"/\"")) {
            html = html.replace("<base href=\"/\"", "<base href=\"" + runtimeBase + "\"");
        } else {
            html = html.replace("<head>", "<head>\n    <base href=\"" + runtimeBase + "\" />");
        }
        return html.getBytes(StandardCharsets.UTF_8);
    }

    private static String contentType(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) return "text/html; charset=UTF-8";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript; charset=UTF-8";
        if (lower.endsWith(".css")) return "text/css; charset=UTF-8";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".woff")) return "font/woff";
        if (lower.endsWith(".ttf")) return "font/ttf";
        return null;
    }
}
