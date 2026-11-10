package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ScopedLogCatalogTest {
    @TempDir Path directory;

    @Test void sourceFieldsMatchTheBrowserDisplayAndIntegerContract() {
        assertThat(ScopedLogCatalogSourceContract.validDisplayName("归档/😀.log")).isTrue();
        assertThat(ScopedLogCatalogSourceContract.validDisplayName("\u180e")).isTrue();
        assertThat(ScopedLogCatalogSourceContract.validDisplayName(repeat("x", 4096))).isTrue();
        for (String invalid : Arrays.asList("", "\u00a0\u2000\u2028\ufeff ", "/app", "app/", "a//b", "a/../b",
                "a/./b", "bad\nname", "bad\u007fname", repeat("x", 4097))) {
            assertThat(ScopedLogCatalogSourceContract.validDisplayName(invalid)).as(invalid).isFalse();
        }
        assertThat(ScopedLogCatalogSourceContract.validUnsignedInteger(0)).isTrue();
        assertThat(ScopedLogCatalogSourceContract.validUnsignedInteger(9007199254740991L)).isTrue();
        assertThat(ScopedLogCatalogSourceContract.validUnsignedInteger(-1)).isFalse();
        assertThat(ScopedLogCatalogSourceContract.validUnsignedInteger(9007199254740992L)).isFalse();
    }

    @Test void unrepresentableEntriesDoNotHideValidSiblings() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("logs"));
        Files.write(logs.resolve("before.log"), new byte[]{1});
        Files.write(logs.resolve("control\nfile.log"), new byte[]{2});
        Files.write(logs.resolve("\u00a0\ufeff "), new byte[]{3});
        Files.write(logs.resolve("after.log"), new byte[]{4});
        try (ScopedLogReader reader = reader(logs)) {
            JsonNode page = reader.catalog(null);
            List<String> names = new ArrayList<>();
            for (JsonNode source : page.path("sources")) names.add(source.path("name").asText());
            assertThat(names).containsExactlyInAnyOrder("before.log", "after.log");
            assertThat(page.path("truncated").asBoolean()).isTrue();
            assertThat(page.path("nextCursor").isNull()).isTrue();
        }
    }

    @Test void unavailableRootAndUnknownCursorAreExplicit() throws Exception {
        try (ScopedLogReader reader = reader(directory.resolve("missing"))) {
            JsonNode page = reader.catalog(null);
            assertThat(page.path("roots").get(0).path("available").asBoolean()).isFalse();
            assertThat(page.path("sources")).isEmpty();
            assertThat(page.path("truncated").asBoolean()).isTrue();
            assertThat(page.path("nextCursor").isNull()).isTrue();
            expired(reader.catalog(UUID.randomUUID().toString()));
        }
    }

    @Test void continuationCoversAllFilesAndHonorsBothPageLimits() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("logs"));
        Path nested = logs;
        for (int i = 0; i < 6; i++) nested = Files.createDirectory(nested.resolve(repeat("目录", 20) + i));
        for (int i = 0; i < 300; i++) Files.write(nested.resolve(repeat("😀", 50) + i + ".log"), new byte[]{1});
        Files.write(logs.resolve("top.log"), new byte[]{2});

        try (ScopedLogReader reader = reader(logs); ScopedLogReader foreign = reader(logs)) {
            Map<String, String> ids = new HashMap<>();
            ObjectMapper wire = new ObjectMapper();
            String cursor = null;
            String older = null;
            int pages = 0;
            boolean byteLimited = false;
            do {
                assertThat(++pages).isLessThan(30);
                JsonNode page = reader.catalog(cursor);
                if (cursor != null) assertThat(reader.catalog(cursor)).isEqualTo(page);
                if (older != null) expired(reader.catalog(older));
                assertThat(page.path("truncated").asBoolean()).isFalse();
                assertThat(page.toString().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(48000);
                assertThat(wire.writeValueAsBytes(page).length).isLessThanOrEqualTo(48000);
                assertThat(page.path("sources").size()).isLessThanOrEqualTo(64);
                if (!page.path("nextCursor").isNull() && page.path("sources").size() < 64) byteLimited = true;
                for (JsonNode source : page.path("sources")) {
                    assertThat(ids.put(source.path("name").asText(), source.path("id").asText())).isNull();
                }
                String next = page.path("nextCursor").asText(null);
                if (next != null) {
                    assertThat(next).isNotEqualTo(cursor).isEqualTo(UUID.fromString(next).toString());
                    expired(foreign.catalog(next));
                }
                older = cursor;
                cursor = next;
            } while (cursor != null);

            assertThat(byteLimited).isTrue();
            assertThat(ids).hasSize(301);
            reader.list();
            assertThat(reader.read(ids.get("top.log"), 0, 1).path("dataBase64").asText()).isEqualTo("Ag==");
            JsonNode refreshed = reader.catalog(null);
            for (JsonNode source : refreshed.path("sources")) {
                assertThat(source.path("id").asText()).isEqualTo(ids.get(source.path("name").asText()));
            }
        }
    }

    @Test void concurrentScansContinueIndependentlyAndOldestCursorExpiresAtCapacity() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("logs"));
        Path leaf = logs;
        for (int i = 0; i < 33; i++) leaf = Files.createDirectory(leaf.resolve("d"));
        Files.write(leaf.resolve("hidden.log"), new byte[]{3});
        for (int i = 0; i < 70; i++) Files.write(logs.resolve(i + ".log"), new byte[]{1});
        try (ScopedLogReader reader = reader(logs)) {
            String oldest = reader.catalog(null).path("nextCursor").asText();
            JsonNode page = reader.catalog(null);
            String independent = page.path("nextCursor").asText();
            for (int i = 0; i < 3; i++) reader.catalog(null);
            expired(reader.catalog(oldest));
            boolean truncated = false;
            int total = 0;
            while (true) {
                truncated |= page.path("truncated").asBoolean();
                total += page.path("sources").size();
                String next = page.path("nextCursor").asText(null);
                if (next == null) break;
                page = reader.catalog(next);
            }
            assertThat(truncated).isTrue();
            assertThat(total).isEqualTo(70);
            assertThat(reader.catalog(independent)).isEqualTo(page);
        }
    }

    @Test void continuationReportsAChildMovedOutOfTheAnchoredRoot() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("logs"));
        Path nested = Files.createDirectory(logs.resolve("child"));
        for (int i = 0; i < 100; i++) Files.write(nested.resolve(i + ".log"), new byte[]{1});
        try (ScopedLogReader reader = reader(logs)) {
            JsonNode first = reader.catalog(null);
            assertThat(first.path("sources").size()).isEqualTo(64);
            String id = first.path("sources").get(0).path("id").asText();
            String filename = Paths.get(first.path("sources").get(0).path("name").asText()).getFileName().toString();
            Path moved = Files.move(nested, directory.resolve("detached"));
            Files.createDirectory(nested);
            // The same file inode at the same relative path is insufficient if a directory changed.
            Files.createLink(nested.resolve(filename), moved.resolve(filename));
            assertThatThrownBy(() -> reader.read(id, 0, 1)).isInstanceOf(java.io.IOException.class);
            JsonNode continuation = reader.catalog(first.path("nextCursor").asText());
            for (JsonNode entry : continuation.path("sources")) {
                assertThat(entry.path("name").asText()).isEqualTo(first.path("sources").get(0).path("name").asText());
                assertThat(entry.path("id").asText()).isNotEqualTo(id);
            }
            assertThat(continuation.path("truncated").asBoolean()).isTrue();
            assertThat(continuation.path("nextCursor").isNull()).isTrue();
        }
    }

    @Test void rootRemainsAnchoredAndReplacementFileCannotUseOldId() throws Exception {
        secureFilesystem();
        Path logs = Files.createDirectory(directory.resolve("logs"));
        Files.write(logs.resolve("a.log"), new byte[]{1});
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Files.write(outside.resolve("a.log"), new byte[]{2});
        try (ScopedLogReader reader = reader(logs)) {
            String id = reader.catalog(null).path("sources").get(0).path("id").asText();
            Path original = directory.resolve("original");
            Files.move(logs, original);
            Files.createSymbolicLink(logs, outside);
            assertThat(reader.read(id, 0, 1).path("dataBase64").asText()).isEqualTo("AQ==");
            Files.move(original.resolve("a.log"), outside.resolve("rotated.log"));
            Files.write(original.resolve("a.log"), new byte[]{3});
            assertThatThrownBy(() -> reader.read(id, 0, 1)).isInstanceOf(java.io.IOException.class);
            String newId = reader.catalog(null).path("sources").get(0).path("id").asText();
            assertThat(newId).isNotEqualTo(id);
            assertThat(reader.read(newId, 0, 1).path("dataBase64").asText()).isEqualTo("Aw==");
        }
    }

    private ScopedLogReader reader(Path root) throws Exception {
        return new ScopedLogReader(Collections.singletonMap("app", root));
    }

    private void secureFilesystem() throws Exception {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            assumeTrue(stream instanceof SecureDirectoryStream);
        }
    }

    private static void expired(JsonNode page) {
        assertThat(page.path("failed").asBoolean()).isTrue();
        assertThat(page.path("code").asText()).isEqualTo("LOG_CATALOG_CURSOR_EXPIRED");
    }

    private static String repeat(String part, int count) {
        return String.join("", Collections.nCopies(count, part));
    }
}
