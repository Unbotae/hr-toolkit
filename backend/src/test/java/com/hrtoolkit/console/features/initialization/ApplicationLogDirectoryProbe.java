package com.hrtoolkit.console.features.initialization;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.stream.Stream;

/** Standalone Java8 probe: no JUnit or server-side compiler required. */
public final class ApplicationLogDirectoryProbe {
    public static void main(String[] args) throws Exception {
        if (args.length == 3 && "--actual".equals(args[0])) {
            System.out.println(ApplicationLogDirectoryVerifier.verify(args[1], args[2])); return;
        }
        Path owner = Files.createTempDirectory(Paths.get(args[0]), "log-identity-");
        int checks = 0;
        try {
            Path root = Files.createDirectory(owner.resolve("logs"));
            fails(root); checks++;
            Files.createDirectory(root.resolve("error"));
            if (!ApplicationLogDirectoryVerifier.verify(root.toString(), "longshine").contains("日志分类目录：error")) throw new AssertionError("Category not accepted");
            checks++; Files.delete(root.resolve("error"));
            Path foreign = Files.write(owner.resolve("longshine.error.log"), new byte[0]);
            Path link = Files.createSymbolicLink(root.resolve("longshine.error.log"), foreign);
            fails(root); checks++; Files.delete(link);
            Path linkedDir = Files.createSymbolicLink(root.resolve("other"), owner);
            fails(root); checks++; Files.delete(linkedDir);
            Path denied = Files.write(root.resolve("longshine.error.log"), new byte[0]);
            Files.setPosixFilePermissions(denied, PosixFilePermissions.fromString("---------"));
            if (Files.isReadable(denied)) throw new AssertionError("Probe must run as a non-root user");
            fails(root); checks++;
            Files.setPosixFilePermissions(denied, PosixFilePermissions.fromString("rw-------"));
            if (!ApplicationLogDirectoryVerifier.verify(root.toString(), "longshine").contains("longshine.error.log")) throw new AssertionError("No evidence");
            checks++; Files.delete(denied);
            Files.write(root.resolve("longshine.error.2020-01-01.12.log"), new byte[0]);
            ApplicationLogDirectoryVerifier.verify(root.toString(), "longshine"); checks++;
            Files.delete(root.resolve("longshine.error.2020-01-01.12.log"));
            for (int i = 0; i < 260; i++) Files.createDirectory(root.resolve("child-" + i));
            fails(root); checks++;
            System.out.println("PASS checks=" + checks + " user=" + System.getProperty("user.name"));
        } finally {
            try (Stream<Path> files = Files.walk(owner)) {
                for (Path item : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) Files.delete(item);
            }
        }
    }
    private static void fails(Path path) throws Exception {
        try { ApplicationLogDirectoryVerifier.verify(path.toString(), "longshine"); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Unrelated/unreadable directory passed: " + path);
    }
}
