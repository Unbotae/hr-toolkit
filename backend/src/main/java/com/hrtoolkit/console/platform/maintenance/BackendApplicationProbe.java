package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Checks the existing HR readiness endpoint directly on its local Tomcat listener. */
public final class BackendApplicationProbe {
    private BackendApplicationProbe() { }

    public static boolean tomcatReady(int port) {
        if (port < 1 || port > 65535) return false;
        HttpURLConnection connection = null;
        try {
            String origin = "http://127.0.0.1:" + port;
            connection = (HttpURLConnection) new URL(origin + "/longshine/api/Com/GetCustTag")
                    .openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(3000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Referer", origin + "/longshine/login.html");
            connection.setRequestProperty("Accept", "text/plain, */*");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(0);
            connection.getOutputStream().close();
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return false;
            String contentType = connection.getContentType();
            if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html")) return false;
            try (InputStream response = connection.getInputStream()) {
                byte[] bytes = new byte[512];
                int length = 0;
                int count;
                while (length < bytes.length && (count = response.read(bytes, length, bytes.length - length)) > 0) {
                    length += count;
                }
                String body = new String(bytes, 0, length, StandardCharsets.UTF_8).trim();
                // Registration URLs and customer tags are valid; HTML and JSON envelopes are not.
                return !body.isEmpty() && !body.startsWith("{") && !body.startsWith("[") && !body.startsWith("<");
            }
        } catch (IOException | IllegalArgumentException unavailable) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }
}
