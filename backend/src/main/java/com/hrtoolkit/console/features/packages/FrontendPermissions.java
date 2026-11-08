package com.hrtoolkit.console.features.packages;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

/** The published static tree is public-readable; runtime state and parent directories stay private. */
public final class FrontendPermissions {
    private FrontendPermissions() { }

    public static void verifyInstalledReadAccess(ToolkitConfig config) throws IOException {
        String directory = config.getInitialization().getPaths().getFrontendDirectory();
        if (directory == null || directory.trim().isEmpty()) return;
        Path root = Paths.get(directory).toAbsolutePath().normalize();
        String binding = config.getInitialization().getApplicationConfigPath();
        List<ReaderIdentity> readers = nginxReaders(binding != null && !binding.trim().isEmpty());
        verifyParent(root, readers);
        verifyPublished(root, readers);
    }

    public static void prepare(Path staging, Path current) throws IOException {
        if (Files.isSymbolicLink(current)) throw new IOException("前端部署目录不能是符号链接");
        PosixFileAttributeView targetView = Files.getFileAttributeView(current, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        final PosixFileAttributes owner = targetView == null ? null : targetView.readAttributes();
        Files.walkFileTree(staging, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException { apply(directory, true, owner); return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() || attrs.isSymbolicLink()) throw new IOException("前端包包含符号链接或特殊文件");
                apply(file, false, owner);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void apply(Path path, boolean directory, PosixFileAttributes owner) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("前端包包含符号链接");
        if (owner == null) return;
        PosixFileAttributeView view = Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        PosixFileAttributes previous = view.readAttributes();
        if (!previous.owner().equals(owner.owner())) view.setOwner(owner.owner());
        if (!previous.group().equals(owner.group())) view.setGroup(owner.group());
        view.setPermissions(PosixFilePermissions.fromString(directory ? "rwxr-xr-x" : "rw-r--r--"));
    }

    static List<ReaderIdentity> nginxReaders(boolean required) throws IOException {
        Set<ReaderIdentity> identities = new LinkedHashSet<ReaderIdentity>();
        Path proc = Paths.get("/proc");
        if (!Files.isDirectory(proc)) return new ArrayList<ReaderIdentity>();
        try (java.nio.file.DirectoryStream<Path> processes = Files.newDirectoryStream(proc)) {
            for (Path process : processes) {
                if (!process.getFileName().toString().matches("[0-9]+")) continue;
                String command;
                try { command = new String(Files.readAllBytes(process.resolve("cmdline")), StandardCharsets.UTF_8).replace('\0', ' '); }
                catch (IOException unavailable) { continue; } // An unrelated process may exit during enumeration.
                if (!command.startsWith("nginx: worker process")) continue;
                identities.add(ReaderIdentity.read(process.resolve("status")));
            }
        }
        if (required && identities.isEmpty()) throw new IOException("未能识别本机 Nginx 工作进程，无法确认发布权限");
        return new ArrayList<ReaderIdentity>(identities);
    }

    static void verifyParent(Path target, List<ReaderIdentity> readers) throws IOException {
        Path parent = target.toAbsolutePath().normalize().getParent();
        for (ReaderIdentity reader : readers)
            check(reader, "test -x \"$1\"", parent);
    }

    static void verifyPublished(Path target, List<ReaderIdentity> readers) throws IOException {
        Files.walkFileTree(target, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() || attrs.isSymbolicLink()) throw new IOException("前端目录包含符号链接或特殊文件：" + file);
                return FileVisitResult.CONTINUE;
            }
        });
        for (ReaderIdentity reader : readers) {
            // GNU find evaluates access with the effective credentials, including ACLs and ancestor traversal.
            check(reader, "find \"$1\" \\( -type d \\( ! -readable -o ! -executable \\) -o -type f ! -readable \\) -print -quit", target);
        }
    }

    private static void check(ReaderIdentity identity, String script, Path target) throws IOException {
        List<String> args = new ArrayList<String>();
        args.add("setpriv");
        args.add("--reuid=" + identity.uid);
        args.add("--regid=" + identity.gid);
        args.add(identity.groups.isEmpty() ? "--clear-groups" : "--groups=" + identity.groups);
        args.add("--");
        args.add("/bin/sh");
        args.add("-c");
        args.add(script);
        args.add("hr-toolkit-read-check");
        args.add(target.toAbsolutePath().normalize().toString());
        Process process;
        try { process = new ProcessBuilder(args).directory(new java.io.File("/")).redirectErrorStream(true).start(); }
        catch (IOException exception) { throw new IOException("无法以 Nginx 身份校验权限，请检查 setpriv 及运行账号权限", exception); }
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new IOException("Nginx 身份读取校验超时"); }
            String output;
            try (InputStream input = process.getInputStream()) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) != -1 && data.size() < 8192) data.write(buffer, 0, count);
                output = new String(data.toByteArray(), StandardCharsets.UTF_8).trim();
            }
            if (process.exitValue() != 0 || !output.isEmpty()) throw new IOException("Nginx 身份 UID=" + identity.uid + " 无法遍历或读取发布目录 " + target + (output.isEmpty() ? "" : "：" + output));
        } catch (InterruptedException exception) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Nginx 读取校验被中断", exception);
        }
    }

    static final class ReaderIdentity {
        final String uid, gid, groups;
        ReaderIdentity(String uid, String gid, String groups) { this.uid=uid; this.gid=gid; this.groups=groups; }
        static ReaderIdentity read(Path status) throws IOException {
            String uid=null, gid=null, groups="";
            for (String line : Files.readAllLines(status, StandardCharsets.UTF_8)) {
                String[] fields=line.trim().split("\\s+");
                if (line.startsWith("Uid:") && fields.length==5) uid=fields[2];
                if (line.startsWith("Gid:") && fields.length==5) gid=fields[2];
                if (line.startsWith("Groups:")) {
                    StringBuilder value=new StringBuilder();
                    for (int i=1;i<fields.length;i++) { if (!fields[i].matches("[0-9]+")) throw new IOException("Nginx 附加组标识无效"); if (value.length()>0) value.append(','); value.append(fields[i]); }
                    groups=value.toString();
                }
            }
            if (uid==null || gid==null || !uid.matches("[0-9]+") || !gid.matches("[0-9]+")) throw new IOException("无法识别 Nginx 有效 UID/GID");
            return new ReaderIdentity(uid,gid,groups);
        }
        @Override public boolean equals(Object other) { if (!(other instanceof ReaderIdentity)) return false; ReaderIdentity value=(ReaderIdentity)other; return uid.equals(value.uid)&&gid.equals(value.gid)&&groups.equals(value.groups); }
        @Override public int hashCode() { return java.util.Objects.hash(uid,gid,groups); }
    }
}
