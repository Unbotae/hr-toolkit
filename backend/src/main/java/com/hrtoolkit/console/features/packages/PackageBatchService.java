package com.hrtoolkit.console.features.packages;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;

/** The batch journal records intent before a node can change its installation.*/
public final class PackageBatchService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path root;
    private final Map<String, Transfer> liveTransfers = new HashMap<>();

    private static final class Transfer {
        final String attempt;
        final long bytes;
        Transfer(String attempt, long bytes) { this.attempt = attempt; this.bytes = bytes; }
    }

    public PackageBatchService(Path work) throws IOException {
        root = work.toAbsolutePath().normalize().resolve("package-batches");
        Files.createDirectories(root);
    }

    public static class Attempt {
        public String id, command, status, message, startedAt, finishedAt, previousState, warning;
        public boolean submissionPossible;
        public Long transferredBytes;
        @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public boolean forwarding;
        public String nodeStage;
    }

    public static class Target {
        public String nodeId, name, ip;
        public List<Attempt> attempts = new ArrayList<>();
        public Target() {
        }
        public Target(String nodeId, String name, String ip) {
            this.nodeId = nodeId;
            this.name = name;
            this.ip = ip;
        }
    }

    public static class Batch {
        public String id, kind, name, sha256, state, createdAt, updatedAt, cleanedAt;
        public long size;
        public int index;
        public List<Target> targets;
    }

    public static class Dispatch {
        public final Batch batch;
        public final Target target;
        public final Attempt attempt;
        public final String origin;
        Dispatch(Batch batch, Target target, Attempt attempt) {
            this.batch = batch;
            this.target = target;
            this.attempt = attempt;
            this.origin = target.attempts.get(0).id;
        }
    }

    public synchronized Batch create(String id, String kind, String name, long size, List<Target> targets) throws IOException {
        Path dir = directory(id);
        if (!("WAR".equals(kind) || "FRONTEND".equals(kind)) || name == null || name.length()> 200 || name.isEmpty()
                || name.matches(".*[\\\\/:\\p{Cntrl}].*")
                || !name.toLowerCase(Locale.ROOT).endsWith("WAR".equals(kind) ? ".war" : ".zip") || size<1
                || size> PackageUpgradeService.MAX_UPLOAD) throw bad("请选择有效的程序包");
        if (targets == null || targets.isEmpty() || targets.size()> 128) throw bad("请选择要升级的服务器");
        Set<String> ids = new HashSet<>();
        for (Target t : targets) {
            if (t == null || !ids.add(uuid(t.nodeId)) || !t.attempts.isEmpty()) throw bad("服务器列表无效或重复");
        }
        if (Files.exists(dir.resolve("batch.json"))) {
            Batch saved = get(id);
            if (!kind.equals(saved.kind) || !name.equals(saved.name) || size != saved.size
                    || saved.targets.size() != targets.size()) throw bad("批次编号已使用");
            for (int i = 0; i<targets.size(); i++) if (!targets.get(i).nodeId.equals(saved.targets.get(i).nodeId)) throw bad("批次编号已使用");
            return saved;
        }
        for (Batch open : list()) if (kind.equals(open.kind) && !("DONE".equals(open.state)
                || "ENDED".equals(open.state))) throw bad("请先结束同类型的原批次，再为新包建立批次");
        Files.createDirectories(dir);
        Batch value = new Batch();
        value.id = id;
        value.kind = kind;
        value.name = name;
        value.size = size;
        value.targets = targets;
        value.state = "UPLOAD";
        value.createdAt = Instant.now().toString();
        return save(value);
    }

    public Batch file(String id, InputStream body) throws IOException {
        Batch batch = get(id);
        if (!"UPLOAD".equals(batch.state)) throw bad("批次程序包已锁定");
        Path dir = directory(id), temp = Files.createTempFile(dir, "transfer-", ".tmp");
        MessageDigest digest = sha256();
        try {
            long total = 0;
            try (OutputStream out = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[65536];
                int n;
                while ((n = body.read(buffer)) != -1) {
                    total += n;
                    if (total> batch.size) throw bad("上传大小超过批次申报值");
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                }
            }
            if (total != batch.size) throw bad("程序包上传不完整");
            synchronized (this) {
                batch = get(id);
                if (!"UPLOAD".equals(batch.state)) throw bad("批次程序包已锁定");
                atomicReplace(temp, artifact(id));
                batch.sha256 = hex(digest.digest());
                batch.state = "READY";
                return save(batch);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public synchronized Dispatch begin(String id, String nodeId, String command, String requestId) throws IOException {
        uuid(requestId);
        Batch batch = get(id);
        int at = allowedIndex(batch, command);
        Target target = batch.targets.get(at);
        if (!target.nodeId.equals(nodeId)) throw bad("请按所选次序确认当前服务器");
        Attempt last = last(target);
        if ("RESUME".equals(command)) {
            if (!("CHECK".equals(batch.state) || "RUNNING".equals(batch.state)) || last == null) throw bad("当前没有待核对的操作");
            return new Dispatch(batch, target, last);
        }
        if (last != null && requestId.equals(last.id) && command.equals(last.command)) return new Dispatch(batch, target, last);
        boolean accepted = ("START".equals(command) && "READY".equals(batch.state)) || ("NEXT".equals(command)
                && "CONFIRM".equals(batch.state)) || ("RETRY".equals(command) && ("FAILED".equals(batch.state)
                || "RECOVERED".equals(batch.state))) || ("ROLLBACK".equals(command) && "FAILED".equals(batch.state))
                || ("RESTART".equals(command) && "WAR".equals(batch.kind) && "FAILED".equals(batch.state));
        if (!accepted) throw bad("当前批次状态不允许此操作");
        for (Target existing : batch.targets) for (Attempt a : existing.attempts) if (requestId.equals(a.id)) throw bad("操作编号已使用");
        Attempt a = new Attempt();
        a.id = requestId;
        a.command = command;
        a.previousState = batch.state;
        a.status = "PENDING";
        a.startedAt = Instant.now().toString();
        target.attempts.add(a);
        batch.index = at;
        batch.state = "RUNNING";
        save(batch);
        return new Dispatch(batch, target, a);
    }

    public synchronized Target selected(String id, String command, String nodeId) throws IOException {
        Batch b = get(id);
        Target t = b.targets.get(allowedIndex(b, command));
        if (!t.nodeId.equals(nodeId)) throw bad("当前操作不对应这一台服务器");
        return t;
    }

    private static int allowedIndex(Batch b, String command) {
        int next = b.index + ("NEXT".equals(command) && "CONFIRM".equals(b.state) ? 1 : 0);
        if (next<0 || next >= b.targets.size()) throw bad("没有下一台服务器");
        return next;
    }

    public synchronized Batch rejected(String id, String requestId, String reason) throws IOException {
        Batch batch = get(id);
        Attempt a = last(batch.targets.get(batch.index));
        if (a == null || !requestId.equals(a.id) || !("RUNNING".equals(batch.state) || "CHECK".equals(batch.state))) return batch;
        a.submissionPossible = false;
        a.forwarding = false;
        a.nodeStage = null;
        a.message = reason;
        if ("FAILED".equals(a.previousState) || "RECOVERED".equals(a.previousState)) {
            a.status = "NOT_ADMITTED";
            a.finishedAt = Instant.now().toString();
            batch.state = a.previousState;
        } else {
            batch.state = "CHECK";
        }
        return save(batch);
    }

    public synchronized void submitting(String id, String requestId) throws IOException {
        Batch b = get(id);
        Attempt a = last(b.targets.get(b.index));
        if (a == null || !requestId.equals(a.id) || !("RUNNING".equals(b.state) || "CHECK".equals(b.state))) throw bad("当前操作已结束");
        a.submissionPossible = true;
        a.forwarding = false;
        save(b);
    }

    public synchronized Batch unavailable(String id, String requestId, String message) throws IOException {
        Batch b = get(id);
        Attempt last = last(b.targets.get(b.index));
        if (last != null && requestId.equals(last.id) && ("RUNNING".equals(b.state) || "CHECK".equals(b.state))) {
            b.state = "CHECK";
            last.forwarding = false;
            last.nodeStage = null;
            last.message = message;
            return save(b);
        }
        return b;
    }

    public synchronized Batch observe(String id, String requestId, String status, String message) throws IOException {
        return observe(id, requestId, status, message, null);
    }

    public synchronized Batch observe(String id, String requestId, String status, String message, String warning) throws IOException {
        return observe(id, requestId, status, message, warning, null);
    }

    public synchronized Batch observe(String id, String requestId, String status, String message, String warning, String nodeStage) throws IOException {
        Batch b = get(id);
        Attempt a = last(b.targets.get(b.index));
        if (a == null || !requestId.equals(a.id) || !("RUNNING".equals(b.state) || "CHECK".equals(b.state))) return b;
        String previousState = b.state;
        if ("RUNNING".equals(status) || "PENDING".equals(status)) {
            b.state = "RUNNING";
        } else if ("SUCCESS".equals(status) || "SUCCEEDED".equals(status)) {
            b.state = "ROLLBACK".equals(a.command) ? "RECOVERED" : b.index + 1 == b.targets.size() ? "DONE" : "CONFIRM";
        } else if ("FAILED".equals(status) || "INTERRUPTED".equals(status)) {
            b.state = "FAILED";
        } else return b;
        String nextStage = "RUNNING".equals(status) ? (nodeStage == null ? a.nodeStage : nodeStage) : null;
        if (status.equals(a.status) && Objects.equals(message, a.message) && Objects.equals(nextStage, a.nodeStage) && "RUNNING".equals(previousState)
                && "RUNNING".equals(b.state)) return b;
        a.status = status;
        a.forwarding = false;
        a.nodeStage = nextStage;
        a.message = message;
        a.warning = warning;
        if (!"RUNNING".equals(b.state)) a.finishedAt = Instant.now().toString();
        return save(b);
    }

    public synchronized Batch end(String id) throws IOException {
        Batch b = get(id);
        if ("RUNNING".equals(b.state) || ("CHECK".equals(b.state)
                && last(b.targets.get(b.index)).submissionPossible)) throw bad("请先核对当前台的执行结果");
        if ("DONE".equals(b.state) || "ENDED".equals(b.state)) return b;
        b.state = "ENDED";
        return save(b);
    }

    public synchronized Batch cleanArtifact(String id) throws IOException {
        Batch batch = get(id);
        if (!"DONE".equals(batch.state) && !"ENDED".equals(batch.state)) {
            throw bad("批次结束后才能清理上传包");
        }
        if (batch.cleanedAt != null) return batch;
        Path directory = directory(id);
        Path source = artifact(id);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !directory.toRealPath().getParent().equals(root.toRealPath())
                || (Files.exists(source, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))) {
            throw bad("批次上传包路径已变化，未清理");
        }
        Files.deleteIfExists(source);
        batch.cleanedAt = Instant.now().toString();
        return save(batch);
    }

    public synchronized List<Batch> list() throws IOException {
        List<Batch> all = new ArrayList<>();
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(root)) {
            for (Path d : dirs) if (Files.isRegularFile(d.resolve("batch.json"),
                    LinkOption.NOFOLLOW_LINKS)) all.add(get(d.getFileName().toString()));
        }
        all.sort(Comparator.comparing((Batch b) -> PackageHistory.timestamp(b.createdAt)).reversed());
        return all;
    }

    public synchronized Batch get(String id) throws IOException {
        Path f = directory(id).resolve("batch.json");
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) throw bad("批次不存在");
        Batch b = JSON.readValue(f.toFile(), Batch.class);
        Transfer latest = liveTransfers.get(id);
        if (latest != null) {
            Attempt a = last(b.targets.get(b.index));
            if (a != null && latest.attempt.equals(a.id)) {
                a.transferredBytes = latest.bytes;
                a.forwarding = !a.submissionPossible && a.finishedAt == null && "PENDING".equals(a.status);
            }
        }
        return b;
    }

    // Chunk acknowledgements live in memory. The next normal state transition checkpoints the last receipt.
    public synchronized void transferred(String batchId, String attemptId, long confirmedBytes) {
        liveTransfers.put(batchId, new Transfer(attemptId, confirmedBytes));
    }

    public synchronized void finishTransfer(String batchId, String attemptId) {
        Transfer latest = liveTransfers.get(batchId);
        if (latest != null && latest.attempt.equals(attemptId)) liveTransfers.remove(batchId);
    }

    public Path artifact(String id) {
        return directory(id).resolve("artifact.bin");
    }

    private Batch save(Batch b) throws IOException {
        b.updatedAt = Instant.now().toString();
        Path dir = directory(b.id), temp = Files.createTempFile(dir, "journal-", ".tmp");
        try {
            JSON.writeValue(temp.toFile(), b);
            atomicReplace(temp, dir.resolve("batch.json"));
        } finally {
            Files.deleteIfExists(temp);
        }
        return b;
    }

    private Path directory(String id) {
        return root.resolve(uuid(id));
    }

    private static String uuid(String value) {
        if (value == null || !value.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) throw bad("编号格式无效");
        return value;
    }

    static void atomicReplace(Path from, Path to) throws IOException {
        try (java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(from, StandardOpenOption.WRITE)) {
            out.force(true);
        }
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte b : bytes) result.append(String.format("%02x", b));
        return result.toString();
    }

    private static Attempt last(Target t) {
        return t.attempts.isEmpty() ? null : t.attempts.get(t.attempts.size()-1);
    }

    private static IllegalArgumentException bad(String message) {
        return new IllegalArgumentException(message);
    }

}
