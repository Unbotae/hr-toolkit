package com.hrtoolkit.console.bootstrap;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

final class ReleaseRole {
    private ReleaseRole() {
    }

    static String read() throws IOException {
        InputStream resource = ReleaseRole.class.getResourceAsStream("/META-INF/hr-toolkit-runtime-role");
        if (resource == null) return null;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resource, StandardCharsets.US_ASCII))) {
            String role = reader.readLine();
            if (!("center".equals(role) || "node".equals(role)) || reader.readLine() != null) {
                throw new IOException("invalid release role marker");
            }
            return role;
        }
    }
}
