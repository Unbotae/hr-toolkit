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

    public PackageUpgradeService(ToolkitConfig config,Path workDirectory,MiddlewareRuntime middleware,
                                 InterfacePackageRuntime interfaceRuntime,ExecutionRecordService records,Executor executor,Supplier<Instant> clock){
        this(config,null,workDirectory,middleware,interfaceRuntime,records,executor,clock);
    }

    public PackageUpgradeService(ToolkitConfig config,YamlConfigStore configStore,Path workDirectory,MiddlewareRuntime middleware,
                                 InterfacePackageRuntime interfaceRuntime,ExecutionRecordService records,Executor executor,Supplier<Instant> clock){
        this.config=config;this.configStore=configStore;this.middleware=middleware;this.interfaceRuntime=interfaceRuntime;this.executionRecords=records;this.executor=executor;this.clock=clock;
        this.root=workDirectory.resolve("package-upgrade");this.uploads=root.resolve("uploads");this.versions=root.resolve("versions");this.jobs=root.resolve("jobs");this.recordsFile=root.resolve("records.json");this.activeMarker=root.resolve("active-job.json");
        try{Files.createDirectories(uploads);Files.createDirectories(versions);Files.createDirectories(jobs);if(Files.isRegularFile(recordsFile))history.addAll(JSON.readValue(recordsFile.toFile(),new TypeReference<List<StoredRecord>>(){}));}
        catch(IOException exception){throw new IllegalStateException("程序包升级工作目录初始化失败",exception);}
        recoverInterruptedJob();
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

    public synchronized PackageUpgradeView view(){
        try { cleanupExpiredUpload(); }
        catch (IllegalStateException failure) { /* Keep the failed cleanup visible with its cancellation action. */ }
        Map<String,PackageUpgradeView.PackageState> states=new LinkedHashMap<String,PackageUpgradeView.PackageState>();
        states.put("FRONTEND",state("FRONTEND","前端包升级",config.getInitialization().getPaths().isWorkDirectoriesVerified(),path(config.getInitialization().getPaths().getFrontendDirectory())));
        states.put("WAR",state("WAR","后端 WAR 升级","TOMCAT".equalsIgnoreCase(config.getInitialization().getMiddlewareType())&&config.getInitialization().getPaths().isTomcatVerified(),warTarget()));
        ToolkitConfig.InterfacePackage api=config.getInitialization().getInterfacePackage();states.put("INTERFACE",state("INTERFACE","接口 JAR 升级",config.getInitialization().isInterfaceEnabled()&&api.isVerified(),path(api.getJarPath())));
        states.put("INJECT",state("INJECT","WAR 配置注入",config.getInitialization().getPaths().isWorkDirectoriesVerified()&&regular(path(config.getInitialization().getApplicationConfigPath())),injectTarget()));
        List<PackageUpgradeView.Record> values=new ArrayList<PackageUpgradeView.Record>();for(StoredRecord record:history)values.add(record.view());
        return new PackageUpgradeView(Collections.unmodifiableMap(states),activeJob==null?null:activeJob.view(),Collections.unmodifiableList(values),
                new PackageUpgradeView.InterfaceSettings(config.getInitialization().isInterfaceEnabled(),api.isVerified(),api.getJarPath(),api.getConfigPath(),api.getStartCommand(),api.getPort(),api.getHealthUrl(),api.getStartupTimeoutSeconds()),clock.get().toString(),
                pendingUpload());}

    public synchronized PackageUpgradeView.Upload beginUpload(String rawKind, String name, long size) {
        return beginUpload(rawKind, name, size, UUID.randomUUID().toString());
    }

    public synchronized PackageUpgradeView.Upload beginUpload(String rawKind, String name, long size, String id) {
        if (closed) throw new IllegalArgumentException("程序包服务已关闭");
        String kind = kind(rawKind);
        cleanupExpiredUpload();
        if (pendingUpload() != null) throw new IllegalArgumentException("已有程序包正在上传，可先取消旧上传再重新选择");
        if (activeJob != null && activeJob.running()) throw new IllegalArgumentException("程序包任务正在执行");
        if (id == null || !id.matches("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}"))
            throw new IllegalArgumentException("上传会话编号无效");
        pruneCanceledUploads();
        if (canceledUploadIds.containsKey(id)) throw new IllegalArgumentException("该上传已取消，请重新选择程序包");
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
        cleanupExpiredUpload();
        for (Uploaded upload : ready.values()) {
            if (id.equals(upload.uploadId) && !upload.canceled) {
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
    public synchronized PackageUpgradeView start(String rawKind,boolean clearRedis,String executorName){String kind=kind(rawKind);requireReady(kind);requireAvailable(kind);requireIdle();MutableJob job=new MutableJob(kind,"UPGRADE",executorName,clock.get());writeActiveMarker(job);activeJob=job;ready.get(kind).uploadId=null;executor.execute(()->run(job,ready.get(kind).path,clearRedis,false));return view();}
    

    

    

    

    

    public synchronized PackageUpgradeView rollback(String recordId,String executorName){StoredRecord source=record(recordId);if("INJECT".equals(source.kind))throw new IllegalArgumentException("WAR 配置注入不支持回滚");if(!"SUCCEEDED".equals(source.status)||blank(source.packagePath)||!Files.isRegularFile(path(source.packagePath)))throw new IllegalArgumentException("该历史版本不可回滚，备份包可能已清理");requireAvailable(source.kind);requireIdle();MutableJob job=new MutableJob(source.kind,"ROLLBACK",executorName,clock.get());writeActiveMarker(job);activeJob=job;executor.execute(()->run(job,path(source.packagePath),false,true));return view();}
    public Path log(String id){StoredRecord value=record(id);Path file=path(value.logPath);if(!Files.isRegularFile(file))throw new IllegalArgumentException("操作日志不存在");return file;}
    public Path injectedWar(){Path file=injectTarget();if(!Files.isRegularFile(file))throw new IllegalArgumentException("注入后的 WAR 不存在");return file;}

    private void run(MutableJob job,Path source,boolean clearRedis,boolean rollback){try{cleanupUnreferencedVersions(job.kind);if("FRONTEND".equals(job.kind))deployFrontend(job,source);else if("WAR".equals(job.kind))deployWar(job,source,clearRedis);else if("INTERFACE".equals(job.kind))deployInterface(job,source);else injectWar(job,source);job.finish("SUCCEEDED",rollback?"版本回滚完成":"程序包操作完成",clock.get());}
        catch(Exception e){String failure=message(e);job.line("执行失败："+failure);job.failRunningStages(failure,clock.get());job.finish("FAILED",failure,clock.get());}finally{store(job,source);clearActiveMarker();}}

    private void recoverInterruptedJob(){if(!Files.isRegularFile(activeMarker))return;try{Map<String,String> marker=JSON.readValue(activeMarker.toFile(),new TypeReference<Map<String,String>>(){});Instant started=parseInstant(marker.get("startedAt"),clock.get());Instant finished=clock.get();String id=blank(marker.get("id"))?UUID.randomUUID().toString():marker.get("id");String kind=blank(marker.get("kind"))?"UNKNOWN":marker.get("kind");String operation=blank(marker.get("operation"))?"UPGRADE":marker.get("operation");String executorName=blank(marker.get("executor"))?"system":marker.get("executor");String summary="工作台进程退出，程序包任务未正常结束；系统未自动回滚";Path log=jobs.resolve(id+".log");Files.write(log,summary.getBytes(StandardCharsets.UTF_8));StoredRecord record=new StoredRecord();record.id=id;record.kind=kind;record.operation=operation;record.status="INTERRUPTED";record.version="-";record.logPath=log.toString();record.startedAt=started.toString();record.finishedAt=finished.toString();record.message=summary;history.add(0,record);persist();executionRecords.record(new ExecutionRecordInput("PACKAGE","程序包升级",operation,kind,executorName,"INTERRUPTED",summary,"INTERRUPTED",Collections.<String,String>emptyMap(),Collections.<String,String>emptyMap(),Collections.singletonList(new ExecutionStep("任务恢复检查","INTERRUPTED",finished.toString(),summary)),summary,Collections.<String>emptyList(),Collections.singletonList(new ExecutionArtifact("操作日志","LOG",log.toString(),size(log),true)),started,finished));Files.deleteIfExists(activeMarker);}catch(Exception exception){throw new IllegalStateException("程序包中断任务恢复失败",exception);}}
    private void writeActiveMarker(MutableJob job){Map<String,String> marker=new LinkedHashMap<String,String>();marker.put("id",job.id);marker.put("kind",job.kind);marker.put("operation",job.operation);marker.put("executor",job.executor);marker.put("startedAt",job.startedAt.toString());Path temp=activeMarker.resolveSibling(activeMarker.getFileName()+".tmp");try{JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(),marker);try{Files.move(temp,activeMarker,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(IOException exception){Files.move(temp,activeMarker,StandardCopyOption.REPLACE_EXISTING);}}catch(IOException exception){throw new IllegalArgumentException("程序包任务状态保存失败",exception);}}
    private void clearActiveMarker(){try{Files.deleteIfExists(activeMarker);}catch(IOException exception){throw new IllegalStateException("程序包任务状态清理失败",exception);}}
    private static Instant parseInstant(String value,Instant fallback){try{return Instant.parse(value);}catch(Exception ignored){return fallback;}}
    private void deployFrontend(MutableJob job, Path source) throws Exception {
        Path target = requiredDirectory(config.getInitialization().getPaths().getFrontendDirectory(), "前端部署目录不可用");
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

    private void deployWar(MutableJob job, Path source, boolean clearRedis) throws Exception {
        Path target = warTarget();
        ToolkitConfig.Redis redis = clearRedis ? verifiedRedisTarget() : null;
        Path webapps = target.getParent();
        Files.createDirectories(webapps);
        job.stage("UPLOAD", "SUCCEEDED", "WAR 包已上传", clock.get());
        job.stage("BACKUP", "RUNNING", "正在备份当前 WAR", clock.get());
        job.previousPackage = backupFile(target, "WAR", job.startedAt);
        job.previousVersion = version(target);
        job.stage("BACKUP", "SUCCEEDED", "当前 WAR 已备份", clock.get());
        Path staged = stageReplacement(source, target);
        try {
            job.stage("STOP", "RUNNING", "正在停止 Tomcat", clock.get());
            MiddlewareRuntime.TomcatOperation tomcat = middleware.bindTomcat(config);
            tomcat.run("STOP", stopListener(job));
            job.stage("STOP", "SUCCEEDED", "Tomcat 已停止", clock.get());
            job.stage("DEPLOY", "RUNNING", "正在清理旧展开目录并替换 WAR", clock.get());
            deleteTree(webapps.resolve("longshine"));
            replaceFile(staged, target);
            job.stage("DEPLOY", "SUCCEEDED", "新 WAR 已替换", clock.get());

            boolean cacheFailed = false;
            if (clearRedis) {
                job.stage("CACHE", "RUNNING", "正在清理当前 Redis 逻辑库", clock.get());
                try {
                    if (redis == null) throw new IllegalStateException("当前项目的 Redis 未通过验证");
                    middleware.flushRedis(redis);
                    job.stage("CACHE", "SUCCEEDED", "Redis 缓存已清理", clock.get());
                } catch (Exception failure) {
                    cacheFailed = true;
                    job.stage("CACHE", "FAILED", "Redis 缓存清理未完成，继续启动 Tomcat：" + message(failure), clock.get());
                }
            }

            job.stage("START", "RUNNING", "正在启动 Tomcat 和 HR 应用", clock.get());
            try {
                tomcat.run("START", listener(job));
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                Path log = webapps.getParent().resolve("logs/catalina.out");
                throw new IllegalStateException("WAR 已替换，后端启动异常。请在日志查看中打开 catalina.out，或查看 " + log);
            }
            job.stage("START", "SUCCEEDED", "Tomcat 已启动，HR 后端已响应", clock.get());
            if (cacheFailed) throw new IllegalStateException("WAR 已替换，HR 后端已响应，Redis 缓存清理未完成");
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private ToolkitConfig.Redis verifiedRedisTarget() {
        ToolkitConfig.Initialization initialization = config.getInitialization();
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

    private void deployInterface(MutableJob job, Path source) throws Exception {
        ToolkitConfig.InterfacePackage cfg = config.getInitialization().getInterfacePackage();
        Path target = path(cfg.getJarPath());
        Files.createDirectories(target.getParent());
        job.stage("UPLOAD", "SUCCEEDED", "JAR 包已上传", clock.get());
        job.stage("BACKUP", "RUNNING", "正在备份当前接口包", clock.get());
        job.previousPackage = backupFile(target, "INTERFACE", job.startedAt);
        job.previousVersion = version(target);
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

    private void injectWar(MutableJob job,Path source)throws Exception{Path application=path(config.getInitialization().getApplicationConfigPath());if(!Files.isRegularFile(application))throw new IllegalArgumentException("外置 application.yml 不存在");Path output=injectTarget();Files.createDirectories(output.getParent());job.stage("UPLOAD","SUCCEEDED","WAR 包结构检查通过",clock.get());job.stage("INJECT","RUNNING","正在写入 WEB-INF/classes/application.yml",clock.get());inject(source,application,output);job.stage("INJECT","SUCCEEDED","配置文件已注入",clock.get());job.stage("VERIFY","RUNNING","正在校验输出 WAR",clock.get());Validation check=validate("INJECT",output);String configHash=sha256(application);String injectedHash=sha256ZipEntry(output,"WEB-INF/classes/application.yml");if(!configHash.equals(injectedHash))throw new IllegalStateException("注入后的 application.yml 与外置配置不一致");job.line("输入 WAR SHA-256: "+sha256(source));job.line("配置文件 SHA-256: "+configHash);job.line("输出 WAR SHA-256: "+check.sha256);job.line("输出位置: "+output);job.stage("VERIFY","SUCCEEDED","输出 WAR 和配置内容校验通过",clock.get());}

    private MiddlewareRuntime.OperationListener stopListener(final MutableJob job){return new MiddlewareRuntime.OperationListener(){@Override public void onStage(String key,String status,String message){job.line(message);}@Override public void onLog(String line){job.line(line);}};}
    private MiddlewareRuntime.OperationListener listener(final MutableJob job){return new MiddlewareRuntime.OperationListener(){@Override public void onStage(String key,String status,String message){job.stage("RUNTIME_"+key,status,message,clock.get());}@Override public void onLog(String line){job.line(line);}};}
    private PackageUpgradeView.PackageState state(String kind,String label,boolean available,Path current){Uploaded upload=ready.get(kind);if(upload!=null&&(upload.canceled||!upload.confirmed))upload=null;String version=current!=null&&Files.exists(current)?VERSION.format(modified(current)):"-";return new PackageUpgradeView.PackageState(kind,label,available,current==null?"":current.toString(),version,current!=null&&Files.exists(current)?"文件时间":"未识别",upload==null?null:upload.name,upload==null?null:upload.version,upload==null?null:upload.at.toString(),upload!=null,null);}
    private void store(MutableJob job,Path source){Path log=jobs.resolve(job.id+".log");try{Files.write(log,job.log.toString().getBytes(StandardCharsets.UTF_8));}catch(IOException ignored){}
        StoredRecord record=new StoredRecord();record.id=job.id;record.kind=job.kind;record.operation=job.operation;record.status=job.status;record.version=version(source);record.startedAt=job.startedAt.toString();record.finishedAt=job.finishedAt==null?null:job.finishedAt.toString();record.message=job.message;record.logPath=log.toString();record.sizeBytes=size(source);
        if("SUCCEEDED".equals(job.status)&&!"INJECT".equals(job.kind)){try{Path retained=retain(job.kind,source,job.startedAt);record.packagePath=retained.toString();}catch(Exception e){job.line("版本包保留失败："+message(e));}}history.add(0,record);
        if("INJECT".equals(job.kind))for(StoredRecord previous:history)if("INJECT".equals(previous.kind))previous.packagePath=null;
        if(("SUCCEEDED".equals(job.status)||"FAILED".equals(job.status))&&job.previousPackage!=null&&Files.isRegularFile(job.previousPackage)){StoredRecord baseline=new StoredRecord();baseline.id=UUID.randomUUID().toString();baseline.kind=job.kind;baseline.operation="BASELINE";baseline.status="SUCCEEDED";baseline.version=job.previousVersion;baseline.packagePath=job.previousPackage.toString();baseline.logPath=log.toString();baseline.sizeBytes=size(job.previousPackage);baseline.startedAt=job.startedAt.toString();baseline.finishedAt=job.startedAt.toString();baseline.message="SUCCEEDED".equals(job.status)?"升级前版本":"失败任务保留的升级前版本";history.add(Math.min(1,history.size()),baseline);}
        try{trimVersions(job.kind);}catch(IOException e){job.line("历史版本清理失败："+message(e));}persist();
        List<ExecutionStep> steps=new ArrayList<ExecutionStep>();for(PackageUpgradeView.Stage s:job.stages)steps.add(new ExecutionStep(s.getLabel(),s.getStatus(),s.getUpdatedAt(),s.getMessage()));List<ExecutionArtifact> artifacts=new ArrayList<ExecutionArtifact>();if(record.packagePath!=null)artifacts.add(new ExecutionArtifact("版本包","PACKAGE",record.packagePath,size(path(record.packagePath)),Files.isRegularFile(path(record.packagePath))));artifacts.add(new ExecutionArtifact("操作日志","LOG",log.toString(),size(log),Files.isRegularFile(log)));
        executionRecords.record(new ExecutionRecordInput("PACKAGE","程序包升级",job.operation,job.kind,job.executor,job.status,job.message,"FAILED".equals(job.status)?"TOOL":null,Collections.<String,String>emptyMap(),Collections.<String,String>emptyMap(),steps,job.log.toString(),Collections.<String>emptyList(),artifacts,job.startedAt,job.finishedAt));}
    private Path retain(String kind,Path source,Instant at)throws IOException{Path dir=versions.resolve(kind.toLowerCase());Files.createDirectories(dir);String ext="FRONTEND".equals(kind)?".zip":"INTERFACE".equals(kind)?".jar":".war";String stamp=RETAINED_FILE_TIME.format(at);Path target=dir.resolve(kind.toLowerCase()+"_"+stamp+ext+".bak");int suffix=1;while(Files.exists(target)){target=dir.resolve(kind.toLowerCase()+"_"+stamp+"_"+suffix+ext+".bak");suffix++;}try{Files.copy(source,target);return target;}catch(IOException exception){Files.deleteIfExists(target);throw exception;}}
    private void trimVersions(String kind)throws IOException{List<StoredRecord> successful=new ArrayList<StoredRecord>();for(StoredRecord r:history)if(kind.equals(r.kind)&&"SUCCEEDED".equals(r.status)&&r.packagePath!=null)successful.add(r);successful.sort(Comparator.comparing((StoredRecord r)->r.finishedAt==null?"":r.finishedAt).reversed());for(int i=2;i<successful.size();i++){Files.deleteIfExists(path(successful.get(i).packagePath));successful.get(i).packagePath=null;}cleanupUnreferencedVersions(kind);}
    private void cleanupUnreferencedVersions(String kind)throws IOException{Path dir=versions.resolve(kind.toLowerCase());if(!Files.isDirectory(dir))return;Set<String> referenced=new HashSet<String>();for(StoredRecord record:history)if(kind.equals(record.kind)&&record.packagePath!=null)referenced.add(path(record.packagePath).toString());try(java.nio.file.DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){for(Path file:stream)if(Files.isRegularFile(file)&&!referenced.contains(file.toAbsolutePath().normalize().toString()))Files.deleteIfExists(file);}}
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
    private static void zipDirectory(Path root,Path zip)throws IOException{try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(zip))){Files.walkFileTree(root,new SimpleFileVisitor<Path>(){@Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs)throws IOException{ZipEntry entry=new ZipEntry(root.relativize(file).toString().replace('\\','/'));entry.setTime(attrs.lastModifiedTime().toMillis());out.putNextEntry(entry);Files.copy(file,out);out.closeEntry();return FileVisitResult.CONTINUE;}});}}
    private void requireAvailable(String kind){PackageUpgradeView.PackageState state=view().getPackages().get(kind);if(state==null||!state.isAvailable())throw new IllegalArgumentException(state==null?"程序包类型无效":state.getLabel()+"当前不可用");}private void requireReady(String kind){if(!ready.containsKey(kind)||ready.get(kind).canceled||!ready.get(kind).confirmed)throw new IllegalArgumentException("请先上传程序包");}private void requireIdle(){cleanupExpiredUpload();if(pendingUpload()!=null)throw new IllegalArgumentException("请先结束程序包上传");if(Files.exists(activeMarker)||(activeJob!=null&&activeJob.running()))throw new IllegalArgumentException("已有程序包任务正在执行");}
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
    private Path warTarget(){String home=config.getInitialization().getPaths().getTomcatHome();return blank(home)?null:path(home).resolve("webapps").resolve("longshine.war");}private Path injectTarget(){String dir=config.getInitialization().getPaths().getInjectionDirectory();return blank(dir)?null:path(dir).resolve("longshine.war");}
    private static Path requiredDirectory(String value,String message){Path path=path(value);if(path==null||!Files.isDirectory(path))throw new IllegalArgumentException(message);return path;}private static Path path(String value){return blank(value)?null:Paths.get(value).toAbsolutePath().normalize();}
    private void persist(){try{JSON.writerWithDefaultPrettyPrinter().writeValue(recordsFile.toFile(),history);}catch(IOException e){throw new IllegalStateException("程序包记录写入失败",e);}}
    private void persistConfig(){if(configStore==null)return;try{configStore.save(config);}catch(IOException exception){throw new IllegalArgumentException("接口包设置保存失败",exception);}}
    private static void deleteTree(Path path)throws IOException{if(path==null||!Files.exists(path))return;Files.walkFileTree(path,new SimpleFileVisitor<Path>(){@Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs)throws IOException{Files.delete(file);return FileVisitResult.CONTINUE;}@Override public FileVisitResult postVisitDirectory(Path dir,IOException exc)throws IOException{Files.delete(dir);return FileVisitResult.CONTINUE;}});}
    private static List<Path> list(Path dir)throws IOException{List<Path> values=new ArrayList<Path>();try(java.nio.file.DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){for(Path path:stream)values.add(path);}return values;}private static Instant modified(Path path){try{return Files.getLastModifiedTime(path).toInstant();}catch(IOException e){return Instant.EPOCH;}}private static String version(Path path){return path==null||!Files.exists(path)?"-":VERSION.format(modified(path));}
    private static String extension(String name){int dot=name.toLowerCase().lastIndexOf('.');return dot<0?"":name.substring(dot).toLowerCase();}private static void validateName(String kind,String name){String ext=extension(name);if("FRONTEND".equals(kind)&&!".zip".equals(ext))throw new IllegalArgumentException("请选择 webapp.zip");if(("WAR".equals(kind)||"INJECT".equals(kind))&&!".war".equals(ext))throw new IllegalArgumentException("请选择 WAR 文件");if("INTERFACE".equals(kind)&&!".jar".equals(ext))throw new IllegalArgumentException("请选择 JAR 文件");}private static String kind(String value){String result=value==null?"":value.trim().toUpperCase();if(!result.equals("FRONTEND")&&!result.equals("WAR")&&!result.equals("INTERFACE")&&!result.equals("INJECT"))throw new IllegalArgumentException("程序包类型无效");return result;}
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
    public static final class StoredRecord{public String id,kind,operation,status,version,packagePath,logPath,startedAt,finishedAt,message;public long sizeBytes;public StoredRecord(){}PackageUpgradeView.Record view(){return new PackageUpgradeView.Record(id,kind,operation,status,version,packagePath,logPath,sizeBytes,startedAt,finishedAt,message);}}
private static final class MutableJob{final String id=UUID.randomUUID().toString(),kind,operation,executor;final Instant startedAt;final List<PackageUpgradeView.Stage> stages=new ArrayList<PackageUpgradeView.Stage>();final StringBuilder log=new StringBuilder();volatile String status="RUNNING",message="任务进行中";volatile Instant finishedAt;volatile Path previousPackage;volatile String previousVersion;MutableJob(String kind,String operation,String executor,Instant startedAt){this.kind=kind;this.operation=operation;this.executor=executor;this.startedAt=startedAt;}synchronized void stage(String key,String status,String message,Instant at){String label=label(key);for(int i=0;i<stages.size();i++)if(stages.get(i).getKey().equals(key)){stages.set(i,new PackageUpgradeView.Stage(key,label,status,message,at.toString()));log.append(label).append("：").append(message).append(System.lineSeparator());return;}stages.add(new PackageUpgradeView.Stage(key,label,status,message,at.toString()));log.append(label).append("：").append(message).append(System.lineSeparator());}synchronized void failRunningStages(String failure,Instant at){for(int i=0;i<stages.size();i++){PackageUpgradeView.Stage stage=stages.get(i);if("RUNNING".equals(stage.getStatus()))stages.set(i,new PackageUpgradeView.Stage(stage.getKey(),stage.getLabel(),"FAILED",failure,at.toString()));else if("WAITING".equals(stage.getStatus()))stages.set(i,new PackageUpgradeView.Stage(stage.getKey(),stage.getLabel(),"SKIPPED","前序步骤失败，未执行",at.toString()));}}synchronized void line(String value){log.append(value).append(System.lineSeparator());}void finish(String status,String message,Instant at){this.status=status;this.message=message;this.finishedAt=at;}boolean running(){return "RUNNING".equals(status);}PackageUpgradeView.Job view(){return new PackageUpgradeView.Job(id,kind,operation,status,message,log.toString(),startedAt.toString(),finishedAt==null?null:finishedAt.toString(),new ArrayList<PackageUpgradeView.Stage>(stages));}static String label(String key){Map<String,String> labels=new LinkedHashMap<String,String>();labels.put("RUNTIME_TOMCAT","Tomcat 启动");labels.put("RUNTIME_APPLICATION","HR 应用启动");labels.put("UPLOAD","程序包上传");labels.put("BACKUP","备份当前版本");labels.put("PREPARE","准备部署内容");labels.put("STOP","停止现有进程");labels.put("DEPLOY","部署新版本");labels.put("CACHE","清理缓存");labels.put("START","启动与验证");labels.put("INJECT","注入配置文件");labels.put("VERIFY","结果校验");return labels.containsKey(key)?labels.get(key):key;}}
}
