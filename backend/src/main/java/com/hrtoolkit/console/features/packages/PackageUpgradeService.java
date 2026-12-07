package com.hrtoolkit.console.features.packages;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.middleware.MiddlewareRuntime;
import com.hrtoolkit.console.features.records.ExecutionArtifact;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.charset.Charset;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class PackageUpgradeService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PackageUpgradeService.class);
    private static final Duration UPLOAD_IDLE_TIMEOUT = Duration.ofMinutes(2);
    private final ScheduledExecutorService uploadCleaner = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread worker = new Thread(task, "hr-toolkit-package-upload-cleanup");
        worker.setDaemon(true);
        return worker;
    });
    private boolean closed;
    private String uploadCleanupError;
    private final Map<String, Instant> canceledUploadIds = new LinkedHashMap<>();
    public static final long MAX_UPLOAD = 1536L * 1024L * 1024L;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter VERSION = DateTimeFormatter.ofPattern("MMddHHmm").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter RETAINED_FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS").withZone(ZoneId.systemDefault());
    private final ToolkitConfig config; private final YamlConfigStore configStore; private final Path root, uploads, versions, jobs, recordsFile, activeMarker;
    private final MiddlewareRuntime middleware; private final InterfacePackageRuntime interfaceRuntime;
    private final ExecutionRecordService executionRecords; private final Executor executor; private final Supplier<Instant> clock;
    private final List<StoredRecord> history = new ArrayList<StoredRecord>(); private final Map<String,Uploaded> ready = new LinkedHashMap<String,Uploaded>();
    private volatile Upload activeUpload; private volatile MutableJob activeJob;
    private final PackageUpgradeView.Job previousJob;
    private final boolean retainInterrupted;

    public PackageUpgradeService(ToolkitConfig config,Path workDirectory,MiddlewareRuntime middleware,
                                 InterfacePackageRuntime interfaceRuntime,ExecutionRecordService records,Executor executor,Supplier<Instant> clock){
        this(config,null,workDirectory,middleware,interfaceRuntime,records,executor,clock);
    }

    public PackageUpgradeService(ToolkitConfig config,YamlConfigStore configStore,Path workDirectory,MiddlewareRuntime middleware,
                                 InterfacePackageRuntime interfaceRuntime,ExecutionRecordService records,Executor executor,Supplier<Instant> clock){
        this(config, configStore, workDirectory, middleware, interfaceRuntime, records, executor, clock, false);
    }

    public PackageUpgradeService(ToolkitConfig config, YamlConfigStore configStore, Path workDirectory,
                                 MiddlewareRuntime middleware, InterfacePackageRuntime interfaceRuntime,
                                 ExecutionRecordService records, Executor executor, Supplier<Instant> clock,
                                 boolean retainInterrupted) {
        this.retainInterrupted = retainInterrupted;
        this.config=config;this.configStore=configStore;this.middleware=middleware;this.interfaceRuntime=interfaceRuntime;this.executionRecords=records;this.executor=executor;this.clock=clock;
        this.root=workDirectory.toAbsolutePath().normalize().resolve("package-upgrade");this.uploads=root.resolve("uploads");this.versions=root.resolve("versions");this.jobs=root.resolve("jobs");this.recordsFile=root.resolve("records.json");this.activeMarker=root.resolve("active-job.json");
        try{Files.createDirectories(uploads);Files.createDirectories(versions);Files.createDirectories(jobs);if(Files.isRegularFile(recordsFile))history.addAll(JSON.readValue(recordsFile.toFile(),new TypeReference<List<StoredRecord>>(){}));}
        catch(IOException exception){throw new IllegalStateException("程序包升级工作目录初始化失败",exception);}
        associateLegacyBinding();
        recoverInterruptedJob();
        previousJob = readPreviousJob();
        try {
            for (String name : Arrays.asList("frontend.uploading", "war.uploading", "interface.uploading", "inject.uploading",
                    "frontend.zip", "war.war", "interface.jar", "inject.war"))
                Files.deleteIfExists(uploads.resolve(name));
        } catch (IOException exception) {
            throw new IllegalStateException("中断的程序包上传清理失败", exception);
        }
        uploadCleaner.scheduleWithFixedDelay(() -> {
            try { cleanupExpiredUpload(); }
            catch (Exception failure) { LOG.warn("中断的程序包上传清理失败，将再次尝试", failure); }
        }, 30, 30, TimeUnit.SECONDS);
    }

    public synchronized PackageUpgradeView view() {
        return view(activeJob == null ? previousJob : activeJob.view());
    }

    private PackageUpgradeView view(PackageUpgradeView.Job job) {
        try { cleanupExpiredUpload(); }
        catch (IllegalStateException failure) { /* Keep the failed cleanup visible with its cancellation action. */ }
        ToolkitConfig current = retainInterrupted ? snapshotBinding() : config;
        ToolkitConfig.InterfacePackage api = current.getInitialization().getInterfacePackage();
        Map<String, PackageUpgradeView.PackageState> states = packageStates(current);
        Set<String> selected = availableVersions();
        List<PackageUpgradeView.Record> values = new ArrayList<>();
        for (StoredRecord record : history) {
            PackageUpgradeView.Record row = record.view();
            PackageUpgradeView.PackageState state = states.get(record.kind);
            row.setDownloadable(selected.contains(record.id) && state != null
                    && matchesBinding(record, current, state) && retainedArtifact(record) != null);
            values.add(row);
        }
        return new PackageUpgradeView(Collections.unmodifiableMap(states), job,Collections.unmodifiableList(values),
                new PackageUpgradeView.InterfaceSettings(current.getInitialization().isInterfaceEnabled(),api.isVerified(),api.getJarPath(),api.getConfigPath(),api.getStartCommand(),api.getPort(),api.getHealthUrl(),api.getStartupTimeoutSeconds()),clock.get().toString(),
                pendingUpload());}

    public synchronized PackageUpgradeView.Upload beginUpload(String rawKind, String name, long size) {
        return beginUpload(rawKind, name, size, UUID.randomUUID().toString());
    }

    public synchronized PackageUpgradeView.Upload beginUpload(String rawKind, String name, long size, String id) {
        requireOpen();
        requireNoUnconfirmedOperation();
        String kind = kind(rawKind);
        cleanupExpiredUpload();
        if (pendingUpload() != null) throw new IllegalArgumentException("已有程序包正在上传，可先取消旧上传再重新选择");
        if (activeJob != null && activeJob.running()) throw new IllegalArgumentException("程序包任务正在执行");
        if (id == null || !id.matches("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}"))
            throw new IllegalArgumentException("上传会话编号无效");
        pruneCanceledUploads();
        if (canceledUploadIds.containsKey(id)) throw new IllegalArgumentException("该上传已取消，请重新选择程序包");
        if (ready.values().stream().anyMatch(upload -> id.equals(upload.uploadId))) {
            throw new IllegalArgumentException("上传会话编号已使用，请重新选择程序包");
        }
        validateName(kind, name);
        if (size <= 0 || size > MAX_UPLOAD) throw new IllegalArgumentException("文件为空或超过 1.5 GB");
        Path temp = uploads.resolve(kind.toLowerCase() + ".uploading");
        try { Files.deleteIfExists(temp); Files.createFile(temp); }
        catch (IOException failure) { throw new IllegalArgumentException("上传临时文件创建失败", failure); }
        activeUpload = new Upload(id, kind, name, size, temp, clock.get());
        return activeUpload.view("UPLOADING", "等待上传");
    }

    public synchronized PackageUpgradeView.Upload appendUpload(String id, long offset, byte[] data) {
        Upload upload = requireUpload(id);
        if (offset != upload.uploaded) {
            cancelInternal();
            throw new IllegalArgumentException("上传分片偏移不连续，请重新上传");
        }
        if (data == null || data.length == 0 || data.length > upload.total - upload.uploaded) {
            cancelInternal();
            throw new IllegalArgumentException("上传分片大小无效，请重新上传");
        }
        try (FileChannel channel = FileChannel.open(upload.temp, StandardOpenOption.WRITE)) {
            channel.position(offset);
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) channel.write(buffer);
            upload.uploaded += data.length;
            upload.lastActivity = clock.get();
            return upload.view("UPLOADING", "上传中");
        } catch (IOException failure) {
            cancelInternal();
            throw new IllegalArgumentException("程序包上传失败，请重新上传", failure);
        }
    }

    public synchronized PackageUpgradeView completeUpload(String id) {
        return completeUpload(id, false);
    }

    public synchronized PackageUpgradeView completeUpload(String id, boolean awaitAcknowledgement) {
        Upload upload = requireUpload(id);
        if (upload.uploaded != upload.total) {
            cancelInternal();
            throw new IllegalArgumentException("程序包尚未完整上传，请重新上传");
        }
        try {
            Validation validation = validate(upload.kind, upload.temp);
            String extension = extension(upload.name);
            Path target = uploads.resolve(upload.kind.toLowerCase() + extension);
            Files.move(upload.temp, target, StandardCopyOption.REPLACE_EXISTING);
            ready.put(upload.kind, new Uploaded(upload.kind, upload.name, target, validation.version, clock.get(), validation.sha256, upload.id, !awaitAcknowledgement));
            activeUpload = null;
            return view();
        } catch (Exception failure) {
            cancelInternal();
            throw new IllegalArgumentException("程序包检查失败：" + message(failure), failure);
        }
    }

    public synchronized PackageUpgradeView acknowledgeUpload(String id) {
        return acknowledgeUpload(id, () -> true);
    }

    public synchronized PackageUpgradeView acknowledgeUpload(String id, java.util.function.BooleanSupplier authorized) {
        cleanupExpiredUpload();
        for (Uploaded upload : ready.values()) {
            if (id.equals(upload.uploadId) && !upload.canceled) {
                if (!authorized.getAsBoolean()) {
                    cancelUpload(id);
                    throw new IllegalArgumentException("程序包上传授权已收回");
                }
                upload.confirmed = true;
                return view();
            }
        }
        throw new IllegalArgumentException("上传已中断或结束，请重新上传");
    }

    public synchronized PackageUpgradeView.Upload cancelUpload(String id) {
        rememberCanceledUpload(id);
        if (activeUpload != null && activeUpload.id.equals(id)) {
            Upload upload = activeUpload;
            cancelInternal();
            return upload.view("CANCELED", "上传已取消，请重新选择程序包");
        }
        for (Uploaded upload : new ArrayList<>(ready.values())) {
            if (id.equals(upload.uploadId)) {
                upload.canceled = true;
                discardCompletedUpload(upload);
                return new PackageUpgradeView.Upload(id, "CANCELED", "上传已取消，请重新选择程序包", 0, 0);
            }
        }
        return new PackageUpgradeView.Upload(id, "CANCELED", "上传已结束", 0, 0);
    }

    public synchronized PackageUpgradeView.Upload cancelUpload(String id, String rawKind) {
        String expectedKind = kind(rawKind);
        if (activeUpload != null && activeUpload.id.equals(id) && !activeUpload.kind.equals(expectedKind))
            throw new IllegalArgumentException("程序包上传类型不一致");
        for (Uploaded upload : ready.values()) {
            if (id.equals(upload.uploadId) && !upload.kind.equals(expectedKind))
                throw new IllegalArgumentException("程序包上传类型不一致");
        }
        return cancelUpload(id);
    }

    public synchronized void cleanupExpiredUpload() {
        if (activeUpload != null && (activeUpload.canceled
                || !clock.get().isBefore(activeUpload.lastActivity.plus(UPLOAD_IDLE_TIMEOUT)))) {
            rememberCanceledUpload(activeUpload.id);
            cancelInternal();
        }
        for (Uploaded upload : new ArrayList<>(ready.values())) {
            if (!upload.confirmed && !clock.get().isBefore(upload.at.plus(UPLOAD_IDLE_TIMEOUT))) {
                rememberCanceledUpload(upload.uploadId);
                upload.canceled = true;
            }
            if (upload.canceled) discardCompletedUpload(upload);
        }
    }

    private PackageUpgradeView.Upload pendingUpload() {
        if (activeUpload != null) return activeUpload.view(
                activeUpload.canceled ? "CLEANUP_FAILED" : "UPLOADING",
                activeUpload.canceled ? uploadCleanupError : "上传中");
        for (Uploaded upload : ready.values()) {
            if (upload.canceled || !upload.confirmed) return new PackageUpgradeView.Upload(upload.uploadId,
                    upload.canceled ? "CLEANUP_FAILED" : "AWAITING_ACK",
                    upload.canceled ? uploadCleanupError : "等待页面确认上传完成",
                    size(upload.path), size(upload.path), upload.kind, upload.name);
        }
        return null;
    }

    private void discardCompletedUpload(Uploaded upload) {
        try { Files.deleteIfExists(upload.path); }
        catch (IOException failure) {
            uploadCleanupError = "上传文件清理失败，请重试取消";
            throw new IllegalStateException(uploadCleanupError, failure);
        }
        ready.remove(upload.kind);
        uploadCleanupError = null;
    }

    private void rememberCanceledUpload(String id) {
        pruneCanceledUploads();
        canceledUploadIds.put(id, clock.get());
        if (canceledUploadIds.size() > 256) canceledUploadIds.remove(canceledUploadIds.keySet().iterator().next());
    }

    private void pruneCanceledUploads() {
        Instant cutoff = clock.get().minus(UPLOAD_IDLE_TIMEOUT);
        canceledUploadIds.entrySet().removeIf(entry -> entry.getValue().isBefore(cutoff));
    }
    public synchronized String uploadKind(String id) {
        cleanupExpiredUpload();
        if (activeUpload != null && activeUpload.id.equals(id)) return activeUpload.kind;
        for (Uploaded upload : ready.values()) {
            if (id.equals(upload.uploadId) && !upload.canceled) return upload.kind;
        }
        throw new IllegalArgumentException("上传已中断或结束，请重新上传");
    }
    public synchronized PackageUpgradeView saveInterfaceSettings(boolean enabled,String jarPath,String configPath,
                                                                  String startCommand,Integer port,String healthUrl){
        return saveInterfaceSettings(enabled,jarPath,configPath,startCommand,port,healthUrl,null);
    }
    public synchronized PackageUpgradeView saveInterfaceSettings(boolean enabled,String jarPath,String configPath,
                                                                  String startCommand,Integer port,String healthUrl,Integer timeoutSeconds){
        ToolkitConfig.InterfacePackage value=config.getInitialization().getInterfacePackage();
        if(!enabled){config.getInitialization().setInterfaceEnabled(false);value.setVerified(false);
            config.getInitialization().getModules().put("INTERFACE",new ToolkitConfig.ModuleState("SKIPPED","接口包功能已关闭","",clock.get().toString()));
            persistConfig();return view();}
        Path jar=path(jarPath);Path application=path(configPath);
        if(jar==null||jar.getParent()==null||!Files.isDirectory(jar.getParent())||!Files.isWritable(jar.getParent()))
            throw new IllegalArgumentException("接口包所在目录不存在或当前不可写");
        if(!Files.isRegularFile(application)||!Files.isReadable(application))
            throw new IllegalArgumentException("接口配置文件不存在或当前不可读");
        if(startCommand==null||startCommand.trim().isEmpty())throw new IllegalArgumentException("接口启动命令不能为空");
        if(port==null||port<1||port>65535)throw new IllegalArgumentException("请填写有效的接口监听端口");
        int timeout=timeoutSeconds==null?value.getStartupTimeoutSeconds():timeoutSeconds;
        if(timeout<30||timeout>1800)throw new IllegalArgumentException("接口启动等待时间应为 30 至 1800 秒");
        if(Files.isRegularFile(jar)){try{validate("INTERFACE",jar);}catch(Exception exception){throw new IllegalArgumentException("现有接口包校验失败："+message(exception),exception);}}
        value.setJarPath(jar.toString());value.setConfigPath(application.toString());value.setStartCommand(startCommand.trim());
        value.setPort(port);value.setHealthUrl(healthUrl==null?null:healthUrl.trim());value.setVerified(true);
        value.setStartupTimeoutSeconds(timeout);
        config.getInitialization().setInterfaceEnabled(true);
        config.getInitialization().getModules().put("INTERFACE",new ToolkitConfig.ModuleState("PASSED","接口包配置已验证","路径检查通过；未启动接口进程",clock.get().toString()));
        persistConfig();return view();
    }
    public synchronized PackageUpgradeView start(String rawKind, boolean clearRedis, String executorName) {
        return start(rawKind, clearRedis, executorName, UUID.randomUUID().toString());
    }

    public synchronized PackageUpgradeView start(String rawKind, boolean clearRedis, String executorName, String requestId) {
        return start(rawKind, clearRedis, executorName, requestId, null, () -> { });
    }

    public synchronized PackageUpgradeView start(String rawKind, boolean clearRedis, String executorName, String requestId,
                                                 String expectedRevision, Runnable beforeAdmission) {
        return start(rawKind, clearRedis, executorName, requestId, expectedRevision, beforeAdmission, null);
    }

    public synchronized PackageUpgradeView start(String rawKind, boolean clearRedis, String executorName, String requestId,
                                                 String expectedRevision, Runnable beforeAdmission, String batchId) {
        String kind = kind(rawKind);
        String signature = "UPGRADE:" + kind + ":" + clearRedis
                + (expectedRevision == null ? "" : ":" + expectedRevision) + (batchId==null?"":":batch:"+batchId);
        PackageUpgradeView retry = previousRequest(requestId, signature);
        if (retry != null) return retry;
        requireReady(kind);
        ToolkitConfig target = snapshotBinding();
        requireAvailable(kind, target);
        requireIdle();
        Uploaded upload = ready.get(kind);
        if (expectedRevision != null && !expectedRevision.equals(upload.sha256)) {
            throw new IllegalArgumentException("待升级程序包已变更，请刷新并重新确认");
        }
        beforeAdmission.run();
        submit(requestId, signature, kind, "UPGRADE", executorName, target, upload.path, "WAR".equals(kind), upload.name, upload.sha256, null, batchId);
        upload.uploadId = null;
        if (retainInterrupted && expectedRevision != null) ready.remove(kind);
        return view();
    }

    public synchronized PackageUpgradeView rollback(String recordId, String executorName) {
        StoredRecord source = record(recordId);
        return rollback(recordId, source.kind, executorName, UUID.randomUUID().toString());
    }

    public synchronized PackageUpgradeView rollback(String recordId, String rawKind, String executorName, String requestId) {
        return rollback(recordId, rawKind, executorName, requestId, () -> { });
    }

    public synchronized PackageUpgradeView rollback(String recordId, String rawKind, String executorName, String requestId,
                                                    Runnable beforeAdmission) {
        String kind = kind(rawKind);
        String signature = "ROLLBACK:" + kind + ":" + recordId;
        PackageUpgradeView retry = previousRequest(requestId, signature);
        if (retry != null) return retry;
        StoredRecord source = record(recordId);
        if (!kind.equals(source.kind)) throw new IllegalArgumentException("回滚程序包类型不一致");
        if ("INJECT".equals(kind)) throw new IllegalArgumentException("WAR 配置注入不支持回滚");
        Path artifact = retainedArtifact(source);
        if (!"SUCCEEDED".equals(source.status) || artifact == null) {
            throw new IllegalArgumentException("该历史版本不可回滚，备份包可能已清理");
        }
        ToolkitConfig target = snapshotBinding();
        requireAvailable(kind, target);
        if (source.targetPath != null && !matchesBinding(source, target, packageStates(target).get(kind))) {
            throw new IllegalArgumentException("当前绑定与历史版本部署路径不同");
        }
        requireIdle();
        beforeAdmission.run();
        submit(requestId, signature, kind, "ROLLBACK", executorName, target, artifact, false, source.packageName, source.sha256, null, null);
        return view();
    }

    public synchronized PackageUpgradeView recoverWar(String failedId, String action, String actor, String requestId,
                                                       Runnable beforeAdmission) {
        return recoverWar(failedId,action,actor,requestId,beforeAdmission,null);
    }

    public synchronized PackageUpgradeView recoverWar(String failedId, String action, String actor, String requestId,
                                                       Runnable beforeAdmission, String batchId) {
        return recoverInstalled("WAR",failedId,action,actor,requestId,beforeAdmission,batchId);
    }

    public synchronized PackageUpgradeView recoverInstalled(String kind,String failedId,String action,String actor,
                                                          String requestId,Runnable beforeAdmission,String batchId) {
        if (!Arrays.asList("WAR","FRONTEND","INTERFACE").contains(kind)) throw new IllegalArgumentException("该包类型不支持恢复");
        if ("RESTART".equals(action)&&!"WAR".equals(kind)) throw new IllegalArgumentException("只有 WAR 支持仅重启");
        if (!Arrays.asList("RESTART", "ROLLBACK", "RETRY").contains(action)) {
            throw new IllegalArgumentException("不支持的程序包恢复操作");
        }
        String signature = "RECOVER:" + action + ":" + failedId + ("WAR".equals(kind)?"":":"+kind) + (batchId==null?"":":batch:"+batchId);
        PackageUpgradeView duplicate = previousRequest(requestId, signature, true);
        if (duplicate != null) return duplicate;
        StoredRecord selected = record(failedId);
        if (!kind.equals(selected.kind) || !Arrays.asList("FAILED", "INTERRUPTED").contains(selected.status)) {
            throw new IllegalArgumentException("请选择对应类型的失败或中断记录");
        }
        StoredRecord origin = selected.recoveryOf == null ? selected : record(selected.recoveryOf);
        if (origin.targetPath == null || origin.sha256 == null) {
            throw new IllegalArgumentException("该历史任务没有完整的恢复依据");
        }
        for (StoredRecord item : history) {
            if (origin.id.equals(item.id)) break;
            if (!kind.equals(item.kind) || "BASELINE".equals(item.operation) || !origin.targetPath.equals(item.targetPath)) continue;
            if (!origin.id.equals(item.recoveryOf)) throw new IllegalArgumentException("该应用已有后续升级，请使用当前任务处理");
            if ("SUCCEEDED".equals(item.status) && !("ROLLBACK".equals(item.operation) && "RETRY".equals(action))) {
                throw new IllegalArgumentException("该任务已处理，请核对当前版本");
            }
            break; // Only the latest attempt in this recovery chain describes the present situation.
        }
        cleanupExpiredUpload();
        if (pendingUpload() != null || (activeJob != null && activeJob.running())) {
            throw new IllegalArgumentException("已有程序包任务或上传正在执行");
        }
        if (Files.exists(activeMarker)) {
            try {
                Map<String,String> marker = JSON.readValue(activeMarker.toFile(), new TypeReference<Map<String,String>>(){});
                StoredRecord fenced = record(marker.get("id"));
                if (!"INTERRUPTED".equals(fenced.status) || !(origin.id.equals(fenced.id) || origin.id.equals(fenced.recoveryOf)))
                    throw new IllegalArgumentException("其他程序包任务仍待核查");
            } catch (IOException failure) {
                throw new IllegalArgumentException("无法核对中断任务标记", failure);
            }
        }
        ToolkitConfig binding = snapshotBinding();
        requireAvailable(kind, binding);
        if (!matchesBinding(origin, binding, packageStates(binding).get(kind)))
            throw new IllegalArgumentException("程序包部署路径已改变，拒绝恢复其他目标");
        if("WAR".equals(kind)) requireRecoveryTarget(origin, binding, action);
        StoredRecord artifact = origin;
        if ("ROLLBACK".equals(action)) {
            if (blank(origin.baselineRecordId)) throw new IllegalArgumentException("该次尝试没有可恢复的升级前版本");
            artifact = record(origin.baselineRecordId);
        }
        Path source = retainedArtifact(artifact);
        if (source == null) throw new IllegalArgumentException("恢复所需版本文件不可用");
        beforeAdmission.run();
        submit(requestId, signature, kind, action, actor, binding, source, "WAR".equals(kind) && "RETRY".equals(action),
                artifact.packageName, artifact.sha256, origin, batchId);
        return view();
    }

    private void requireRecoveryTarget(StoredRecord attempt, ToolkitConfig binding, String action) {
        StoredRecord origin = attempt.recoveryOf == null ? attempt : record(attempt.recoveryOf);
        Path target = warTarget(binding);
        if (!target.toString().equals(origin.targetPath)) throw new IllegalArgumentException("Tomcat 绑定已改变，拒绝恢复其他目标");
        try {
            if (!Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("当前 WAR 不存在或不是普通文件，请核对现场");
            }
            String digest = sha256(target);
            boolean planned = origin.replacementPlanned;
            for (StoredRecord related : history) {
                if (origin.id.equals(related.recoveryOf) && "RETRY".equals(related.operation) && related.replacementPlanned) planned = true;
            }
            boolean installed = planned && digest.equals(origin.sha256);
            boolean oldVersion = digest.equals(origin.initialWarHash);
            if (!installed && ("RESTART".equals(action) || !oldVersion)) {
                throw new IllegalArgumentException("当前 WAR 与本次任务不符，请核对现场");
            }
        } catch (IOException failure) {
            throw new IllegalArgumentException("当前 WAR 无法核验", failure);

        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalArgumentException("无法校验 WAR 摘要", failure);
        }
    }

    private PackageUpgradeView previousRequest(String id, String signature) {
        return previousRequest(id, signature, false);
    }

    private PackageUpgradeView previousRequest(String id, String signature, boolean recovery) {
        requireOpen();
        if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw new IllegalArgumentException("程序包请求编号无效");
        }
        if (activeJob != null && activeJob.id.equals(id)) {
            if (!signature.equals(activeJob.signature)) throw requestConflict();
            return view();
        }
        for (StoredRecord record : history) {
            if (!id.equals(record.id)) continue;
            if (!signature.equals(record.requestSignature)) throw requestConflict();
            return view(restoreJob(record));
        }
        if (!recovery) requireNoUnconfirmedOperation();
        return null;
    }

    private static IllegalArgumentException requestConflict() {
        return new IllegalArgumentException("程序包请求编号已对应另一项操作");
    }

    private void requireOpen() {
        if (closed) throw new IllegalArgumentException("程序包服务已关闭");
    }

    private void requireNoUnconfirmedOperation() {
        if (retainInterrupted && Files.exists(activeMarker) && (activeJob == null || !activeJob.running())) {
            throw new IllegalArgumentException("有程序包任务待核查，请查看执行记录");
        }
    }

    private ToolkitConfig snapshotBinding() {
        if (retainInterrupted && configStore != null) {
            try {
                return configStore.load();
            } catch (IOException failure) {
                throw new IllegalStateException("无法读取节点当前配置", failure);
            }
        }
        ToolkitConfig target = new ToolkitConfig();
        target.setInitializationState(config.getInitializationState());
        target.setInitialization(JSON.convertValue(config.getInitialization(), ToolkitConfig.Initialization.class));
        return target;
    }

    private void submit(String id, String signature, String kind, String operation, String executorName,
                        ToolkitConfig target, Path source, boolean clearRedis, String packageName, String expectedHash,
                        StoredRecord failed, String batchId) {
        MutableJob job = new MutableJob(id, signature, kind, operation, executorName, clock.get(), jobs.resolve(id + ".log"));
        StoredRecord attempt = new StoredRecord();
        job.attempt = attempt;
        attempt.id = id;
        attempt.kind = kind;
        attempt.operation = operation;
        attempt.executor = executorName;
        attempt.applicationName = target.getInitialization().getApplicationName();
        attempt.batchId = batchId;
        attempt.requestSignature = signature;
        attempt.startedAt = job.startedAt.toString();
        attempt.logPath = job.recoveryLog.toString();
        attempt.status = "RUNNING";
        attempt.message = "程序包任务已受理";
        attempt.packageName = blank(packageName) ? source.getFileName().toString() : packageName;
        attempt.bindingConfig = target.getInitialization().getApplicationConfigPath();
        attempt.targetPath = packageStates(target).get(kind).getCurrentPath();
        attempt.recoveryOf = failed == null ? null : failed.id;
        attempt.baselineRecordId = failed == null ? null : failed.baselineRecordId;
        attempt.version = version(source);
        attempt.sizeBytes = size(source);
        attempt.sha256 = expectedHash;
        history.add(0, attempt);
        try {
            persist();
        } catch (RuntimeException failure) {
            history.remove(attempt);
            throw failure;
        }
        Map<String,String> priorFence = null;
        Path admitted = null;
        try {
            if (failed != null && Files.isRegularFile(activeMarker)) {
                priorFence = JSON.readValue(activeMarker.toFile(), new TypeReference<Map<String,String>>(){});
            }
            Files.createFile(job.recoveryLog);
            writeActiveMarker(job);
            activeJob = job;
            if ("WAR".equals(kind) && regular(warTarget(target))) attempt.initialWarHash = sha256(warTarget(target));
            Path copied = retain(kind, source, job.startedAt);
            String actualHash = sha256(copied);
            if (expectedHash != null && !expectedHash.equals(actualHash)) {
                Files.deleteIfExists(copied);
                throw new IllegalArgumentException("程序包内容已改变，请重新核对");
            }
            admitted = copied;
            attempt.sha256 = actualHash;
            attempt.packagePath = copied.toString();
            persist();
            executor.execute(() -> run(job, target, copied, clearRedis));
        } catch (Exception failure) {
            job.line("任务未启动：" + message(failure));
            job.finish("FAILED", "任务未启动：" + message(failure), clock.get());
            store(job, admitted, admitted);
            if (activeJob == job) {
                if (priorFence == null) clearActiveMarker();
                else try { writeJsonAtomically(activeMarker, priorFence); }
                catch (IOException restoreFailure) { throw new IllegalStateException("无法恢复上次任务标记", restoreFailure); }
            }
            throw new IllegalArgumentException(job.message, failure);
        }
    }

    public synchronized Path log(String id) { return checkedLog(record(id)); }
    public synchronized Map<String, String> versionArtifact(String id, String requestedKind) throws IOException {
        StoredRecord row = record(id);
        String kind = kind(requestedKind);
        if (!kind.equals(row.kind) || !availableVersions().contains(id))
            throw new IllegalArgumentException("该记录没有可下载的程序包");
        ToolkitConfig binding = snapshotBinding();
        if (!matchesBinding(row, binding, packageStates(binding).get(kind)))
            throw new IllegalArgumentException("该版本不属于当前节点绑定");
        Path file = retainedArtifact(row);
        if (file == null) throw new IllegalArgumentException("该版本包文件已清理");
        Map<String,String> result = new LinkedHashMap<>();
        result.put("path", file.toString());
        String identity = artifactIdentity(file);
        try {
            if (!blank(row.sha256) && !row.sha256.equals(sha256(file))) throw new IOException("留档程序包内容已变化");
        } catch (IOException failure) { throw failure; }
        catch (Exception failure) { throw new IOException("无法核对留档程序包", failure); }
        result.put("identity", identity);
        result.put("name", downloadName(row));
        return result;
    }

    private static boolean matchesBinding(StoredRecord row, ToolkitConfig binding, PackageUpgradeView.PackageState state) {
        return state.getCurrentPath().equals(row.targetPath) && java.util.Objects.equals(row.bindingConfig,
                binding.getInitialization().getApplicationConfigPath());
    }

    private void associateLegacyBinding() {
        String configPath = config.getInitialization().getApplicationConfigPath();
        if (blank(configPath)) return;
        String name = config.getInitialization().getApplicationName();
        Map<String,PackageUpgradeView.PackageState> states = packageStates(config);
        boolean changed = false;
        for (StoredRecord row : history) {
            PackageUpgradeView.PackageState state = states.get(row.kind);
            if (row.bindingConfig == null && state != null && state.getCurrentPath().equals(row.targetPath)
                    && (blank(row.applicationName) || java.util.Objects.equals(name, row.applicationName))) {
                row.bindingConfig = configPath;
                changed = true;
            }
        }
        if (changed) persist();
    }

    private static String historyBinding(StoredRecord row) {
        return row.kind + "|" + row.targetPath + "|" + (row.bindingConfig == null ? "" : row.bindingConfig);
    }

    private static String downloadName(StoredRecord row) {
        if (!blank(row.packageName) && !row.packageName.endsWith(".bak")) return row.packageName;
        if ("FRONTEND".equals(row.kind)) return "webapp.zip";
        return path(row.targetPath).getFileName().toString();
    }

    public synchronized Path injectedWar() {
        ToolkitConfig binding = retainInterrupted ? snapshotBinding() : config;
        Path file = injectTarget(binding);
        if (!retainInterrupted) {
            if (!regular(file)) throw new IllegalArgumentException("注入后的 WAR 不存在");
            return file;
        }
        return path(injectedArtifact().get("path"));
    }

    public synchronized Map<String, String> injectedArtifact() {
        ToolkitConfig binding = snapshotBinding();
        requireAvailable("INJECT", binding);
        Path file = injectTarget(binding);
        Path application = path(binding.getInitialization().getApplicationConfigPath());
        for (StoredRecord record : history) {
            if (!"INJECT".equals(record.kind)) continue;
            if ("SUCCEEDED".equals(record.status) && file != null && file.equals(path(record.injectedPath))
                    && application.equals(path(record.injectedConfig))
                    && record.injectedIdentity != null) {
                try {
                    if (record.injectedIdentity.equals(artifactIdentity(file))) {
                        Map<String, String> download = new LinkedHashMap<>();
                        download.put("path", file.toString());
                        download.put("identity", record.injectedIdentity);
                        return download;
                    }
                } catch (IOException unavailable) {
                    // The last generated output can have been removed or replaced.
                }
            }
            break;
        }
        throw new IllegalArgumentException("当前绑定没有可下载的已生成 WAR，请重新执行配置注入");
    }

    public static String artifactIdentity(Path file) throws IOException {
        BasicFileAttributes data = Files.readAttributes(file, BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (!data.isRegularFile()) throw new IOException("程序包产物不可用");
        return String.valueOf(data.fileKey()) + ":" + data.size() + ":" + data.lastModifiedTime();
    }

    private void run(MutableJob job, ToolkitConfig target, Path source, boolean clearRedis) {
        String status = "SUCCEEDED";
        boolean interrupted = false;
        String summary = "ROLLBACK".equals(job.operation) ? "版本回滚完成" : "程序包操作完成";
        try {
            if (!job.attempt.sha256.equals(sha256(source))) throw new IllegalArgumentException("留档程序包校验失败");
            cleanupUnreferencedVersions(job.kind);
            if ("RESTART".equals(job.operation)) {
                requireRecoveryTarget(job.attempt, target, "RESTART");
                job.stage("START", "RUNNING", "正在重启原目标 Tomcat 并验证 HR 应用", clock.get());
                middleware.bindTomcat(target).run("RESTART", listener(job));
                job.stage("START", "SUCCEEDED", "Tomcat 已就绪，HR 应用已响应", clock.get());
                job.attempt.warReplaced = true;
            } else if ("FRONTEND".equals(job.kind)) deployFrontend(job, target, source);
            else if ("WAR".equals(job.kind)) deployWar(job, target, source, clearRedis);
            else if ("INTERFACE".equals(job.kind)) deployInterface(job, target, source);
            else injectWar(job, target, source);
        } catch (Exception failure) {
            interrupted = retainInterrupted && (failure instanceof InterruptedException || Thread.currentThread().isInterrupted());
            status = interrupted ? "INTERRUPTED" : "FAILED";
            summary = interrupted ? "程序包任务已中断，请查看日志并核查现场" : message(failure);
            if (interrupted) Thread.interrupted();
            job.line(interrupted ? summary + "：" + message(failure) : "执行失败：" + summary);
            job.failRunningStages(summary, clock.get());
        }
        Path retained = source;
        synchronized (this) {
            job.finish(status, summary, clock.get());
            try {
                store(job, source, retained);
                if (!interrupted) clearActiveMarker();
            } catch (RuntimeException failure) {
                LOG.error("程序包结果或日志保存失败，保留任务标记", failure);
                job.finish("INTERRUPTED", "程序包任务结果无法确认，请查看日志并核查现场", clock.get());
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private PackageUpgradeView.Job readPreviousJob() {
        for (StoredRecord record : history) {
            if (!"BASELINE".equals(record.operation)) return restoreJob(record);
        }
        return null;
    }

    private PackageUpgradeView.Job restoreJob(StoredRecord record) {
        return new PackageUpgradeView.Job(record.id, record.kind, record.operation, record.status, record.message,
                readJobLog(record), record.startedAt, record.finishedAt,
                record.stages == null ? Collections.emptyList() : record.stages);
    }

    private String readJobLog(StoredRecord record) {
        try {
            Path artifact = checkedLog(record);
            try (InputStream input = Files.newInputStream(artifact);
                 ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int remaining = 1024 * 1024;
                while (remaining > 0) {
                    int read = input.read(buffer, 0, Math.min(remaining, buffer.length));
                    if (read < 0) break;
                    bytes.write(buffer, 0, read);
                    remaining -= read;
                }
                String log = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
                return remaining == 0 && input.read() >= 0 ? log + "\n日志较长，请下载查看完整内容。" : log;
            }
        } catch (IOException | IllegalArgumentException unavailable) {
            LOG.warn("无法读取程序包操作日志", unavailable);
            return "";
        }
    }

    private Path checkedLog(StoredRecord record) {
        Path file = path(record.logPath);
        if (file == null || !jobs.equals(file.getParent()) || Files.isSymbolicLink(jobs)
                || !file.getFileName().toString().matches("[a-f0-9-]{36}\\.log")
                || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("操作日志不存在");
        }
        return file;
    }

    private void recoverInterruptedJob() {
        StoredRecord pending = null;
        for (StoredRecord entry : history) if ("RUNNING".equals(entry.status)) { pending = entry; break; }
        if (pending == null && !Files.isRegularFile(activeMarker)) return;
        try {
            Map<String, String> marker;
            if (pending != null) {
                marker = new LinkedHashMap<>();
                marker.put("id", pending.id);
                marker.put("executor", pending.executor);
                marker.put("kind", pending.kind);
                marker.put("operation", pending.operation);
                marker.put("startedAt", pending.startedAt);
                marker.put("requestSignature", pending.requestSignature);
                writeJsonAtomically(activeMarker, marker);
            } else {
                marker = JSON.readValue(activeMarker.toFile(), new TypeReference<Map<String, String>>() { });
            }
            String id = marker.get("id");
            if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
                throw new IOException("任务标记中的编号无效");
            }
            String actor = blank(marker.get("executor")) ? "system" : marker.get("executor");
            for (StoredRecord existing : history) {
                if (!id.equals(existing.id) || "RUNNING".equals(existing.status)) continue;
                recordExecution(existing, actor, readJobLog(existing));
                if (!retainInterrupted || !"INTERRUPTED".equals(existing.status)) clearActiveMarker();
                return;
            }
            boolean preparationOnly = pending != null && pending.packageName != null && pending.packagePath == null
                    && pending.recoveryOf == null && !pending.replacementPlanned && pending.baselineRecordId == null;
            String summary = preparationOnly ? "留档完成前工作台退出，部署尚未开始，可重新上传"
                    : "工作台进程退出，程序包任务未正常结束，请查看日志并核查现场";
            Instant finished = clock.get();
            Path log = jobs.resolve(id + ".log");
            Files.write(log, (summary + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            StoredRecord record = pending != null ? pending : new StoredRecord();
            record.id = id;
            record.kind = marker.get("kind");
            record.operation = marker.get("operation");
            record.requestSignature = marker.get("requestSignature");
            record.status = preparationOnly ? "FAILED" : "INTERRUPTED";
            if (record.version == null) record.version = "-";
            record.logPath = log.toString();
            record.startedAt = parseInstant(marker.get("startedAt"), finished).toString();
            record.finishedAt = finished.toString();
            record.message = summary;
            record.stages = Collections.singletonList(new PackageUpgradeView.Stage(
                    "RECOVERY", "任务恢复检查", "INTERRUPTED", summary, record.finishedAt));
            if (pending == null) history.add(0, record);
            persist();
            recordExecution(record, actor, readJobLog(record));
            if (!retainInterrupted || preparationOnly) clearActiveMarker();
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("程序包中断任务恢复失败", failure);
        }
    }

    private void writeActiveMarker(MutableJob job) {
        Map<String, String> marker = new LinkedHashMap<>();
        marker.put("id", job.id);
        marker.put("kind", job.kind);
        marker.put("operation", job.operation);
        marker.put("requestSignature", job.signature);
        marker.put("executor", job.executor);
        marker.put("startedAt", job.startedAt.toString());
        try {
            writeJsonAtomically(activeMarker, marker);
        } catch (IOException failure) {
            throw new IllegalArgumentException("程序包任务状态保存失败", failure);
        }
    }

    private static void writeJsonAtomically(Path file, Object value) throws IOException {
        Path temp = Files.createTempFile(file.getParent(), ".package-upgrade-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), value);
            try (FileChannel journal = FileChannel.open(temp, StandardOpenOption.WRITE)) { journal.force(true); }
            replaceFile(temp, file);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void clearActiveMarker(){try{Files.deleteIfExists(activeMarker);}catch(IOException exception){throw new IllegalStateException("程序包任务状态清理失败",exception);}}
    private static Instant parseInstant(String value,Instant fallback){try{return Instant.parse(value);}catch(Exception ignored){return fallback;}}
    private void deployFrontend(MutableJob job, ToolkitConfig binding, Path source) throws Exception {
        Path target = requiredDirectory(binding.getInitialization().getPaths().getFrontendDirectory(), "前端部署目录不可用");
        if (!PackageHistory.isFrontendTarget(target.toString()))
            throw new IOException("前端部署目录末级必须为 webapp，请核对节点绑定");
        Path parent = target.getParent();
        if (parent == null || Files.isSymbolicLink(target)) throw new IOException("前端替换目标必须为实际部署目录");
        Path old = target.resolveSibling(target.getFileName() + ".hr-toolkit-old-" + job.id);
        job.stage("UPLOAD", "SUCCEEDED", "程序包已上传", clock.get());
        job.stage("PREPARE", "RUNNING", "正在解压前端包", clock.get());
        Path staging = Files.createTempDirectory(parent, ".hr-toolkit-web-");
        try {
            extractFrontend(source, staging);
            FrontendPermissions.prepare(staging, target);
            job.stage("PREPARE", "SUCCEEDED", "前端包已解压", clock.get());
            job.stage("BACKUP", "RUNNING", "正在备份当前前端", clock.get());
            job.previousPackage = backupDirectory(target, "FRONTEND", job.startedAt);
            job.previousVersion = version(target);
            saveBaseline(job);
            job.stage("BACKUP", "SUCCEEDED", "当前前端已备份", clock.get());
            job.stage("DEPLOY", "RUNNING", "正在替换前端目录", clock.get());
            Files.move(target, old);
            try {
                Files.move(staging, target);
            } catch (IOException failure) {
                try {
                    Files.move(old, target);
                } catch (IOException restoreFailure) {
                    throw new IOException("新目录未能就位，原目录仍位于 " + old);
                }
                throw failure;
            }
            job.stage("DEPLOY", "SUCCEEDED", "新前端已替换", clock.get());
            try {
                deleteTree(old);
            } catch (IOException cleanupFailure) {
                job.line("替换已完成，旧目录清理未完成：" + old);
            }
        } finally {
            deleteTree(staging);
        }
    }

    private void deployWar(MutableJob job, ToolkitConfig binding, Path source, boolean clearRedis) throws Exception {
        Path target = warTarget(binding);
        ToolkitConfig.Redis redis = clearRedis ? verifiedRedisTarget(binding) : null;
        Path webapps = target.getParent();
        Files.createDirectories(webapps);
        job.stage("UPLOAD", "SUCCEEDED", "WAR 包已上传", clock.get());
        job.stage("BACKUP", "RUNNING", "正在备份当前 WAR", clock.get());
        if (!Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("没有可恢复的升级前 WAR，已在停机和清理展开目录之前停止");
        }
        if (!sha256(target).equals(job.attempt.initialWarHash))
            throw new IllegalStateException("受理后目标 WAR 已改变，请核对当前版本");
        if (job.attempt.recoveryOf != null) requireRecoveryTarget(job.attempt, binding, job.operation);
        if (job.attempt.baselineRecordId == null) {
            job.previousPackage = backupFile(target, "WAR", job.startedAt);
            job.previousVersion = version(target);
            saveBaseline(job);
        }
        job.stage("BACKUP", "SUCCEEDED", "本次升级前 WAR 已留档", clock.get());
        Path staged = stageReplacement(source, target);
        try {
            job.stage("STOP", "RUNNING", "正在停止 Tomcat", clock.get());
            MiddlewareRuntime.TomcatOperation tomcat = middleware.bindTomcat(binding);
            tomcat.run("STOP", stopListener(job));
            job.stage("STOP", "SUCCEEDED", "Tomcat 已停止", clock.get());
            job.stage("DEPLOY", "RUNNING", "正在清理旧展开目录并替换 WAR", clock.get());
            synchronized (this) { job.attempt.replacementPlanned = true; persist(); }
            deleteTree(webapps.resolve("longshine"));
            replaceFile(staged, target);
            synchronized (this) { job.attempt.warReplaced = true; persist(); }
            job.stage("DEPLOY", "SUCCEEDED", "新 WAR 已替换", clock.get());

            if (clearRedis) {
                job.stage("CACHE", "RUNNING", "正在清理当前 Redis 逻辑库", clock.get());
                try {
                    if (redis == null) throw new IllegalStateException("当前项目的 Redis 未通过验证");
                    middleware.flushRedis(redis);
                    job.stage("CACHE", "SUCCEEDED", "Redis 缓存已清理", clock.get());
                } catch (Exception failure) {
                    if (retainInterrupted && failure instanceof InterruptedException) throw failure;
                    synchronized (this) {
                        job.attempt.warning = "Redis 缓存未清理：" + message(failure);
                        persist();
                    }
                    job.stage("CACHE", "WARNING", job.attempt.warning, clock.get());
                }
            }

            job.stage("START", "RUNNING", "正在启动 Tomcat 和 HR 应用", clock.get());
            try {
                tomcat.run("START", listener(job));
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                Path log = webapps.getParent().resolve("logs/catalina.out");
                String location = Files.isRegularFile(log, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        ? log.toString() : "本次任务的 Tomcat 服务日志";
                throw new IllegalStateException("WAR 已替换，后端启动异常：" + message(failure) + "。请查看" + location);
            }
            job.stage("START", "SUCCEEDED", "Tomcat 已启动，HR 后端已响应", clock.get());
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private ToolkitConfig.Redis verifiedRedisTarget(ToolkitConfig binding) {
        ToolkitConfig.Initialization initialization = binding.getInitialization();
        if (!initialization.isRedisEnabled() || !initialization.isRedisVerified()) return null;
        ToolkitConfig.Redis bound = initialization.getRedis();
        ToolkitConfig.Redis target = new ToolkitConfig.Redis();
        target.setHost(bound.getHost());
        target.setPort(bound.getPort());
        target.setDatabase(bound.getDatabase());
        target.setPassword(bound.getPassword());
        return target;
    }

    private static Path stageReplacement(Path source, Path target) throws IOException {
        Path staged = Files.createTempFile(target.getParent(), ".hr-toolkit-", ".tmp");
        try {
            try (OutputStream output = Files.newOutputStream(staged)) {
                Files.copy(source, output);
            }
            FrontendPermissions.prepareFile(staged, target);
            return staged;
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(staged);
            throw failure;
        }
    }

    private static void replaceFile(Path staged, Path target) throws IOException {
        try {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void deployInterface(MutableJob job, ToolkitConfig binding, Path source) throws Exception {
        ToolkitConfig.InterfacePackage cfg = binding.getInitialization().getInterfacePackage();
        interfaceRuntime.validateStartup(cfg);
        Path target = path(cfg.getJarPath());
        Files.createDirectories(target.getParent());
        job.stage("UPLOAD", "SUCCEEDED", "JAR 包已上传", clock.get());
        job.stage("BACKUP", "RUNNING", "正在备份当前接口包", clock.get());
        job.previousPackage = backupFile(target, "INTERFACE", job.startedAt);
        job.previousVersion = version(target);
        saveBaseline(job);
        job.stage("BACKUP", "SUCCEEDED", "当前接口包已备份", clock.get());
        Path staged = stageReplacement(source, target);
        try {
            job.stage("STOP", "RUNNING", "正在停止旧接口进程", clock.get());
            interfaceRuntime.stop(cfg, job::line);
            job.stage("STOP", "SUCCEEDED", "旧接口进程已停止", clock.get());
            job.stage("DEPLOY", "RUNNING", "正在替换接口 JAR", clock.get());
            replaceFile(staged, target);
            job.stage("DEPLOY", "SUCCEEDED", "接口 JAR 已替换", clock.get());
            job.stage("START", "RUNNING", "正在启动接口进程", clock.get());
            interfaceRuntime.start(cfg, target.getParent(), job::line);
            job.stage("START", "SUCCEEDED", "接口进程和服务已就绪", clock.get());
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private void injectWar(MutableJob job, ToolkitConfig binding, Path source)throws Exception{Path application=path(binding.getInitialization().getApplicationConfigPath());if(!Files.isRegularFile(application))throw new IllegalArgumentException("外置 application.yml 不存在");Path output=injectTarget(binding);Files.createDirectories(output.getParent());job.stage("UPLOAD","SUCCEEDED","WAR 包结构检查通过",clock.get());job.stage("INJECT","RUNNING","正在写入 WEB-INF/classes/application.yml",clock.get());inject(source,application,output);job.stage("INJECT","SUCCEEDED","配置文件已注入",clock.get());job.stage("VERIFY","RUNNING","正在校验输出 WAR",clock.get());Validation check=validate("INJECT",output);String configHash=sha256(application);String injectedHash=sha256ZipEntry(output,"WEB-INF/classes/application.yml");if(!configHash.equals(injectedHash))throw new IllegalStateException("注入后的 application.yml 与外置配置不一致");job.line("输入 WAR SHA-256: "+sha256(source));job.line("配置文件 SHA-256: "+configHash);job.line("输出 WAR SHA-256: "+check.sha256);job.line("输出位置: "+output);job.stage("VERIFY","SUCCEEDED","输出 WAR 和配置内容校验通过",clock.get());
        job.injectedPath = output;
        job.injectedConfig = application;
    }

    private MiddlewareRuntime.OperationListener stopListener(final MutableJob job){return new MiddlewareRuntime.OperationListener(){@Override public void onStage(String key,String status,String message){job.line(message);}@Override public void onLog(String line){job.line(line);}};}
    private MiddlewareRuntime.OperationListener listener(final MutableJob job){return new MiddlewareRuntime.OperationListener(){@Override public void onStage(String key,String status,String message){job.stage("RUNTIME_"+key,status,message,clock.get());}@Override public void onLog(String line){job.line(line);}};}
    private PackageUpgradeView.PackageState state(String kind,String label,boolean available,Path current){Uploaded upload=ready.get(kind);if(upload!=null&&(upload.canceled||!upload.confirmed))upload=null;String version=current!=null&&Files.exists(current)?VERSION.format(modified(current)):"-";return new PackageUpgradeView.PackageState(kind,label,available,current==null?"":current.toString(),version,current!=null&&Files.exists(current)?"文件时间":"未识别",upload==null?null:upload.name,upload==null?null:upload.version,upload==null?null:upload.at.toString(),upload!=null,null,upload==null?null:upload.sha256);}
    private synchronized void saveBaseline(MutableJob job) throws Exception {
        if (job.previousPackage == null) return;
        StoredRecord baseline = new StoredRecord();
        baseline.id = UUID.randomUUID().toString();
        baseline.kind = job.kind;
        baseline.operation = "BASELINE";
        baseline.status = "SUCCEEDED";
        baseline.version = job.previousVersion;
        baseline.packagePath = job.previousPackage.toString();
        baseline.applicationName = job.attempt.applicationName;
        baseline.packageName = "FRONTEND".equals(job.kind) ? "webapp.zip" : path(job.attempt.targetPath).getFileName().toString();
        baseline.sha256 = sha256(job.previousPackage);
        // A directory snapshot can use a different ZIP wrapper or compression than the uploaded file.
        // Reuse the original bytes when the installed files still match that package.
        for (StoredRecord previous : history) {
            if (!historyBinding(job.attempt).equals(historyBinding(previous))
                    || !"SUCCEEDED".equals(previous.status) || "BASELINE".equals(previous.operation)) continue;
            Path original = retainedArtifact(previous);
            if (original != null && (baseline.sha256.equals(previous.sha256) || "FRONTEND".equals(job.kind)
                    && zipContents(original, true).equals(zipContents(job.previousPackage, false)))) {
                baseline.packagePath = original.toString();
                baseline.packageName = previous.packageName;
                baseline.sha256 = previous.sha256;
                Files.delete(job.previousPackage);
                job.previousPackage = original;
            }
            break;
        }
        if ("WAR".equals(job.kind) && !baseline.sha256.equals(job.attempt.initialWarHash))
            throw new IllegalStateException("备份内容与升级前 WAR 不符，已停止部署");
        baseline.bindingConfig = job.attempt.bindingConfig;
        baseline.targetPath = job.attempt.targetPath;
        baseline.logPath = job.attempt.logPath;
        baseline.sizeBytes = Files.size(job.previousPackage);
        baseline.startedAt = baseline.finishedAt = job.startedAt.toString();
        baseline.message = "升级前版本";
        job.attempt.baselineRecordId = baseline.id;
        if (job.attempt.recoveryOf != null) {
            StoredRecord origin = record(job.attempt.recoveryOf);
            if (origin.baselineRecordId == null) origin.baselineRecordId = baseline.id;
        }
        history.add(history.indexOf(job.attempt) + 1, baseline);
        persist();
    }

    private void store(MutableJob job, Path source, Path retained) { Path log = jobs.resolve(job.id + ".log");
        StoredRecord record = job.attempt;
        record.status = job.status;
        record.finishedAt = job.finishedAt == null ? null : job.finishedAt.toString();
        record.message = job.message;
        record.stages = job.view().getStages();
        if (retained != null) record.packagePath = retained.toString();
        if (job.injectedPath != null && "SUCCEEDED".equals(job.status)) {
            record.injectedPath = job.injectedPath.toString();
            record.injectedConfig = job.injectedConfig.toString();
            try {
                record.injectedIdentity = artifactIdentity(job.injectedPath);
            } catch (IOException failure) {
                throw new IllegalStateException("无法登记注入后的 WAR 文件", failure);
            }
        }
        if("INJECT".equals(job.kind))for(StoredRecord previous:history)if("INJECT".equals(previous.kind))previous.packagePath=null;
        if (!"INTERRUPTED".equals(job.status)) trimVersions(job.kind);
        String output = job.view().getLog();
        try {
            Files.write(log, output.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        } catch (IOException failure) {
            throw new IllegalStateException("程序包任务日志保存失败", failure);
        }
        persist();
        if (!"INTERRUPTED".equals(job.status)) {
            try { cleanupUnreferencedVersions(job.kind); }
            catch (IOException failure) {
                String problem = "历史版本文件清理失败：" + message(failure);
                record.warning = blank(record.warning) ? problem : record.warning + "；" + problem;
                persist();
            }
        }
        recordExecution(record, job.executor, output);
    }

    private void recordExecution(StoredRecord record, String actor, String output) {
        List<ExecutionStep> steps = new ArrayList<>();
        if (record.stages != null) {
            for (PackageUpgradeView.Stage stage : record.stages) {
                steps.add(new ExecutionStep(stage.getLabel(), stage.getStatus(), stage.getUpdatedAt(), stage.getMessage()));
            }
        }
        List<ExecutionArtifact> artifacts = new ArrayList<>();
        if (record.packagePath != null) {
            Path file = path(record.packagePath);
            artifacts.add(new ExecutionArtifact("版本包", "PACKAGE", record.packagePath, size(file), Files.isRegularFile(file)));
        }
        Path log = path(record.logPath);
        artifacts.add(new ExecutionArtifact("操作日志", "LOG", record.logPath, size(log), Files.isRegularFile(log)));
        String error = "FAILED".equals(record.status) ? "TOOL" : "INTERRUPTED".equals(record.status) ? "INTERRUPTED" : null;
        executionRecords.recordOnce(record.id, new ExecutionRecordInput("PACKAGE", "程序包升级", record.operation,
                record.kind, actor, record.status, record.message, error, Collections.emptyMap(), Collections.emptyMap(),
                steps, output, Collections.emptyList(), artifacts, Instant.parse(record.startedAt), Instant.parse(record.finishedAt)));
    }

    private Path retain(String kind,Path source,Instant at)throws IOException{Path dir=versions.resolve(kind.toLowerCase());Files.createDirectories(dir);String ext="FRONTEND".equals(kind)?".zip":"INTERFACE".equals(kind)?".jar":".war";String stamp=RETAINED_FILE_TIME.format(at);Path target=dir.resolve(kind.toLowerCase()+"_"+stamp+ext+".bak");int suffix=1;while(Files.exists(target)){target=dir.resolve(kind.toLowerCase()+"_"+stamp+"_"+suffix+ext+".bak");suffix++;}try{Files.copy(source,target);return target;}catch(IOException exception){Files.deleteIfExists(target);throw exception;}}
    // A baseline is a deployment snapshot. Only the initial snapshot represents an
    // additional version; subsequent snapshots also exist for failure recovery.
    private Set<String> availableVersions() {
        Map<String,StoredRecord> initial = new LinkedHashMap<>();
        for (StoredRecord row : history) {
            if ("BASELINE".equals(row.operation)) initial.put(historyBinding(row), row);
        }
        Map<String, Set<String>> seen = new LinkedHashMap<>();
        Set<String> selected = new HashSet<>();
        for (StoredRecord row : history) {
            if ("INJECT".equals(row.kind) || !"SUCCEEDED".equals(row.status)) continue;
            String key = historyBinding(row);
            if ("BASELINE".equals(row.operation) && initial.get(key) != row) continue;
            Set<String> hashes = seen.computeIfAbsent(key, ignored -> new HashSet<>());
            if (hashes.size() < 2 && hashes.add(blank(row.sha256) ? row.id : row.sha256)) selected.add(row.id);
        }
        return selected;
    }

    private void trimVersions(String kind) {
        Set<String> keep = availableVersions();
        Set<String> targets = new HashSet<>();
        for (StoredRecord latest : history) {
            if (!kind.equals(latest.kind) || "BASELINE".equals(latest.operation) || !targets.add(historyBinding(latest))) continue;
            if ("SUCCEEDED".equals(latest.status) && !("ROLLBACK".equals(latest.operation) && latest.recoveryOf != null)) continue;
            StoredRecord origin = latest.recoveryOf == null ? latest : record(latest.recoveryOf);
            keep.add(origin.id);
            keep.add(origin.baselineRecordId);
            keep.add(latest.id);
            keep.add(latest.baselineRecordId);
        }
        for (StoredRecord row : history) {
            if (kind.equals(row.kind) && !keep.contains(row.id)) row.packagePath = null;
        }
    }

    private Path retainedArtifact(StoredRecord record) {
        Path directory = versions.resolve(kind(record.kind).toLowerCase(java.util.Locale.ROOT));
        Path file = path(record.packagePath);
        if (file == null || !directory.equals(file.getParent()) || Files.isSymbolicLink(root) || Files.isSymbolicLink(versions)
                || Files.isSymbolicLink(directory) || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return file;
    }

    private void cleanupUnreferencedVersions(String kind)throws IOException{Path dir=versions.resolve(kind.toLowerCase());if(Files.isSymbolicLink(root)||Files.isSymbolicLink(versions)||!Files.isDirectory(dir,java.nio.file.LinkOption.NOFOLLOW_LINKS))return;Set<String> referenced=new HashSet<String>();for(StoredRecord record:history)if(kind.equals(record.kind)&&record.packagePath!=null)referenced.add(path(record.packagePath).toString());try(java.nio.file.DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){for(Path file:stream)if(Files.isRegularFile(file)&&!referenced.contains(file.toAbsolutePath().normalize().toString()))Files.deleteIfExists(file);}}
    private Path backupFile(Path target,String kind,Instant at)throws IOException{return Files.isRegularFile(target)?retain(kind,target,at.minusMillis(1)):null;}
    private Path backupDirectory(Path target,String kind,Instant at)throws IOException{if(!Files.isDirectory(target))return null;Path temp=versions.resolve(kind.toLowerCase()).resolve("current-"+System.nanoTime()+".zip");Files.createDirectories(temp.getParent());zipDirectory(target,temp);Path retained=retain(kind,temp,at.minusMillis(1));Files.deleteIfExists(temp);return retained;}
    private Validation validate(String kind, Path file) throws Exception {
        if ("FRONTEND".equals(kind)) {
            zipCharset(file);
        } else if ("INJECT".equals(kind) && !scanZip(file, zipCharset(file))) {
            throw new IllegalArgumentException("WAR 中未找到 WEB-INF 目录");
        }
        return new Validation(version(file), sha256(file));
    }

    private static Charset zipCharset(Path file) throws IOException {
        try {
            scanZip(file, StandardCharsets.UTF_8);
            return StandardCharsets.UTF_8;
        } catch (java.util.zip.ZipException invalidUtf8) {
            Charset gbk = Charset.forName("GBK");
            scanZip(file, gbk);
            return gbk;
        }
    }

    private static boolean scanZip(Path file, Charset charset) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile(), charset)) {
            if (zip.size() > 500000) throw new IllegalArgumentException("压缩包文件数量过多");
            boolean hasWebInf = false;
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry;
                try {
                    entry = entries.nextElement();
                } catch (IllegalArgumentException invalidName) {
                    throw new java.util.zip.ZipException("无法解码压缩包条目名称");
                }
                String name = zipPath(entry);
                if (name.startsWith("WEB-INF/")) hasWebInf = true;
            }
            return hasWebInf;
        }
    }

    private static String zipPath(ZipEntry entry) {
        String name = entry.getName().replace('\\', '/');
        if (name.startsWith("/") || name.matches("^[A-Za-z]:.*")
                || java.util.Arrays.asList(name.split("/")).contains("..")) {
            throw new IllegalArgumentException("压缩包包含不安全路径");
        }
        return name;
    }

    private static Map<String,String> zipContents(Path file, boolean stripWrapper) throws IOException {
        Map<String,String> files = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(file.toFile(), zipCharset(file))) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = zipPath(entry);
                if (stripWrapper && name.startsWith("webapp/")) name = name.substring("webapp/".length());
                try (InputStream data = zip.getInputStream(entry)) {
                    MessageDigest digest;
                    try { digest = MessageDigest.getInstance("SHA-256"); }
                    catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
                    byte[] buf = new byte[8192];
                    int count;
                    while ((count = data.read(buf)) >= 0) digest.update(buf, 0, count);
                    files.put(name, hex(digest.digest()));
                }
            }
        }
        return files;
    }

    private static void extractFrontend(Path zip, Path output) throws IOException {
        unzip(zip, output, zipCharset(zip));
        Path wrapper = output.resolve("webapp");
        if (Files.isDirectory(wrapper) && !Files.isDirectory(wrapper.resolve("webapp"))) {
            for (Path child : list(wrapper)) Files.move(child, output.resolve(child.getFileName()));
            Files.delete(wrapper);
        }
    }

    private static void unzip(Path zip, Path output, Charset charset) throws IOException {
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip), charset)) {
            ZipEntry entry;
            byte[] buffer = new byte[8192];
            int entries = 0;
            while ((entry = in.getNextEntry()) != null) {
                if (++entries > 500000) throw new IllegalArgumentException("压缩包文件数量过多");
                String name = zipPath(entry);
                Path target = output.resolve(name).normalize();
                if (!target.startsWith(output)) throw new IllegalArgumentException("压缩包包含不安全路径");
                if (name.endsWith("/")) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        int read;
                        while ((read = in.read(buffer)) >= 0) out.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    private static void inject(Path war,Path config,Path output)throws IOException{Path temp=output.resolveSibling(output.getFileName()+".tmp");try(ZipInputStream in=new ZipInputStream(Files.newInputStream(war));ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(temp))){ZipEntry entry;byte[] buffer=new byte[8192];boolean replaced=false;while((entry=in.getNextEntry())!=null){String name=entry.getName();if("WEB-INF/classes/application.yml".equals(name)){if(!replaced){out.putNextEntry(new ZipEntry(name));Files.copy(config,out);out.closeEntry();replaced=true;}continue;}out.putNextEntry(new ZipEntry(name));int read;while((read=in.read(buffer))>=0)out.write(buffer,0,read);out.closeEntry();}if(!replaced){out.putNextEntry(new ZipEntry("WEB-INF/classes/application.yml"));Files.copy(config,out);out.closeEntry();}}Files.move(temp,output,StandardCopyOption.REPLACE_EXISTING);}
    private static void zipDirectory(Path root,Path zip)throws IOException{try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(zip))){Files.walkFileTree(root,new SimpleFileVisitor<Path>(){@Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs)throws IOException{if(!attrs.isRegularFile())throw new IOException("前端目录包含非普通文件，无法留档："+file.getFileName());ZipEntry entry=new ZipEntry(root.relativize(file).toString().replace('\\','/'));entry.setTime(attrs.lastModifiedTime().toMillis());out.putNextEntry(entry);Files.copy(file,out);out.closeEntry();return FileVisitResult.CONTINUE;}});}}
    private Map<String, PackageUpgradeView.PackageState> packageStates(ToolkitConfig binding) {
        ToolkitConfig.Initialization initialization = binding.getInitialization();
        ToolkitConfig.Paths paths = initialization.getPaths();
        ToolkitConfig.InterfacePackage api = initialization.getInterfacePackage();
        boolean verified = !retainInterrupted
                || "READY".equals(binding.getInitializationState()) && !initialization.isRevalidationPending();
        Map<String, PackageUpgradeView.PackageState> states = new LinkedHashMap<>();
        states.put("FRONTEND", state("FRONTEND", "前端包升级", verified && PackageHistory.isFrontendTarget(paths.getFrontendDirectory()) && paths.isWorkDirectoriesVerified() && PackageHistory.passed(initialization, "WORKSPACE") && PackageHistory.passed(initialization, "FRONTEND"),
                path(paths.getFrontendDirectory())));
        states.put("WAR", state("WAR", "后端 WAR 升级", verified && paths.isTomcatVerified()
                && PackageHistory.passed(initialization, "WAR") && PackageHistory.passed(initialization, "MIDDLEWARE")
                && "TOMCAT".equalsIgnoreCase(initialization.getMiddlewareType()), warTarget(binding)));
        states.put("INTERFACE", state("INTERFACE", "接口 JAR 升级", verified && initialization.isInterfaceEnabled()
                && api.isVerified() && PackageHistory.passed(initialization, "WORKSPACE") && PackageHistory.passed(initialization, "INTERFACE"), path(api.getJarPath())));
        states.put("INJECT", state("INJECT", "WAR 配置注入", verified && paths.isWorkDirectoriesVerified()
                && PackageHistory.passed(initialization, "WORKSPACE") && PackageHistory.passed(initialization, "INJECTION") && regular(path(initialization.getApplicationConfigPath())), injectTarget(binding)));
        return states;
    }

    private void requireAvailable(String kind, ToolkitConfig binding) {
        PackageUpgradeView.PackageState state = packageStates(binding).get(kind);
        if ("FRONTEND".equals(kind) && !PackageHistory.isFrontendTarget(state.getCurrentPath()))
            throw new IllegalArgumentException("前端部署目录末级必须为 webapp，请核对节点绑定");
        if (!state.isAvailable()) throw new IllegalArgumentException(state.getLabel() + "当前不可用");
    }

    private void requireReady(String kind){if(!ready.containsKey(kind)||ready.get(kind).canceled||!ready.get(kind).confirmed)throw new IllegalArgumentException("请先上传程序包");}private void requireIdle(){cleanupExpiredUpload();if(pendingUpload()!=null)throw new IllegalArgumentException("请先结束程序包上传");if(Files.exists(activeMarker)||(activeJob!=null&&activeJob.running()))throw new IllegalArgumentException("已有程序包任务正在执行");}
    private Upload requireUpload(String id) {
        cleanupExpiredUpload();
        if (activeUpload == null || !activeUpload.id.equals(id)) throw new IllegalArgumentException("上传已中断或结束，请重新上传");
        return activeUpload;
    }

    private void cancelInternal() {
        if (activeUpload == null) return;
        activeUpload.canceled = true;
        try { Files.deleteIfExists(activeUpload.temp); }
        catch (IOException failure) {
            uploadCleanupError = "上传临时文件清理失败，请重试取消";
            throw new IllegalStateException(uploadCleanupError, failure);
        }
        activeUpload = null;
        uploadCleanupError = null;
    }

    @Override public synchronized void close() {
        closed = true;
        uploadCleaner.shutdownNow();
        try { cancelInternal(); }
        finally { if (executor instanceof ExecutorService) ((ExecutorService) executor).shutdownNow(); }
    }
    private StoredRecord record(String id){for(StoredRecord r:history)if(r.id.equals(id))return r;throw new IllegalArgumentException("程序包记录不存在");}
    private static Path warTarget(ToolkitConfig binding){String home=binding.getInitialization().getPaths().getTomcatHome();return blank(home)?null:path(home).resolve("webapps").resolve("longshine.war");}private static Path injectTarget(ToolkitConfig binding){String dir=binding.getInitialization().getPaths().getInjectionDirectory();return blank(dir)?null:path(dir).resolve("longshine.war");}
    private static Path requiredDirectory(String value,String message){Path path=path(value);if(path==null||!Files.isDirectory(path))throw new IllegalArgumentException(message);return path;}private static Path path(String value){return blank(value)?null:Paths.get(value).toAbsolutePath().normalize();}
    private void persist() {
        try {
            writeJsonAtomically(recordsFile, history);
        } catch (IOException failure) {
            throw new IllegalStateException("程序包记录写入失败", failure);
        }
    }
    private void persistConfig(){if(configStore==null)return;try{configStore.save(config);}catch(IOException exception){throw new IllegalArgumentException("接口包设置保存失败",exception);}}
    private static void deleteTree(Path path)throws IOException{if(path==null||!Files.exists(path))return;Files.walkFileTree(path,new SimpleFileVisitor<Path>(){@Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs)throws IOException{Files.delete(file);return FileVisitResult.CONTINUE;}@Override public FileVisitResult postVisitDirectory(Path dir,IOException exc)throws IOException{Files.delete(dir);return FileVisitResult.CONTINUE;}});}
    private static List<Path> list(Path dir)throws IOException{List<Path> values=new ArrayList<Path>();try(java.nio.file.DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){for(Path path:stream)values.add(path);}return values;}private static Instant modified(Path path){try{return Files.getLastModifiedTime(path).toInstant();}catch(IOException e){return Instant.EPOCH;}}private static String version(Path path){return path==null||!Files.exists(path)?"-":VERSION.format(modified(path));}
    private static String extension(String name){int dot=name.toLowerCase().lastIndexOf('.');return dot<0?"":name.substring(dot).toLowerCase();}private static void validateName(String kind,String name){if(name==null || name.length()>200 || name.indexOf(47)>=0 || name.indexOf(92)>=0 || name.chars().anyMatch(Character::isISOControl))throw new IllegalArgumentException("程序包文件名无效");String ext=extension(name);if("FRONTEND".equals(kind)&&!".zip".equals(ext))throw new IllegalArgumentException("请选择 webapp.zip");if(("WAR".equals(kind)||"INJECT".equals(kind))&&!".war".equals(ext))throw new IllegalArgumentException("请选择 WAR 文件");if("INTERFACE".equals(kind)&&!".jar".equals(ext))throw new IllegalArgumentException("请选择 JAR 文件");}private static String kind(String value){String result=value==null?"":value.trim().toUpperCase();if(!result.equals("FRONTEND")&&!result.equals("WAR")&&!result.equals("INTERFACE")&&!result.equals("INJECT"))throw new IllegalArgumentException("程序包类型无效");return result;}
    private static String sha256(Path path)throws Exception{MessageDigest digest=MessageDigest.getInstance("SHA-256");try(InputStream in=Files.newInputStream(path)){byte[] buffer=new byte[8192];int read;while((read=in.read(buffer))>=0)digest.update(buffer,0,read);}return hex(digest.digest());}private static String sha256ZipEntry(Path zipPath,String entryName)throws Exception{MessageDigest digest=MessageDigest.getInstance("SHA-256");try(ZipFile zip=new ZipFile(zipPath.toFile())){ZipEntry entry=zip.getEntry(entryName);if(entry==null||entry.isDirectory())throw new IllegalStateException("输出 WAR 中未找到 application.yml");try(InputStream in=zip.getInputStream(entry)){byte[] buffer=new byte[8192];int read;while((read=in.read(buffer))>=0)digest.update(buffer,0,read);}}return hex(digest.digest());}private static String hex(byte[] digest){StringBuilder out=new StringBuilder();for(byte value:digest)out.append(String.format("%02x",value&255));return out.toString();}private static boolean regular(Path path){return path!=null&&Files.isRegularFile(path);}private static long size(Path path){try{return path!=null&&Files.isRegularFile(path)?Files.size(path):0;}catch(IOException e){return 0;}}private static String message(Throwable t){Throwable v=t;while(v.getCause()!=null)v=v.getCause();return v.getMessage()==null?v.getClass().getSimpleName():v.getMessage();}private static boolean blank(String v){return v==null||v.trim().isEmpty();}
    private static final class Validation{final String version,sha256;Validation(String version,String sha256){this.version=version;this.sha256=sha256;}}private static final class Uploaded {
        final String kind, name, version, sha256;
        final Path path;
        final Instant at;
        String uploadId;
        boolean canceled, confirmed;
        Uploaded(String kind, String name, Path path, String version, Instant at, String sha256, String uploadId, boolean confirmed) {
            this.kind=kind;this.name=name;this.path=path;this.version=version;
            this.at=at;this.sha256=sha256;this.uploadId=uploadId;this.confirmed=confirmed;
        }
    }
    private static final class Upload {
        final String id, kind, name;
        final long total;
        final Path temp;
        long uploaded;
        boolean canceled;
        Instant lastActivity;
        Upload(String id, String kind, String name, long total, Path temp, Instant at) {
            this.id=id;this.kind=kind;this.name=name;this.total=total;this.temp=temp;this.lastActivity=at;
        }
        PackageUpgradeView.Upload view(String state, String message) {
            return new PackageUpgradeView.Upload(id, state, message, uploaded, total, kind, name);
        }
    }
        public static final class StoredRecord {
        public String id,kind,operation,status,version,packagePath,logPath,startedAt,finishedAt,message;
        public long sizeBytes;
        public String requestSignature, injectedPath, injectedConfig, injectedIdentity;
        public String bindingConfig, batchId, applicationName, packageName, sha256, baselineRecordId, targetPath, initialWarHash, warning, recoveryOf, executor;
        public boolean warReplaced, replacementPlanned;
        public List<PackageUpgradeView.Stage> stages;
        public StoredRecord() { }
        PackageUpgradeView.Record view() {
            return new PackageUpgradeView.Record(id,kind,operation,status,version,packagePath,logPath,sizeBytes,
                    startedAt,finishedAt,message,packageName,sha256,baselineRecordId,targetPath,warReplaced,warning,recoveryOf,applicationName,batchId);
        }
    }
    private static final class MutableJob {
        final String id, signature, kind, operation, executor;
        final Instant startedAt;
        final Path recoveryLog;
        final List<PackageUpgradeView.Stage> stages = new ArrayList<>();
        final StringBuilder log = new StringBuilder();
        volatile String status = "RUNNING";
        private String message = "任务进行中";
        private Instant finishedAt;
        Path previousPackage, injectedPath, injectedConfig;
        String previousVersion;
        StoredRecord attempt;

        MutableJob(String id, String signature, String kind, String operation, String executor, Instant startedAt,
                   Path recoveryLog) {
            this.id = id;
            this.signature = signature;
            this.kind = kind;
            this.operation = operation;
            this.executor = executor;
            this.startedAt = startedAt;
            this.recoveryLog = recoveryLog;
        }

        synchronized void stage(String key, String status, String message, Instant at) {
            String label = label(key);
            PackageUpgradeView.Stage value = new PackageUpgradeView.Stage(key, label, status, message, at.toString());
            for (int index = 0; index < stages.size(); index++) {
                if (stages.get(index).getKey().equals(key)) {
                    stages.set(index, value);
                    line(label + "：" + message);
                    return;
                }
            }
            stages.add(value);
            line(label + "：" + message);
        }

        synchronized void failRunningStages(String failure, Instant at) {
            for (int index = 0; index < stages.size(); index++) {
                PackageUpgradeView.Stage step = stages.get(index);
                if ("RUNNING".equals(step.getStatus())) {
                    stages.set(index, new PackageUpgradeView.Stage(step.getKey(), step.getLabel(), "FAILED", failure, at.toString()));
                } else if ("WAITING".equals(step.getStatus())) {
                    stages.set(index, new PackageUpgradeView.Stage(step.getKey(), step.getLabel(), "SKIPPED", "前序步骤失败，未执行", at.toString()));
                }
            }
        }

        synchronized void line(String value) {
            String entry = value + System.lineSeparator();
            log.append(entry);
            if (recoveryLog != null) {
                try {
                    Files.write(recoveryLog, entry.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                } catch (IOException failure) {
                    LOG.warn("无法追加程序包任务日志", failure);
                }
            }
        }

        synchronized void finish(String status, String message, Instant at) {
            this.message = message;
            this.finishedAt = at;
            this.status = status;
        }

        boolean running() { return "RUNNING".equals(status); }

        synchronized PackageUpgradeView.Job view() {
            return new PackageUpgradeView.Job(id, kind, operation, status, message, log.toString(), startedAt.toString(),
                    finishedAt == null ? null : finishedAt.toString(), new ArrayList<>(stages));
        }

        static String label(String key) {
            switch (key) {
                case "RUNTIME_TOMCAT": return "Tomcat 启动";
                case "RUNTIME_APPLICATION": return "HR 应用启动";
                case "UPLOAD": return "程序包上传";
                case "BACKUP": return "备份当前版本";
                case "PREPARE": return "准备部署内容";
                case "STOP": return "停止现有进程";
                case "DEPLOY": return "部署新版本";
                case "CACHE": return "清理缓存";
                case "START": return "启动与验证";
                case "INJECT": return "注入配置文件";
                case "VERIFY": return "结果校验";
                default: return key;
            }
        }
    }

}
