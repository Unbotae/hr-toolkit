package com.hrtoolkit.console.features.packages;

import com.hrtoolkit.console.features.middleware.MiddlewareRuntime;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Checks the files the HR login loader actually consumes, without executing JavaScript. */
public final class FrontendReleaseVerifier {
    private static final int MAX_TEXT = 4 * 1024 * 1024;
    private static final Pattern ATTRIBUTE = Pattern.compile("(?is)\\b([\\w:-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    private static final Pattern CSS_URL = Pattern.compile("(?i)url\\(\\s*['\"]?([^)'\"]+)['\"]?\\s*\\)|@import\\s+['\"]([^'\"]+)['\"]");
    private static final Pattern IMAGE_FALLBACK = Pattern.compile("(?s)^\\s*(?:this\\.onerror\\s*=\\s*null\\s*;\\s*)?this\\.src\\s*=\\s*(['\"])([^'\"]+)\\1\\s*(?:;\\s*this\\.setAttribute\\(\\s*(['\"])data-fallback\\3\\s*,\\s*(['\"])1\\4\\s*\\))?\\s*;?\\s*$");

    private FrontendReleaseVerifier() { }

    static String customerTag(ToolkitConfig config, MiddlewareRuntime middleware) throws IOException {
        String bound = config.getInitialization().getApplicationConfigPath();
        String home = config.getInitialization().getPaths().getTomcatHome();
        // Standalone unbound file installations have no HR loader/customer to resolve.
        if (blank(bound) && blank(home)) return null;
        if (blank(bound) || blank(home)) throw new IOException("无法核实绑定 HR 的客户标识，请检查应用配置与 Tomcat 目录");
        Integer port = middleware.tomcatStatus(config).getPort();
        return customerTag(port);
    }

    private static String customerTag(Integer port) throws IOException {
        if (port == null || port < 1 || port > 65535) throw new IOException("无法识别绑定 HR 的 HTTP 端口");
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/longshine/api/Com/GetCustTag").openConnection();
        try {
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(3000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Referer", "http://127.0.0.1:" + port + "/login.html");
            connection.setRequestProperty("Accept", "text/plain, */*");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(0);
            connection.getOutputStream().close();
            if (connection.getResponseCode() != 200) throw new IOException("客户标识接口未返回有效结果");
            String type = connection.getContentType();
            if (type != null && type.toLowerCase(Locale.ROOT).contains("text/html"))
                throw new IOException("客户标识接口返回 HTML，无法验证客户皮肤");
            String tag;
            try (InputStream input = connection.getInputStream()) { tag = readText(input, 512).trim(); }
            requireTag(tag);
            return tag;
        } finally { connection.disconnect(); }
    }

    public static Set<Path> verify(Path directory, String customerTag) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Set<Path> checked = new LinkedHashSet<Path>();
        ArrayDeque<Path> pending = new ArrayDeque<Path>();
        Path entry = null;
        Path skinEntry = null;
        for (String name : new String[]{"login.html", "index.html", "home.html"}) {
            if (Files.isRegularFile(root.resolve(name), LinkOption.NOFOLLOW_LINKS)) { entry = root.resolve(name); break; }
        }
        // Older packages sometimes use Index.html; preserve that accepted entry convention.
        if (entry == null) {
            try (java.nio.file.DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
                for (Path child : children) {
                    if (child.getFileName().toString().matches("(?i)(login|index|home)\\.html") && Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) { entry = child; break; }
                }
            }
        }
        if (entry == null) throw new IOException("前端包中未找到入口文件");
        pending.add(entry);
        if (customerTag != null) {
            requireTag(customerTag);
            Path skin = root.resolve("CustStyle").resolve(customerTag).resolve("login.html");
            if (!Files.isRegularFile(skin, LinkOption.NOFOLLOW_LINKS)) throw new IOException("缺少客户皮肤 CustStyle/" + customerTag + "/login.html");
            pending.add(skin);
            skinEntry = skin;
        }
        while (!pending.isEmpty()) {
            Path file = pending.removeFirst();
            if (!checked.add(file)) continue;
            if (checked.size() > 20000) throw new IOException("登录资源依赖数量超出校验上限");
            requireInside(root, file);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(file))
                throw new IOException("缺少或无法读取登录资源 " + root.relativize(file));
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!(name.endsWith(".html") || name.endsWith(".htm") || name.endsWith(".css") || name.endsWith(".js"))) continue;
            String text;
            try (InputStream input = Files.newInputStream(file)) { text = readText(input, MAX_TEXT); }
            String start = text.replaceFirst("^\\uFEFF", "").trim();
            while (start.startsWith("<!--")) {
                int end = start.indexOf("-->");
                if (end < 0) break;
                start = start.substring(end + 3).trim();
            }
            start = start.toLowerCase(Locale.ROOT);
            if (!name.endsWith(".html") && !name.endsWith(".htm") && (start.startsWith("<!doctype html") || start.startsWith("<html")))
                throw new IOException("登录资源返回了 HTML 回退内容 " + root.relativize(file));
            if (name.endsWith(".html") || name.endsWith(".htm")) {
                // Limit attribute parsing to real markup. JavaScript source strings are not HTML resources.
                String markup = text.replaceAll("(?s)<!--.*?-->", "")
                        .replaceAll("(?is)(<script\\b[^>]*>).*?(</script\\s*>)", "$1$2");
                Matcher tags = Pattern.compile("(?is)<(?:script|link|img|source|video|iframe)\\b[^>]*>").matcher(markup);
                while (tags.find()) {
                    Matcher refs = ATTRIBUTE.matcher(tags.group());
                    Map<String, String> attributes = new LinkedHashMap<String, String>();
                    while (refs.find()) {
                        String key = refs.group(1).toLowerCase(Locale.ROOT);
                        if (!attributes.containsKey(key)) attributes.put(key, attributeValue(refs));
                    }
                    // HR injects the skin using document.write into the root login document.
                    Path document = file.equals(skinEntry) ? entry : file;
                    for (String key : new String[]{"src", "href", "poster"}) {
                        String value = attributes.get(key);
                        if (value == null) continue;
                        if ("src".equals(key) && tags.group().regionMatches(true, 0, "<img", 0, 4))
                            addImage(root, document, value, attributes.get("onerror"), pending);
                        else add(root, document, value, pending);
                    }
                }
                Path document = file.equals(skinEntry) ? entry : file;
                Matcher styles = Pattern.compile("(?is)<style\\b[^>]*>(.*?)</style\\s*>").matcher(markup);
                while (styles.find()) addCss(root, document, styles.group(1), pending);
                Matcher attributes = Pattern.compile("(?is)\\bstyle\\s*=\\s*([\"'])(.*?)\\1").matcher(markup);
                while (attributes.find()) addCss(root, document, attributes.group(2), pending);
            }
            if (name.endsWith(".css")) addCss(root, file, text, pending);
        }
        return checked;
    }

    private static void addCss(Path root, Path source, String css, ArrayDeque<Path> pending) throws IOException {
        Matcher refs = CSS_URL.matcher(css.replaceAll("(?s)/\\*.*?\\*/", ""));
        while (refs.find()) add(root, source, refs.group(1) == null ? refs.group(2) : refs.group(1), pending);
    }

    private static void addImage(Path root, Path document, String source, String handler, ArrayDeque<Path> pending) throws IOException {
        Matcher fallback = IMAGE_FALLBACK.matcher(handler == null ? "" : handler);
        if (!fallback.matches()) { add(root, document, source, pending); return; }
        Path primary = localPath(root, document, source);
        if (primary == null) return;
        if (Files.isRegularFile(primary, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(primary)) {
            pending.add(primary);
            return;
        }
        Path alternate = localPath(root, document, fallback.group(2));
        if (alternate == null) throw new IOException("图片备用资源不是可验证的本地路径：" + source);
        pending.add(alternate);
    }

    private static void add(Path root, Path source, String raw, ArrayDeque<Path> pending) throws IOException {
        Path file = localPath(root, source, raw);
        if (file != null) pending.add(file);
    }

    private static Path localPath(Path root, Path source, String raw) throws IOException {
        String value = raw.trim().replace("&amp;", "&");
        if (value.isEmpty() || value.startsWith("#") || value.startsWith("//") || value.matches("(?i)^[a-z][a-z0-9+.-]*:.*")) return null;
        value = value.split("[?#]", 2)[0];
        try { value = java.net.URLDecoder.decode(value.replace("+", "%2B"), "UTF-8"); }
        catch (IllegalArgumentException exception) { throw new IOException("登录资源路径编码无效", exception); }
        if (value.indexOf('\\') >= 0 || value.indexOf('\0') >= 0) throw new IOException("登录资源路径超出允许范围：" + source.getFileName() + " -> " + raw);
        Path file = (value.startsWith("/") ? root.resolve(value.substring(1)) : source.getParent().resolve(value)).normalize();
        requireInside(root, file);
        return file;
    }

    private static void requireInside(Path root, Path file) throws IOException {
        if (!file.startsWith(root)) throw new IOException("登录资源路径超出前端范围");
        for (Path cursor = file; cursor != null && cursor.startsWith(root); cursor = cursor.getParent())
            if (Files.isSymbolicLink(cursor)) throw new IOException("登录资源包含符号链接，无法确认发布范围");
    }

    private static void requireTag(String value) throws IOException {
        if (value == null || !value.matches("[a-zA-Z0-9-]{1,64}")) throw new IOException("客户标识无效或应用尚未就绪，无法确认登录皮肤");
    }
    private static String attributeValue(Matcher matcher) { for (int i = 2; i <= matcher.groupCount(); i++) if (matcher.group(i) != null) return matcher.group(i); return ""; }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static String readText(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) { if (out.size() + count > limit) throw new IOException("登录资源内容超出校验上限"); out.write(buffer, 0, count); }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
