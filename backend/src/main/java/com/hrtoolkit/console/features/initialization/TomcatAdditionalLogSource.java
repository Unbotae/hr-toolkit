package com.hrtoolkit.console.features.initialization;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;

/** Locates only the running Tomcat explicitly loading this bound supplemental configuration. */
final class TomcatAdditionalLogSource {
    private static final String PREFIX = "tomcat-additional:";
    private final Path proc;
    private final Supplier<String> savedSource;

    TomcatAdditionalLogSource(Path proc, Supplier<String> savedSource) {
        this.proc = proc; this.savedSource = savedSource;
    }

    Path find(Path bound) {
        Path remembered = remembered(bound);
        List<Path> matches = new ArrayList<Path>();
        boolean rememberedProcessChanged = false;
        if (Files.isDirectory(proc)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(proc)) {
                for (Path entry : entries) {
                    if (!entry.getFileName().toString().matches("[0-9]+")) continue;
                    try {
                        byte[] bytes = Files.readAllBytes(entry.resolve("cmdline"));
                        if (bytes.length > 65536) continue;
                        String[] args = new String(bytes, StandardCharsets.UTF_8).split("\u0000");
                        boolean tomcat = false, replacement = false, overrides = false;
                        String base = null, additional = null;
                        for (String arg : args) {
                            if (arg.equals("org.apache.catalina.startup.Bootstrap")) tomcat = true;
                            if (arg.startsWith("-Dcatalina.base=")) base = arg.substring("-Dcatalina.base=".length());
                            if (arg.startsWith("-Dspring.config.location=") || arg.startsWith("--spring.config.location=")) replacement = true;
                            if (arg.startsWith("-Dspring.profiles.") || arg.startsWith("--spring.profiles.")
                                    || arg.startsWith("-Dspring.config.name=") || arg.startsWith("--spring.config.name=")
                                    || arg.startsWith("-Dspring.config.import=") || arg.startsWith("--spring.config.import=")
                                    || arg.startsWith("-Dlogging.") || arg.startsWith("--logging.")) overrides = true;
                            if (arg.startsWith("-Dspring.config.additional-location=")) additional = arg.substring("-Dspring.config.additional-location=".length());
                        }
                        if (!tomcat || base == null || !Paths.get(base).isAbsolute()) continue;
                        Path candidate = candidate(Paths.get(base));
                        boolean associated = !replacement && !overrides && sameLocation(additional, bound);
                        if (remembered != null && remembered.equals(candidate) && !associated) rememberedProcessChanged = true;
                        if (associated && candidate != null && java.util.Arrays.equals(bytes, Files.readAllBytes(entry.resolve("cmdline")))) matches.add(candidate);
                    } catch (IOException | IllegalArgumentException | SecurityException ignored) { }
                }
            } catch (IOException | SecurityException ignored) { }
        }
        if (matches.size() > 1 || rememberedProcessChanged) return null;
        return matches.size() == 1 ? matches.get(0) : remembered;
    }

    private static boolean sameLocation(String raw, Path bound) {
        if (raw == null || raw.contains(",") || raw.contains(";") || raw.startsWith("optional:")) return false;
        try {
            Path location = raw.startsWith("file:") ? Paths.get(URI.create(raw)) : Paths.get(raw);
            if (!location.isAbsolute()) return false;
            Path expected = Files.isDirectory(location) ? location.resolve("application.yml") : location;
            return Files.isSameFile(expected, bound);
        } catch (IOException | IllegalArgumentException | SecurityException exception) { return false; }
    }

    private static Path candidate(Path base) {
        try {
            Path root = base.toRealPath();
            Path value = root.resolve("webapps/longshine/WEB-INF/classes/application.yml").toRealPath();
            return value.startsWith(root.resolve("webapps/longshine")) && Files.isRegularFile(value)
                    && Files.isReadable(value) && Files.size(value) <= 2 * 1024 * 1024 ? value : null;
        } catch (IOException | SecurityException exception) { return null; }
    }

    private Path remembered(Path bound) {
        String value = savedSource.get();
        if (value == null || !value.startsWith(PREFIX)) return null;
        try {
            String[] parts = value.substring(PREFIX.length()).split(":", -1);
            if (parts.length != 3 || parts[2].isEmpty()) return null;
            Path original = Paths.get(decode(parts[0])), file = Paths.get(decode(parts[1]));
            if (!original.isAbsolute() || !file.isAbsolute() || !Files.isSameFile(original, bound)) return null;
            Path base = file;
            for (int i = 0; i < 5; i++) { base = base.getParent(); if (base == null) return null; }
            Path expected = candidate(base);
            return expected != null && expected.equals(file) ? expected : null;
        } catch (IOException | IllegalArgumentException | SecurityException exception) { return null; }
    }

    static String provenance(Path bound, Path file, String key) throws IOException {
        return PREFIX + encode(bound.toRealPath().toString()) + ":" + encode(file.toRealPath().toString()) + ":" + key;
    }
    private static String encode(String value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8)); }
    private static String decode(String value) { return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8); }
}
