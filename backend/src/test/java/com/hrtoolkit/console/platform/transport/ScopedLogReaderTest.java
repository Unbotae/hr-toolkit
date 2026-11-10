package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ScopedLogReaderTest {
    @TempDir Path directory;

    @Test void usageWithNoRootsOrAnyUnavailableRootIsUnknownRatherThanZero() throws Exception {
        for (Map<String, Path> roots : Arrays.asList(Collections.<String, Path>emptyMap(),
                Collections.singletonMap("missing", directory.resolve("absent")))) {
            try (ScopedLogReader reader = new ScopedLogReader(roots)) {
                com.hrtoolkit.console.features.metrics.ResourceMetricsView.LogUsage usage = usage(reader);
                assertThat(usage.getBytes()).isNull();
                assertThat(usage.getError()).isNotEmpty();
                assertThat(usage.getSampledAt()).isPositive();
            }
        }
    }

    @Test void usageDeduplicatesOverlappingRootsAndHardLinksAndIgnoresSymlinks() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("usage"));
        Path nested = Files.createDirectory(logs.resolve("child"));
        Files.write(nested.resolve("a.log"), new byte[17]);
        Files.createLink(logs.resolve("hard.log"), nested.resolve("a.log"));
        Files.write(directory.resolve("outside"), new byte[999]);
        Files.createSymbolicLink(logs.resolve("symlink.log"), directory.resolve("outside"));
        Map<String, Path> roots = new LinkedHashMap<>(); roots.put("app", logs); roots.put("child", nested);
        try (ScopedLogReader reader = new ScopedLogReader(roots)) {
            assertThat(usage(reader).getBytes()).isEqualTo(17L);
            Files.move(logs, directory.resolve("old-usage"));
            Files.createSymbolicLink(logs, directory);
            assertThat(usage(reader).getBytes()).isEqualTo(17L);
        }
        roots.put("missing", directory.resolve("does-not-exist"));
        try (ScopedLogReader reader = new ScopedLogReader(roots)) {
            assertThat(usage(reader).getBytes()).isNull();
        }
    }

    @Test void interruptedOrTooDeepUsageNeverPublishesPartialTotals() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("bounded"));
        Files.write(logs.resolve("partial.log"), new byte[17]);
        Path leaf = logs;
        for (int i = 0; i < 33; i++) leaf = Files.createDirectory(leaf.resolve("d"));
        Files.write(leaf.resolve("hidden.log"), new byte[3]);
        try (ScopedLogReader reader = new ScopedLogReader(Collections.singletonMap("app", logs))) {
            assertThat(usage(reader).getBytes()).isNull();
            Thread.currentThread().interrupt();
            try { assertThat(usage(reader).getBytes()).isNull(); assertThat(Thread.currentThread().isInterrupted()).isTrue(); }
            finally { Thread.interrupted(); }
        }
    }

    private com.hrtoolkit.console.features.metrics.ResourceMetricsView.LogUsage usage(ScopedLogReader reader) throws Exception {
        return reader.measureUsage();
    }

    @Test void absentRootsAreUnavailableAndNeverFallBackToWorkingDirectory() throws Exception {
        try (ScopedLogReader reader = new ScopedLogReader(Collections.singletonMap("app", directory.resolve("absent")))) {
            JsonNode result = reader.list();
            assertThat(result.path("roots").get(0).path("available").asBoolean()).isFalse();
            assertThat(result.path("sources")).isEmpty();
            assertThatThrownBy(() -> reader.read("/etc/passwd", 0, 20)).isInstanceOf(SecurityException.class);
        }
    }

    @Test void onlyDiscoveredOpaqueSourcesCanBeReadAndOffsetsRemainExactBytes() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("logs"));
        byte[] bytes = "人员SQL\n0123456789\n".getBytes(StandardCharsets.UTF_8);
        Files.write(logs.resolve("人员.log"), bytes);
        Files.write(directory.resolve("secret.yml"), "never-read-me".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(logs.resolve("outside.log"), directory.resolve("secret.yml"));
        try (ScopedLogReader reader = new ScopedLogReader(Collections.singletonMap("app", logs))) {
            JsonNode list = reader.list();
            assertThat(list.path("sources")).hasSize(1);
            JsonNode source = list.path("sources").get(0);
            assertThat(list.toString()).doesNotContain(directory.toString());
            String id = source.path("id").asText();
            JsonNode first = reader.read(id, 0, 5), second = reader.read(id, 5, 4096);
            byte[] joined = new byte[bytes.length];
            System.arraycopy(Base64.getDecoder().decode(first.path("dataBase64").asText()), 0, joined, 0, 5);
            System.arraycopy(Base64.getDecoder().decode(second.path("dataBase64").asText()), 0, joined, 5, bytes.length - 5);
            assertThat(joined).containsExactly(bytes);
            assertThat(reader.read(id, -1, 4).path("startOffset").asLong()).isEqualTo(bytes.length - 4);
            assertThat(reader.read(id, bytes.length + 10, 4).path("truncated").asBoolean()).isTrue();
            assertThatThrownBy(() -> reader.read(id, 0, 4097)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> reader.read(UUID.randomUUID().toString(), 0, 5)).isInstanceOf(SecurityException.class);
            Files.delete(logs.resolve("人员.log"));
            Files.createSymbolicLink(logs.resolve("人员.log"), directory.resolve("secret.yml"));
            assertThatThrownBy(() -> reader.read(id, 0, 5)).isInstanceOf(java.io.IOException.class);
        }
    }

    @Test void rootReplacementRemainsAnchoredAndSymlinkRootIsNotFollowed() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("logs"));
        Files.write(logs.resolve("a.log"), "original".getBytes(StandardCharsets.UTF_8));
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Files.write(outside.resolve("a.log"), "secret".getBytes(StandardCharsets.UTF_8));
        try (ScopedLogReader reader = new ScopedLogReader(Collections.singletonMap("app", logs))) {
            String id = reader.list().path("sources").get(0).path("id").asText();
            Files.move(logs, directory.resolve("old-logs"));
            Files.createSymbolicLink(logs, outside);
            assertThat(new String(Base64.getDecoder().decode(reader.read(id, 0, 50).path("dataBase64").asText()), StandardCharsets.UTF_8))
                    .isEqualTo("original");
            try (ScopedLogReader replacement = new ScopedLogReader(Collections.singletonMap("app", logs))) {
                assertThat(replacement.list().path("roots").get(0).path("available").asBoolean()).isFalse();
            }
        }
    }

    @Test void largeCatalogStaysWithinWireBudgetAndMarksOmittedSources() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("many"));
        String prefix = new String(new char[180]).replace('\0', 'a');
        for (int i = 0; i < 256; i++) Files.write(logs.resolve(prefix + i + ".log"), new byte[]{1});
        try (ScopedLogReader reader = new ScopedLogReader(Collections.singletonMap("app", logs))) {
            JsonNode result = reader.list();
            assertThat(result.toString().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(48000);
            assertThat(result.path("sources").size()).isBetween(1, 255);
            assertThat(result.path("truncated").asBoolean()).isTrue();
        }
    }

    @Test void nativeReadFlagsUseTheLinuxArchitectureAbi() {
        assertThat(LinuxAnchoredLogFile.openFlags("amd64")).isEqualTo(0xA0800);
        assertThat(LinuxAnchoredLogFile.openFlags("aarch64")).isEqualTo(0x88800);
        assertThatThrownBy(() -> LinuxAnchoredLogFile.openFlags("arm")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void historyPinsVersionAndReopenUsesTheOriginalParent() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("history"));
        Path nested = Files.createDirectory(logs.resolve("nested"));
        Path file = nested.resolve("app.log");
        byte[] original = new byte[32769];
        Arrays.fill(original, (byte) 97);
        Files.write(file, original);
        try (ScopedLogReader reader = new ScopedLogReader(Collections.singletonMap("app", logs))) {
            String id = reader.catalog(null).path("sources").get(0).path("id").asText();
            JsonNode first = reader.history(id, 0, 32768, null);
            String version = first.path("version").asText();
            assertThat(version).matches("[0-9a-f]{64}");
            assertThat(first.path("nextOffset").asLong()).isEqualTo(32768);
            assertThat(first.path("eof").asBoolean()).isFalse();
            JsonNode last = reader.history(id, 32768, 32768, version);
            assertThat(last.path("eof").asBoolean()).isTrue();
            assertThat(Base64.getDecoder().decode(last.path("dataBase64").asText())).containsExactly((byte) 97);
            assertThat(reader.history(id, 32770, 1, version).path("code").asText()).isEqualTo("LOG_HISTORY_CHANGED");
            assertThat(reader.history(id, 1, 1, null).path("code").asText()).isEqualTo("LOG_HISTORY_CHANGED");
            java.nio.file.attribute.FileTime originalTime = Files.getLastModifiedTime(file);
            original[0] = 98;
            Files.write(file, original);
            Files.setLastModifiedTime(file, originalTime);
            assertThat(reader.history(id, 32768, 1, version).path("code").asText()).isEqualTo("LOG_HISTORY_CHANGED");
            assertThatThrownBy(() -> reader.reopen(id)).isInstanceOf(java.io.IOException.class);

            Files.move(file, nested.resolve("app.log.1"));
            assertThatThrownBy(() -> reader.read(id, 0, 1)).isInstanceOf(ScopedLogReader.SourceChangedException.class);
            assertThat(reader.history(id, 0, 1, null).path("code").asText()).isEqualTo("LOG_HISTORY_CHANGED");
            JsonNode pending = reader.reopen(id);
            assertThat(pending.size()).isEqualTo(2);
            assertThat(pending.path("failed").asBoolean()).isTrue();
            assertThat(pending.path("code").asText()).isEqualTo("LOG_SOURCE_PENDING");
            Files.write(file, new byte[]{99});
            assertThatThrownBy(() -> reader.read(id, 0, 1)).isInstanceOf(ScopedLogReader.SourceChangedException.class);
            assertThat(reader.history(id, 0, 1, null).path("code").asText()).isEqualTo("LOG_HISTORY_CHANGED");
            JsonNode reopened = reader.reopen(id);
            String newId = reopened.path("source").path("id").asText();
            assertThat(newId).isNotEqualTo(id);
            assertThat(reopened.path("previousSourceId").asText()).isEqualTo(id);
            assertThat(reader.reopen(id).path("source").path("id").asText()).isEqualTo(newId);
            assertThat(Base64.getDecoder().decode(reader.history(newId, 0, 1, null).path("dataBase64").asText()))
                    .containsExactly((byte) 99);

            Files.move(nested, logs.resolve("moved"));
            Files.createDirectory(nested);
            Files.write(file, new byte[]{100});
            assertThatThrownBy(() -> reader.reopen(newId)).isInstanceOf(java.io.IOException.class);
        }
    }

    private void secureFilesystem() throws Exception {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            assumeTrue(stream instanceof SecureDirectoryStream, "Requires Java secure directory handles (validated on Linux separately)");
        }
    }
}
