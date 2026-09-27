package com.hrtoolkit.console.features.files;

import com.hrtoolkit.console.features.records.ExecutionArtifact;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public final class FileTransferService implements AutoCloseable {
    public static final long MAX_UPLOAD_BYTES = 1610612736L;
    public static final long MAX_PREVIEW_BYTES = 20L * 1024L * 1024L;
    private static final long STALE_SECONDS = 30L * 60L;
    private static final int SEARCH_LIMIT = 2000;
    private static final Set<String> PREVIEW_EXTENSIONS = new java.util.HashSet<String>(java.util.Arrays.asList(
            "txt", "log", "yml", "yaml", "properties", "conf", "cfg", "ini", "sh", "sql", "xml", "json", "csv", "md"));
    private final ExecutionRecordService records;
    private final Supplier<Instant> clock;
    private final Map<String, UploadSession> uploads = new ConcurrentHashMap<String, UploadSession>();
    private final ScheduledExecutorService cleanup;

    public FileTransferService(ExecutionRecordService records, Supplier<Instant> clock) {
        this(records, clock, true);
    }

    FileTransferService(ExecutionRecordService records, Supplier<Instant> clock, boolean scheduleCleanup) {
        this.records = records; this.clock = clock;
        if (scheduleCleanup) {
            cleanup = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "hr-toolkit-upload-cleanup"); thread.setDaemon(true); return thread;
            });
            cleanup.scheduleWithFixedDelay(this::purgeStaleUploads, 1L, 1L, TimeUnit.MINUTES);
        } else cleanup = null;
    }

    ExecutionRecordService records() { return records; }

    public FileTransferView.Directory browse(String rawPath) {
        Path directory = directory(rawPath);
        List<FileTransferView.Entry> entries = new ArrayList<FileTransferView.Entry>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path child : stream) entries.add(entry(child));
        } catch (IOException exception) {
            throw new IllegalArgumentException("目录读取失败：" + message(exception), exception);
        }
        Collections.sort(entries, Comparator.comparing((FileTransferView.Entry item) -> !"DIRECTORY".equals(item.getType()))
                .thenComparing(FileTransferView.Entry::getName, String.CASE_INSENSITIVE_ORDER));
        Path parent = directory.getParent();
        return new FileTransferView.Directory(directory.toString(), parent == null ? null : parent.toString(), entries);
    }

    public FileTransferView.Search search(String rawRoot, String rawQuery, boolean recursive) {
        final Path root = directory(rawRoot);
        final String query = required(rawQuery, "请输入搜索关键字").toLowerCase(Locale.ROOT);
        final List<FileTransferView.SearchResult> results = new ArrayList<FileTransferView.SearchResult>();
        final List<String> errors = new ArrayList<String>();
        final boolean[] truncated = {false};
        try {
            Files.walkFileTree(root, EnumSet.noneOf(java.nio.file.FileVisitOption.class), recursive ? Integer.MAX_VALUE : 1,
                    new SimpleFileVisitor<Path>() {
                        @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (!dir.equals(root)) addSearch(dir, attrs, query, results, truncated);
                            return truncated[0] ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (!attrs.isSymbolicLink()) addSearch(file, attrs, query, results, truncated);
                            return truncated[0] ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult visitFileFailed(Path file, IOException exception) {
                            errors.add(file.toString() + "：" + message(exception));
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException exception) {
            throw new IllegalArgumentException("搜索失败：" + message(exception), exception);
        }
        return new FileTransferView.Search(root.toString(), rawQuery.trim(), recursive, truncated[0], results, errors);
    }

    public FileTransferView.Preview preview(String rawPath, String rawEncoding) {
        Path file = readableFile(rawPath);
        String extension = extension(file.getFileName().toString());
        if (!PREVIEW_EXTENSIONS.contains(extension)) throw new IllegalArgumentException("该文件类型不支持在线预览");
        try {
            long size = Files.size(file);
            if (size > MAX_PREVIEW_BYTES) throw new IllegalArgumentException("文件超过 20 MB，请下载查看");
            byte[] bytes = Files.readAllBytes(file);
            String encoding = blank(rawEncoding) ? detectEncoding(bytes) : normalizeEncoding(rawEncoding);
            String content = decode(bytes, encoding);
            return new FileTransferView.Preview(file.toString(), file.getFileName().toString(), size, encoding, content);
        } catch (IllegalArgumentException exception) { throw exception; }
        catch (Exception exception) { throw new IllegalArgumentException("文件预览失败：" + message(exception), exception); }
    }

    public FileTransferView.Entry rename(String rawPath, String newName, String executor) {
        Path source = existing(rawPath);
        String safeName = fileName(newName);
        Path target = source.getParent().resolve(safeName).normalize();
        if (Files.exists(target)) throw new IllegalArgumentException("目标名称已存在");
        Instant started = clock.get();
        try {
            Files.move(source, target);
            record("重命名", source.toString(), executor, "SUCCEEDED", source.getFileName() + " -> " + safeName,
                    started, clock.get(), Collections.singletonMap("newName", safeName), target, "");
            return entry(target);
        } catch (IOException exception) {
            record("重命名", source.toString(), executor, "FAILED", message(exception), started, clock.get(),
                    Collections.singletonMap("newName", safeName), source, message(exception));
            throw new IllegalArgumentException("重命名失败：" + message(exception), exception);
        }
    }

    public synchronized FileTransferView.Upload beginUpload(String rawDirectory, String rawName, long size,
                                                            boolean overwrite, String executor) {
        purgeStaleUploads();
        if (size < 0L || size > MAX_UPLOAD_BYTES) throw new IllegalArgumentException("单个文件不能超过 1.5 GB");
        Path directory = directory(rawDirectory);
        if (!Files.isWritable(directory)) throw new IllegalArgumentException("当前目录不可写");
        String name = fileName(rawName);
        Path target = directory.resolve(name).normalize();
        if (Files.exists(target) && !overwrite) throw new IllegalArgumentException("同名文件已存在，需要确认覆盖");
        String id = UUID.randomUUID().toString();
        Path temporary = directory.resolve(".hr-upload-" + id + ".part");
        try { Files.createFile(temporary); }
        catch (IOException exception) { throw new IllegalArgumentException("无法创建上传临时文件：" + message(exception), exception); }
        UploadSession session = new UploadSession(id, name, target, temporary, size, overwrite, executor, clock.get());
        uploads.put(id, session);
        return session.view("UPLOADING", "等待上传");
    }

    public synchronized FileTransferView.Upload appendUpload(String id, long offset, byte[] bytes) {
        UploadSession session = upload(id);
        if (offset != session.uploaded) throw new IllegalArgumentException("上传分片偏移不连续");
        if (bytes == null || bytes.length == 0) return session.view("UPLOADING", "上传中");
        if (session.uploaded + bytes.length > session.total || session.uploaded + bytes.length > MAX_UPLOAD_BYTES) {
            throw new IllegalArgumentException("上传内容超过声明大小");
        }
        try (FileChannel channel = FileChannel.open(session.temporary, StandardOpenOption.WRITE)) {
            channel.position(offset);
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            session.uploaded += bytes.length; session.touchedAt = clock.get();
            return session.view("UPLOADING", "上传中");
        } catch (IOException exception) {
            failUpload(session, "写入失败：" + message(exception));
            throw new IllegalArgumentException("上传写入失败：" + message(exception), exception);
        }
    }

    public synchronized FileTransferView.Upload completeUpload(String id) {
        UploadSession session = upload(id);
        if (session.uploaded != session.total) throw new IllegalArgumentException("文件尚未完整上传");
        try {
            movePublished(session.temporary, session.target, session.overwrite);
            uploads.remove(id);
            record("上传文件", session.target.toString(), session.executor, "SUCCEEDED", "上传完成",
                    session.startedAt, clock.get(), Collections.singletonMap("sizeBytes", String.valueOf(session.total)),
                    session.target, "uploadedBytes=" + session.total + "\n");
            return session.view("COMPLETED", "上传完成");
        } catch (IOException exception) {
            failUpload(session, "发布失败：" + message(exception));
            throw new IllegalArgumentException("上传完成处理失败：" + message(exception), exception);
        }
    }

    public synchronized FileTransferView.Upload cancelUpload(String id) {
        UploadSession session = upload(id);
        uploads.remove(id);
        deleteQuietly(session.temporary);
        record("上传文件", session.target.toString(), session.executor, "CANCELED", "用户取消上传",
                session.startedAt, clock.get(), Collections.singletonMap("uploadedBytes", String.valueOf(session.uploaded)),
                session.target, "upload canceled\n");
        return session.view("CANCELED", "上传已取消");
    }

    public Path download(String rawPath, String executor) {
        Path file = readableFile(rawPath);
        Instant at = clock.get();
        record("下载文件", file.toString(), executor, "SUCCEEDED", "开始下载", at, at,
                Collections.<String, String>emptyMap(), file, "download requested\n");
        return file;
    }

    synchronized void purgeStaleUploads() {
        Instant threshold = clock.get().minusSeconds(STALE_SECONDS);
        for (UploadSession session : new ArrayList<UploadSession>(uploads.values())) {
            if (session.touchedAt.isAfter(threshold)) continue;
            uploads.remove(session.id);
            deleteQuietly(session.temporary);
            record("上传文件", session.target.toString(), session.executor, "FAILED", "上传会话超时，残片已清理",
                    session.startedAt, clock.get(), Collections.singletonMap("uploadedBytes", String.valueOf(session.uploaded)),
                    session.target, "stale upload cleaned\n");
        }
    }

    private void failUpload(UploadSession session, String reason) {
        uploads.remove(session.id); deleteQuietly(session.temporary);
        record("上传文件", session.target.toString(), session.executor, "FAILED", reason,
                session.startedAt, clock.get(), Collections.singletonMap("uploadedBytes", String.valueOf(session.uploaded)),
                session.target, reason + "\n");
    }

    private void record(String operation, String target, String executor, String result, String summary,
                        Instant started, Instant finished, Map<String, String> parameters, Path artifact, String log) {
        List<ExecutionArtifact> artifacts = new ArrayList<ExecutionArtifact>();
        long size = 0L;
        try { if (Files.isRegularFile(artifact)) size = Files.size(artifact); } catch (IOException ignored) { }
        artifacts.add(new ExecutionArtifact(artifact.getFileName().toString(), "FILE", artifact.toString(), size,
                Files.exists(artifact)));
        records.record(new ExecutionRecordInput("FILES", "文件传输", operation, target, executor, result, summary,
                "FAILED".equals(result) ? "FILESYSTEM" : null, parameters,
                Collections.<String, String>emptyMap(), Collections.singletonList(new ExecutionStep(operation,
                result, finished.toString(), summary)), log, Collections.<String>emptyList(), artifacts, started, finished));
    }

    private static void addSearch(Path path, BasicFileAttributes attrs, String query,
                                  List<FileTransferView.SearchResult> results, boolean[] truncated) {
        String name = path.getFileName().toString();
        if (!name.toLowerCase(Locale.ROOT).contains(query)) return;
        if (results.size() >= SEARCH_LIMIT) { truncated[0] = true; return; }
        Path parent = path.getParent();
        results.add(new FileTransferView.SearchResult(name, path.toAbsolutePath().normalize().toString(),
                parent == null ? null : parent.toAbsolutePath().normalize().toString(),
                attrs.isDirectory() ? "DIRECTORY" : "FILE", attrs.isDirectory() ? 0L : attrs.size(),
                attrs.lastModifiedTime().toInstant().toString()));
    }

    private static FileTransferView.Entry entry(Path path) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
            String type = attrs.isSymbolicLink() ? "SYMLINK" : attrs.isDirectory() ? "DIRECTORY" : "FILE";
            return new FileTransferView.Entry(path.getFileName().toString(), path.toAbsolutePath().normalize().toString(),
                    type, attrs.isDirectory() ? 0L : attrs.size(), attrs.lastModifiedTime().toInstant().toString(),
                    permissions(path), Files.isReadable(path), Files.isWritable(path));
        } catch (IOException exception) {
            throw new IllegalArgumentException("文件信息读取失败：" + message(exception), exception);
        }
    }

    private static String permissions(Path path) {
        try {
            Set<PosixFilePermission> value = Files.getPosixFilePermissions(path, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return java.nio.file.attribute.PosixFilePermissions.toString(value);
        } catch (Exception ignored) {
            return (Files.isReadable(path) ? "r" : "-") + (Files.isWritable(path) ? "w" : "-")
                    + (Files.isExecutable(path) ? "x" : "-");
        }
    }

    private static Path directory(String raw) {
        Path path = existing(raw);
        if (!Files.isDirectory(path)) throw new IllegalArgumentException("目标不是目录");
        if (!Files.isReadable(path)) throw new IllegalArgumentException("当前用户无权读取此目录");
        return path;
    }
    private static Path readableFile(String raw) {
        Path path = existing(raw);
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException("目标不是普通文件");
        if (!Files.isReadable(path)) throw new IllegalArgumentException("当前用户无权读取此文件");
        return path;
    }
    private static Path existing(String raw) {
        String value = blank(raw) ? System.getProperty("user.home") : raw.trim();
        try {
            Path path = Paths.get(value).toAbsolutePath().normalize();
            if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("路径不存在");
            return path;
        } catch (java.nio.file.InvalidPathException exception) { throw new IllegalArgumentException("路径格式无效"); }
    }
    private static String fileName(String raw) {
        String value = required(raw, "文件名不能为空");
        if (".".equals(value) || "..".equals(value) || value.contains("/") || value.contains("\\")
                || !Paths.get(value).getFileName().toString().equals(value)) {
            throw new IllegalArgumentException("文件名不能包含路径");
        }
        return value;
    }
    private static String extension(String name) {
        int separator = name.lastIndexOf('.');
        return separator < 0 ? "" : name.substring(separator + 1).toLowerCase(Locale.ROOT);
    }
    private static String detectEncoding(byte[] bytes) {
        if (decodable(bytes, "UTF-8")) return "UTF-8";
        if (decodable(bytes, "GB18030")) return "GB18030";
        return "ISO-8859-1";
    }
    private static String normalizeEncoding(String raw) {
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (!"UTF-8".equals(value) && !"GB18030".equals(value) && !"GBK".equals(value)
                && !"ISO-8859-1".equals(value)) throw new IllegalArgumentException("不支持的字符编码");
        return value;
    }
    private static boolean decodable(byte[] bytes, String encoding) {
        try { decode(bytes, encoding); return true; } catch (Exception ignored) { return false; }
    }
    private static String decode(byte[] bytes, String encoding) throws Exception {
        CharsetDecoder decoder = Charset.forName(encoding).newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(bytes)).toString();
    }
    private static void movePublished(Path source, Path target, boolean overwrite) throws IOException {
        StandardCopyOption[] options = overwrite
                ? new StandardCopyOption[]{StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING}
                : new StandardCopyOption[]{StandardCopyOption.ATOMIC_MOVE};
        try { Files.move(source, target, options); }
        catch (AtomicMoveNotSupportedException exception) {
            if (overwrite) Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(source, target);
        }
    }
    private UploadSession upload(String id) {
        UploadSession session = uploads.get(id);
        if (session == null) throw new IllegalArgumentException("上传会话不存在或已结束");
        return session;
    }
    private static void deleteQuietly(Path path) { try { Files.deleteIfExists(path); } catch (IOException ignored) { } }
    private static String required(String value, String message) {
        if (blank(value)) throw new IllegalArgumentException(message); return value.trim();
    }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static String message(Throwable throwable) {
        Throwable current = throwable; while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }
    @Override public void close() {
        if (cleanup != null) cleanup.shutdownNow();
        for (UploadSession session : uploads.values()) deleteQuietly(session.temporary);
        uploads.clear();
    }

    private static final class UploadSession {
        private final String id, name, executor;
        private final Path target, temporary;
        private final long total;
        private final boolean overwrite;
        private final Instant startedAt;
        private volatile Instant touchedAt;
        private long uploaded;
        private UploadSession(String id, String name, Path target, Path temporary, long total,
                              boolean overwrite, String executor, Instant startedAt) {
            this.id = id; this.name = name; this.target = target; this.temporary = temporary; this.total = total;
            this.overwrite = overwrite; this.executor = executor; this.startedAt = startedAt; this.touchedAt = startedAt;
        }
        private FileTransferView.Upload view(String state, String message) {
            return new FileTransferView.Upload(id, name, target.toString(), total, uploaded, state, message);
        }
    }
}
