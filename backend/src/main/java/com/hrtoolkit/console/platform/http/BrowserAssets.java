package com.hrtoolkit.console.platform.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

final class BrowserAssets {
    private BrowserAssets() {
    }

    static Asset load(String path, String basePath) throws IOException {
        if (path.contains("..")) return null;
        String relative = path.startsWith("/") ? path.substring(1) : path;
        String resource = relative.isEmpty() || relative.indexOf('.') < 0 ? "web/index.html" : "web/" + relative;
        try (InputStream stream = BrowserAssets.class.getClassLoader().getResourceAsStream(resource)) {
            if (stream == null) return null;
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) >= 0) output.write(buffer, 0, read);
            byte[] content = output.toByteArray();
            if (resource.endsWith("index.html")) content = prepareIndex(content, basePath);
            return new Asset(content, contentType(resource));
        }
    }

    private static byte[] prepareIndex(byte[] source, String basePath) {
        String html = new String(source, StandardCharsets.UTF_8);
        String runtimeBase = basePath.isEmpty() ? "/" : basePath + "/";
        if (html.contains("<base href=\"/\"")) {
            html = html.replace("<base href=\"/\"", "<base href=\"" + runtimeBase + "\"");
        } else {
            html = html.replace("<head>", "<head>\n    <base href=\"" + runtimeBase + "\" />");
        }
        return html.replace("src=\"/assets/", "src=\"" + runtimeBase + "assets/")
                .replace("href=\"/assets/", "href=\"" + runtimeBase + "assets/").getBytes(StandardCharsets.UTF_8);
    }

    private static String contentType(String resource) {
        if (resource.endsWith(".html")) return "text/html; charset=UTF-8";
        if (resource.endsWith(".css")) return "text/css; charset=UTF-8";
        if (resource.endsWith(".js")) return "text/javascript; charset=UTF-8";
        if (resource.endsWith(".svg")) return "image/svg+xml";
        if (resource.endsWith(".png")) return "image/png";
        if (resource.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    static final class Asset {
        final byte[] content;
        final String type;

        Asset(byte[] content, String type) {
            this.content = content;
            this.type = type;
        }
    }
}
