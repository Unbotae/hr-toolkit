package com.hrtoolkit.console.features.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ActiveUploadRegistryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temporaryDirectory;

    @Test
    void stableFileKeyMustNotDependOnMutableCreationTimeFallbackInJdk8() throws Exception {
        java.nio.file.attribute.BasicFileAttributes attributes = new java.nio.file.attribute.BasicFileAttributes() {
            public Object fileKey() { return "stable-inode"; }
            public java.nio.file.attribute.FileTime creationTime() { return time(); }
            public java.nio.file.attribute.FileTime lastModifiedTime() { return time(); }
            public java.nio.file.attribute.FileTime lastAccessTime() { return time(); }
            public boolean isRegularFile() { return true; }
            public boolean isDirectory() { return false; }
            public boolean isSymbolicLink() { return false; }
            public boolean isOther() { return false; }
            public long size() { return 4; }
            private java.nio.file.attribute.FileTime time() {
                return java.nio.file.attribute.FileTime.from(Instant.parse("2026-10-15T00:01:00Z"));
            }
        };
        assertThat(ActiveUploadRegistry.sameIdentity(attributes, "stable-inode", "2026-10-15T00:00:00Z")).isTrue();
        assertThat(ActiveUploadRegistry.sameIdentity(attributes, "other-inode", attributes.creationTime().toString())).isFalse();
        assertThat(ActiveUploadRegistry.sameIdentity(attributes, null, attributes.creationTime().toString())).isTrue();
        assertThat(ActiveUploadRegistry.sameIdentity(attributes, null, "2026-10-15T00:00:00Z")).isFalse();
        assertThat(ActiveUploadRegistry.sameIdentity(attributes, null, null)).isFalse();
    }

    @Test
    void failureBeforeRegistrationDoesNotCreateOrDeleteAnyUploadFile() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        ActiveUploadRegistry registry = new ActiveUploadRegistry(work);
        String id = UUID.randomUUID().toString();
        Path marker = marker(work, id);
        Files.write(marker, new byte[]{9});
        Path target = temporaryDirectory.resolve("target.bin");

        assertThatThrownBy(() -> registry.create(id, target, "admin", Instant.now())).isInstanceOf(IOException.class);

        assertThat(temporaryDirectory.resolve(".hr-upload-" + id + ".part")).doesNotExist();
        assertThat(Files.readAllBytes(marker)).containsExactly(9);
    }

    @Test
    void failureAfterCreatingFragmentRemovesOnlyItsOwnFragmentAndMarker() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        ActiveUploadRegistry registry = new ActiveUploadRegistry(work);
        String id = UUID.randomUUID().toString();
        Path target = Files.write(temporaryDirectory.resolve("target.bin"), new byte[]{7});
        Path blockedUpdate = marker(work, id).resolveSibling(id + ".json.next");
        Files.createDirectory(blockedUpdate);
        Files.write(blockedUpdate.resolve("not-ours"), new byte[]{9});

        assertThatThrownBy(() -> registry.create(id, target, "admin", Instant.now())).isInstanceOf(IOException.class);

        assertThat(temporaryDirectory.resolve(".hr-upload-" + id + ".part")).doesNotExist();
        assertThat(marker(work, id)).doesNotExist();
        assertThat(blockedUpdate.resolve("not-ours")).exists();
        assertThat(Files.readAllBytes(target)).containsExactly(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "temporary", "parent", "relative", "realParent", "target", "identity", "json"})
    void malformedOrUnsafeMarkersAreRetainedAndNeverAuthorizeDeletion(String changed) throws Exception {
        Path work = temporaryDirectory.resolve("work");
        ActiveUploadRegistry registry = new ActiveUploadRegistry(work);
        ActiveUploadRegistry.Entry entry = registry.create(UUID.randomUUID().toString(),
                temporaryDirectory.resolve("target.bin"), "admin", Instant.now());
        Path marker = marker(work, entry.id);
        ObjectNode node = (ObjectNode) JSON.readTree(marker.toFile());
        if ("id".equals(changed)) node.put("id", UUID.randomUUID().toString());
        if ("temporary".equals(changed)) node.put("temporary", entry.target);
        if ("parent".equals(changed)) node.put("parent", temporaryDirectory.resolve("nested/..").toString());
        if ("relative".equals(changed)) node.put("parent", ".");
        if ("realParent".equals(changed)) node.put("realParent", temporaryDirectory.getParent().toString());
        if ("target".equals(changed)) node.put("target", entry.temporary);
        if ("identity".equals(changed)) { node.remove("fileKey"); node.remove("created"); }
        if ("json".equals(changed)) Files.write(marker, new byte[]{'{'});
        else JSON.writeValue(marker.toFile(), node);
        List<String> results = new ArrayList<String>();

        new ActiveUploadRegistry(work).recover((ignored, path, failure) -> results.add(failure));

        assertThat(results).hasSize(1).allMatch(value -> value != null);
        assertThat(java.nio.file.Paths.get(entry.temporary)).exists();
        assertThat(marker).exists();
    }

    @Test
    void changedParentDirectoryIsNotMistakenForOriginalEvenAtTheSamePath() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        Path parent = Files.createDirectory(temporaryDirectory.resolve("destination"));
        ActiveUploadRegistry registry = new ActiveUploadRegistry(work);
        ActiveUploadRegistry.Entry entry = registry.create(UUID.randomUUID().toString(), parent.resolve("target.bin"), "admin", Instant.now());
        Files.move(parent, temporaryDirectory.resolve("old-destination"));
        Files.createDirectory(parent);
        Files.setAttribute(parent, "basic:creationTime", java.nio.file.attribute.FileTime.from(Instant.parse("2020-01-01T00:00:00Z")));
        Path foreign = Files.write(java.nio.file.Paths.get(entry.temporary), new byte[]{9});

        assertThat(registry.clean(entry)).isNotNull();

        assertThat(Files.readAllBytes(foreign)).containsExactly(9);
        assertThat(marker(work, entry.id)).exists();
    }

    @Test
    void fragmentSymlinkIsNeverFollowedOrDeleted() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        ActiveUploadRegistry registry = new ActiveUploadRegistry(work);
        Path target = Files.write(temporaryDirectory.resolve("target.bin"), new byte[]{7});
        ActiveUploadRegistry.Entry entry = registry.create(UUID.randomUUID().toString(), target, "admin", Instant.now());
        Path fragment = java.nio.file.Paths.get(entry.temporary);
        Files.delete(fragment);
        symlink(fragment, target);

        assertThat(registry.clean(entry)).isNotNull();

        assertThat(Files.exists(fragment, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(Files.readAllBytes(target)).containsExactly(7);
        assertThat(marker(work, entry.id)).exists();
    }

    @Test
    void replacedParentLinkDoesNotAuthorizeDeletingFilesInItsNewDestination() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        Path original = Files.createDirectory(temporaryDirectory.resolve("original"));
        Path other = Files.createDirectory(temporaryDirectory.resolve("other"));
        Path link = temporaryDirectory.resolve("linked");
        symlink(link, original);
        ActiveUploadRegistry registry = new ActiveUploadRegistry(work);
        ActiveUploadRegistry.Entry entry = registry.create(UUID.randomUUID().toString(), link.resolve("target.bin"), "admin", Instant.now());
        Files.delete(link);
        symlink(link, other);
        Path foreign = Files.write(other.resolve(".hr-upload-" + entry.id + ".part"), new byte[]{9});

        assertThat(registry.clean(entry)).isNotNull();

        assertThat(Files.readAllBytes(foreign)).containsExactly(9);
        assertThat(original.resolve(".hr-upload-" + entry.id + ".part")).exists();
    }

    @Test
    void recoveryKeepsMarkerIfAuditCannotBePersistedAndCanRetryWithoutTouchingTarget() throws Exception {
        Path work = temporaryDirectory.resolve("work");
        ActiveUploadRegistry registry = new ActiveUploadRegistry(work);
        Path target = Files.write(temporaryDirectory.resolve("target.bin"), new byte[]{7});
        ActiveUploadRegistry.Entry entry = registry.create(UUID.randomUUID().toString(), target, "admin", Instant.now());

        assertThatThrownBy(() -> registry.recover((ignored, marker, failure) -> {
            throw new IllegalStateException("audit unavailable");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(java.nio.file.Paths.get(entry.temporary)).doesNotExist();
        assertThat(marker(work, entry.id)).exists();
        List<String> results = new ArrayList<String>();
        registry.recover((ignored, marker, failure) -> results.add(failure));
        assertThat(results).containsExactly((String) null);
        assertThat(marker(work, entry.id)).doesNotExist();
        assertThat(Files.readAllBytes(target)).containsExactly(7);
    }

    private static Path marker(Path work, String id) {
        return work.resolve("file-transfers/active-uploads").resolve(id + ".json");
    }

    private static void symlink(Path link, Path destination) throws Exception {
        try { Files.createSymbolicLink(link, destination); }
        catch (IOException | UnsupportedOperationException exception) {
            assumeTrue(false, "Symbolic links unavailable: " + exception.getMessage());
        }
    }
}
