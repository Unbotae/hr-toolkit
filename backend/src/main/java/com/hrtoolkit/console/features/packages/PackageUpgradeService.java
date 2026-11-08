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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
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
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class PackageUpgradeService implements AutoCloseable {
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
    }

    public PackageUpgradeView view(){Map<String,PackageUpgradeView.PackageState> states=new LinkedHashMap<String,PackageUpgradeView.PackageState>();
        states.put("FRONTEND",state("FRONTEND","前端包升级",config.getInitialization().getPaths().isWorkDirectoriesVerified(),path(config.getInitialization().getPaths().getFrontendDirectory())));
        states.put("WAR",state("WAR","后端 WAR 升级","TOMCAT".equalsIgnoreCase(config.getInitialization().getMiddlewareType())&&config.getInitialization().getPaths().isTomcatVerified(),warTarget()));
        ToolkitConfig.InterfacePackage api=config.getInitialization().getInterfacePackage();states.put("INTERFACE",state("INTERFACE","接口 JAR 升级",config.getInitialization().isInterfaceEnabled()&&api.isVerified(),path(api.getJarPath())));
        states.put("INJECT",state("INJECT","WAR 配置注入",config.getInitialization().getPaths().isWorkDirectoriesVerified()&&regular(path(config.getInitialization().getApplicationConfigPath())),injectTarget()));
        List<PackageUpgradeView.Record> values=new ArrayList<PackageUpgradeView.Record>();for(StoredRecord record:history)values.add(record.view());
        return new PackageUpgradeView(Collections.unmodifiableMap(states),activeJob==null?null:activeJob.view(),Collections.unmodifiableList(values),
                new PackageUpgradeView.InterfaceSettings(config.getInitialization().isInterfaceEnabled(),api.isVerified(),api.getJarPath(),api.getConfigPath(),api.getStartCommand(),api.getPort(),api.getHealthUrl(),api.getStartupTimeoutSeconds()),clock.get().toString());}

    public synchronized PackageUpgradeView.Upload beginUpload(String rawKind,String name,long size){String kind=kind(rawKind);if(activeUpload!=null)throw new IllegalArgumentException("已有程序包正在上传");if(activeJob!=null&&activeJob.running())throw new IllegalArgumentException("程序包任务正在执行");
        validateName(kind,name);if(size<=0||size>MAX_UPLOAD)throw new IllegalArgumentException("文件为空或超过 1.5 GB");Path temp=uploads.resolve(kind.toLowerCase()+".uploading");try{Files.deleteIfExists(temp);Files.createFile(temp);}catch(IOException e){throw new IllegalArgumentException("上传临时文件创建失败",e);}activeUpload=new Upload(UUID.randomUUID().toString(),kind,name,size,temp);return activeUpload.view("UPLOADING","等待上传");}
    public synchronized PackageUpgradeView.Upload appendUpload(String id,long offset,byte[] data){Upload upload=requireUpload(id);if(offset!=upload.uploaded)throw new IllegalArgumentException("上传分片偏移不连续");if(upload.uploaded+data.length>upload.total){cancelInternal();throw new IllegalArgumentException("上传内容超过声明大小");}try(FileChannel channel=FileChannel.open(upload.temp,StandardOpenOption.WRITE)){channel.position(offset);ByteBuffer buffer=ByteBuffer.wrap(data);while(buffer.hasRemaining())channel.write(buffer);upload.uploaded+=data.length;return upload.view("UPLOADING","上传中");}catch(IOException e){cancelInternal();throw new IllegalArgumentException("程序包上传失败",e);}}
    public synchronized PackageUpgradeView completeUpload(String id){Upload upload=requireUpload(id);if(upload.uploaded!=upload.total)throw new IllegalArgumentException("程序包尚未完整上传");try{Validation validation=validate(upload.kind,upload.temp);String extension=extension(upload.name);Path target=uploads.resolve(upload.kind.toLowerCase()+extension);Files.move(upload.temp,target,StandardCopyOption.REPLACE_EXISTING);ready.put(upload.kind,new Uploaded(upload.kind,upload.name,target,validation.version,clock.get(),validation.sha256));activeUpload=null;return view();}catch(Exception e){cancelInternal();throw new IllegalArgumentException("程序包检查失败："+message(e),e);}}
    public synchronized PackageUpgradeView.Upload cancelUpload(String id){Upload upload=requireUpload(id);cancelInternal();return upload.view("CANCELED","上传已取消");}
    public synchronized String uploadKind(String id){return requireUpload(id).kind;}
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
    public synchronized PackageUpgradeView start(String rawKind,boolean clearRedis,String executorName){String kind=kind(rawKind);requireReady(kind);requireAvailable(kind);requireIdle();MutableJob job=new MutableJob(kind,"UPGRADE",executorName,clock.get());writeActiveMarker(job);activeJob=job;executor.execute(()->run(job,ready.get(kind).path,clearRedis,false));return view();}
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
        Path staging = root.resolve("staging").resolve(job.id);
        Path old = target.resolveSibling(target.getFileName() + ".hr-toolkit-old-" + job.id);
        job.stage("UPLOAD", "SUCCEEDED", "程序包检查通过", clock.get());
        job.stage("PREPARE", "RUNNING", "正在检查客户皮肤及登录资源", clock.get());
        try {
            String customer = FrontendReleaseVerifier.customerTag(config, middleware);
            Files.createDirectories(staging);
            extractFrontend(source, staging);
            FrontendReleaseVerifier.verify(staging, customer);
            FrontendPermissions.prepare(staging, target);
            List<FrontendPermissions.ReaderIdentity> readers = FrontendPermissions.nginxReaders(customer != null);
            FrontendPermissions.verifyParent(target, readers);
            job.stage("PREPARE", "SUCCEEDED", customer == null ? "包结构与静态资源已检查" : "客户 " + customer + " 的登录资源已检查", clock.get());
            job.stage("BACKUP", "RUNNING", "正在备份当前前端", clock.get());
            job.previousPackage = backupDirectory(target, "FRONTEND", job.startedAt);
            job.previousVersion = version(target);
            job.stage("BACKUP", "SUCCEEDED", "当前前端已备份", clock.get());
            job.stage("DEPLOY", "RUNNING", "正在替换前端目录", clock.get());
            Files.move(target, old);
            try {
                Files.move(staging, target);
                FrontendPermissions.verifyPublished(target, readers);
                FrontendReleaseVerifier.verify(target, customer);
            } catch (Exception failure) {
                // Keep the old deployment until checks run at the real published path.
                try {
                    Path failed = target.resolveSibling(target.getFileName() + ".hr-toolkit-failed-" + job.id);
                    if (Files.exists(target)) Files.move(target, failed);
                    Files.move(old, target);
                    deleteTree(failed);
                } catch (Exception restoreFailure) { failure.addSuppressed(restoreFailure); }
                throw failure;
            }
            deleteTree(old);
            job.stage("DEPLOY", "SUCCEEDED", "新前端已部署", clock.get());
            job.stage("VERIFY", "SUCCEEDED", readers.isEmpty() ? "登录静态资源已校验" : "Nginx 实际身份的目录遍历与资源读取校验通过", clock.get());
        } finally { deleteTree(staging); }
    }
    private void deployWar(MutableJob job,Path source,boolean clearRedis)throws Exception{Path target=warTarget();Files.createDirectories(target.getParent());job.stage("UPLOAD","SUCCEEDED","WAR 包检查通过",clock.get());job.stage("BACKUP","RUNNING","正在备份当前 WAR",clock.get());job.previousPackage=backupFile(target,"WAR",job.startedAt);job.previousVersion=version(target);job.stage("BACKUP","SUCCEEDED","当前 WAR 已备份",clock.get());
        job.stage("STOP","RUNNING","正在停止 Tomcat",clock.get());middleware.operateTomcat(config,"STOP",stopListener(job));job.stage("STOP","SUCCEEDED","Tomcat 已停止",clock.get());job.stage("DEPLOY","RUNNING","正在清理并部署新 WAR",clock.get());
        Files.deleteIfExists(target);deleteTree(target.getParent().resolve("longshine"));Files.copy(source,target,StandardCopyOption.REPLACE_EXISTING);job.stage("DEPLOY","SUCCEEDED","新 WAR 已部署",clock.get());if(clearRedis){job.stage("CACHE","RUNNING","正在清理当前 Redis 逻辑库",clock.get());middleware.flushRedis(config.getInitialization().getRedis());job.stage("CACHE","SUCCEEDED","Redis 缓存已清理",clock.get());}
        job.stage("START","RUNNING","正在启动 Tomcat 和 HR 应用",clock.get());middleware.operateTomcat(config,"START",listener(job));job.stage("START","SUCCEEDED","Tomcat、WAR 和前端入口已验证",clock.get());}
    private void deployInterface(MutableJob job,Path source)throws Exception{ToolkitConfig.InterfacePackage cfg=config.getInitialization().getInterfacePackage();Path target=path(cfg.getJarPath());Files.createDirectories(target.getParent());job.stage("UPLOAD","SUCCEEDED","JAR 包检查通过",clock.get());job.stage("BACKUP","RUNNING","正在备份当前接口包",clock.get());job.previousPackage=backupFile(target,"INTERFACE",job.startedAt);job.previousVersion=version(target);job.stage("BACKUP","SUCCEEDED","当前接口包已备份",clock.get());job.stage("STOP","RUNNING","正在停止旧接口进程",clock.get());interfaceRuntime.stop(cfg,job::line);job.stage("STOP","SUCCEEDED","旧接口进程已停止",clock.get());job.stage("DEPLOY","RUNNING","正在替换接口 JAR",clock.get());Files.copy(source,target,StandardCopyOption.REPLACE_EXISTING);job.stage("DEPLOY","SUCCEEDED","接口 JAR 已替换",clock.get());job.stage("START","RUNNING","正在启动并验证接口包",clock.get());interfaceRuntime.start(cfg,target.getParent(),job::line);job.stage("START","SUCCEEDED","接口进程和服务已就绪",clock.get());}
    private void injectWar(MutableJob job,Path source)throws Exception{Path application=path(config.getInitialization().getApplicationConfigPath());if(!Files.isRegularFile(application))throw new IllegalArgumentException("外置 application.yml 不存在");Path output=injectTarget();Files.createDirectories(output.getParent());job.stage("UPLOAD","SUCCEEDED","WAR 包结构检查通过",clock.get());job.stage("INJECT","RUNNING","正在写入 WEB-INF/classes/application.yml",clock.get());inject(source,application,output);job.stage("INJECT","SUCCEEDED","配置文件已注入",clock.get());job.stage("VERIFY","RUNNING","正在校验输出 WAR",clock.get());Validation check=validate("INJECT",output);String configHash=sha256(application);String injectedHash=sha256ZipEntry(output,"WEB-INF/classes/application.yml");if(!configHash.equals(injectedHash))throw new IllegalStateException("注入后的 application.yml 与外置配置不一致");job.line("输入 WAR SHA-256: "+sha256(source));job.line("配置文件 SHA-256: "+configHash);job.line("输出 WAR SHA-256: "+check.sha256);job.line("输出位置: "+output);job.stage("VERIFY","SUCCEEDED","输出 WAR 和配置内容校验通过",clock.get());}

    private MiddlewareRuntime.OperationListener stopListener(final MutableJob job){return new MiddlewareRuntime.OperationListener(){@Override public void onStage(String key,String status,String message){job.line(message);}@Override public void onLog(String line){job.line(line);}};}
    private MiddlewareRuntime.OperationListener listener(final MutableJob job){return new MiddlewareRuntime.OperationListener(){@Override public void onStage(String key,String status,String message){job.stage("RUNTIME_"+key,status,message,clock.get());}@Override public void onLog(String line){job.line(line);}};}
    private PackageUpgradeView.PackageState state(String kind,String label,boolean available,Path current){Uploaded upload=ready.get(kind);String version=current!=null&&Files.exists(current)?VERSION.format(modified(current)):"-";return new PackageUpgradeView.PackageState(kind,label,available,current==null?"":current.toString(),version,current!=null&&Files.exists(current)?"文件时间":"未识别",upload==null?null:upload.name,upload==null?null:upload.version,upload==null?null:upload.at.toString(),upload!=null,null);}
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
    private Validation validate(String kind,Path file)throws Exception{if("FRONTEND".equals(kind)){Charset charset=zipCharset(file);scanZip(file,false,charset);Path temp=root.resolve("validate-"+UUID.randomUUID());try{extractFrontend(file,temp,charset);if(!hasFrontendEntry(temp))throw new IllegalArgumentException("前端包中未找到入口文件");}finally{deleteTree(temp);}}else if("WAR".equals(kind)||"INJECT".equals(kind)){if(!scanZip(file,true,zipCharset(file)))throw new IllegalArgumentException("WAR 中未找到 WEB-INF 目录");}else{try(ZipFile zip=new ZipFile(file.toFile())){if(zip.getEntry("META-INF/MANIFEST.MF")==null)throw new IllegalArgumentException("JAR 中未找到 MANIFEST.MF");}}return new Validation(version(file),sha256(file));}
    private static Charset zipCharset(Path file)throws IOException{try{scanZip(file,false,StandardCharsets.UTF_8);return StandardCharsets.UTF_8;}catch(IllegalArgumentException exception){Charset gbk=Charset.forName("GBK");scanZip(file,false,gbk);return gbk;}}
    private static boolean scanZip(Path file,boolean war,Charset charset)throws IOException{boolean marker=false;try(ZipInputStream in=new ZipInputStream(Files.newInputStream(file),charset)){ZipEntry entry;int count=0;while((entry=in.getNextEntry())!=null){String name=entry.getName().replace('\\','/');if(name.startsWith("/")||name.contains("../"))throw new IllegalArgumentException("压缩包包含不安全路径");if(war&&name.startsWith("WEB-INF/"))marker=true;if(++count>500000)throw new IllegalArgumentException("压缩包文件数量过多");}}return marker;}
    private static void extractFrontend(Path zip,Path output)throws IOException{extractFrontend(zip,output,zipCharset(zip));}
    private static void extractFrontend(Path zip,Path output,Charset charset)throws IOException{Files.createDirectories(output);unzip(zip,output,charset);Path first=output.resolve("webapp");if(Files.isDirectory(first)){if(Files.isDirectory(first.resolve("webapp")))throw new IllegalArgumentException("前端包存在 webapp/webapp 双层目录，请重新打包");List<Path> children=list(first);for(Path child:children)Files.move(child,output.resolve(child.getFileName()),StandardCopyOption.REPLACE_EXISTING);deleteTree(first);}}
    private static void unzip(Path zip,Path output,Charset charset)throws IOException{try(ZipInputStream in=new ZipInputStream(Files.newInputStream(zip),charset)){ZipEntry entry;byte[] buffer=new byte[8192];while((entry=in.getNextEntry())!=null){Path target=output.resolve(entry.getName()).normalize();if(!target.startsWith(output))throw new IllegalArgumentException("压缩包包含不安全路径");if(entry.isDirectory())Files.createDirectories(target);else{Files.createDirectories(target.getParent());try(OutputStream out=Files.newOutputStream(target)){int read;while((read=in.read(buffer))>=0)out.write(buffer,0,read);}}}}}
    private static void inject(Path war,Path config,Path output)throws IOException{Path temp=output.resolveSibling(output.getFileName()+".tmp");try(ZipInputStream in=new ZipInputStream(Files.newInputStream(war));ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(temp))){ZipEntry entry;byte[] buffer=new byte[8192];boolean replaced=false;while((entry=in.getNextEntry())!=null){String name=entry.getName();if("WEB-INF/classes/application.yml".equals(name)){if(!replaced){out.putNextEntry(new ZipEntry(name));Files.copy(config,out);out.closeEntry();replaced=true;}continue;}out.putNextEntry(new ZipEntry(name));int read;while((read=in.read(buffer))>=0)out.write(buffer,0,read);out.closeEntry();}if(!replaced){out.putNextEntry(new ZipEntry("WEB-INF/classes/application.yml"));Files.copy(config,out);out.closeEntry();}}Files.move(temp,output,StandardCopyOption.REPLACE_EXISTING);}
    private static void zipDirectory(Path root,Path zip)throws IOException{try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(zip))){Files.walkFileTree(root,new SimpleFileVisitor<Path>(){@Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs)throws IOException{ZipEntry entry=new ZipEntry(root.relativize(file).toString().replace('\\','/'));entry.setTime(attrs.lastModifiedTime().toMillis());out.putNextEntry(entry);Files.copy(file,out);out.closeEntry();return FileVisitResult.CONTINUE;}});}}
    private void requireAvailable(String kind){PackageUpgradeView.PackageState state=view().getPackages().get(kind);if(state==null||!state.isAvailable())throw new IllegalArgumentException(state==null?"程序包类型无效":state.getLabel()+"当前不可用");}private void requireReady(String kind){if(!ready.containsKey(kind))throw new IllegalArgumentException("请先上传并检查程序包");}private void requireIdle(){if(activeJob!=null&&activeJob.running())throw new IllegalArgumentException("已有程序包任务正在执行");}
    private Upload requireUpload(String id){if(activeUpload==null||!activeUpload.id.equals(id))throw new IllegalArgumentException("上传会话不存在");return activeUpload;}private void cancelInternal(){if(activeUpload!=null)try{Files.deleteIfExists(activeUpload.temp);}catch(IOException ignored){}activeUpload=null;}
    @Override public synchronized void close(){cancelInternal();if(executor instanceof ExecutorService)((ExecutorService)executor).shutdownNow();}
    private StoredRecord record(String id){for(StoredRecord r:history)if(r.id.equals(id))return r;throw new IllegalArgumentException("程序包记录不存在");}
    private Path warTarget(){String home=config.getInitialization().getPaths().getTomcatHome();return blank(home)?null:path(home).resolve("webapps").resolve("longshine.war");}private Path injectTarget(){String dir=config.getInitialization().getPaths().getInjectionDirectory();return blank(dir)?null:path(dir).resolve("longshine.war");}
    private static Path requiredDirectory(String value,String message){Path path=path(value);if(path==null||!Files.isDirectory(path)||!Files.isWritable(path))throw new IllegalArgumentException(message);return path;}private static Path path(String value){return blank(value)?null:Paths.get(value).toAbsolutePath().normalize();}
    private void persist(){try{JSON.writerWithDefaultPrettyPrinter().writeValue(recordsFile.toFile(),history);}catch(IOException e){throw new IllegalStateException("程序包记录写入失败",e);}}
    private void persistConfig(){if(configStore==null)return;try{configStore.save(config);}catch(IOException exception){throw new IllegalArgumentException("接口包设置保存失败",exception);}}
    private static void deleteTree(Path path)throws IOException{if(path==null||!Files.exists(path))return;Files.walkFileTree(path,new SimpleFileVisitor<Path>(){@Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs)throws IOException{Files.delete(file);return FileVisitResult.CONTINUE;}@Override public FileVisitResult postVisitDirectory(Path dir,IOException exc)throws IOException{Files.delete(dir);return FileVisitResult.CONTINUE;}});}
    private static List<Path> list(Path dir)throws IOException{List<Path> values=new ArrayList<Path>();try(java.nio.file.DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){for(Path path:stream)values.add(path);}return values;}private static Instant modified(Path path){try{return Files.getLastModifiedTime(path).toInstant();}catch(IOException e){return Instant.EPOCH;}}private static String version(Path path){return path==null||!Files.exists(path)?"-":VERSION.format(modified(path));}
    private static boolean hasFrontendEntry(Path directory)throws IOException{try(java.nio.file.DirectoryStream<Path> stream=Files.newDirectoryStream(directory)){for(Path path:stream){String name=path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);if(("index.html".equals(name)||"login.html".equals(name)||"home.html".equals(name))&&Files.isRegularFile(path)&&Files.isReadable(path))return true;}}return false;}
    private static String extension(String name){int dot=name.toLowerCase().lastIndexOf('.');return dot<0?"":name.substring(dot).toLowerCase();}private static void validateName(String kind,String name){String ext=extension(name);if("FRONTEND".equals(kind)&&!".zip".equals(ext))throw new IllegalArgumentException("请选择 webapp.zip");if(("WAR".equals(kind)||"INJECT".equals(kind))&&!".war".equals(ext))throw new IllegalArgumentException("请选择 WAR 文件");if("INTERFACE".equals(kind)&&!".jar".equals(ext))throw new IllegalArgumentException("请选择 JAR 文件");}private static String kind(String value){String result=value==null?"":value.trim().toUpperCase();if(!result.equals("FRONTEND")&&!result.equals("WAR")&&!result.equals("INTERFACE")&&!result.equals("INJECT"))throw new IllegalArgumentException("程序包类型无效");return result;}
    private static String sha256(Path path)throws Exception{MessageDigest digest=MessageDigest.getInstance("SHA-256");try(InputStream in=Files.newInputStream(path)){byte[] buffer=new byte[8192];int read;while((read=in.read(buffer))>=0)digest.update(buffer,0,read);}return hex(digest.digest());}private static String sha256ZipEntry(Path zipPath,String entryName)throws Exception{MessageDigest digest=MessageDigest.getInstance("SHA-256");try(ZipFile zip=new ZipFile(zipPath.toFile())){ZipEntry entry=zip.getEntry(entryName);if(entry==null||entry.isDirectory())throw new IllegalStateException("输出 WAR 中未找到 application.yml");try(InputStream in=zip.getInputStream(entry)){byte[] buffer=new byte[8192];int read;while((read=in.read(buffer))>=0)digest.update(buffer,0,read);}}return hex(digest.digest());}private static String hex(byte[] digest){StringBuilder out=new StringBuilder();for(byte value:digest)out.append(String.format("%02x",value&255));return out.toString();}private static boolean regular(Path path){return path!=null&&Files.isRegularFile(path);}private static long size(Path path){try{return path!=null&&Files.isRegularFile(path)?Files.size(path):0;}catch(IOException e){return 0;}}private static String message(Throwable t){Throwable v=t;while(v.getCause()!=null)v=v.getCause();return v.getMessage()==null?v.getClass().getSimpleName():v.getMessage();}private static boolean blank(String v){return v==null||v.trim().isEmpty();}
    private static final class Validation{final String version,sha256;Validation(String version,String sha256){this.version=version;this.sha256=sha256;}}private static final class Uploaded{final String kind,name,version,sha256;final Path path;final Instant at;Uploaded(String kind,String name,Path path,String version,Instant at,String sha256){this.kind=kind;this.name=name;this.path=path;this.version=version;this.at=at;this.sha256=sha256;}}
    private static final class Upload{final String id,kind,name;final long total;final Path temp;long uploaded;Upload(String id,String kind,String name,long total,Path temp){this.id=id;this.kind=kind;this.name=name;this.total=total;this.temp=temp;}PackageUpgradeView.Upload view(String state,String message){return new PackageUpgradeView.Upload(id,state,message,uploaded,total);}}
    public static final class StoredRecord{public String id,kind,operation,status,version,packagePath,logPath,startedAt,finishedAt,message;public long sizeBytes;public StoredRecord(){}PackageUpgradeView.Record view(){return new PackageUpgradeView.Record(id,kind,operation,status,version,packagePath,logPath,sizeBytes,startedAt,finishedAt,message);}}
private static final class MutableJob{final String id=UUID.randomUUID().toString(),kind,operation,executor;final Instant startedAt;final List<PackageUpgradeView.Stage> stages=new ArrayList<PackageUpgradeView.Stage>();final StringBuilder log=new StringBuilder();volatile String status="RUNNING",message="任务进行中";volatile Instant finishedAt;volatile Path previousPackage;volatile String previousVersion;MutableJob(String kind,String operation,String executor,Instant startedAt){this.kind=kind;this.operation=operation;this.executor=executor;this.startedAt=startedAt;}synchronized void stage(String key,String status,String message,Instant at){String label=label(key);for(int i=0;i<stages.size();i++)if(stages.get(i).getKey().equals(key)){stages.set(i,new PackageUpgradeView.Stage(key,label,status,message,at.toString()));log.append(label).append("：").append(message).append(System.lineSeparator());return;}stages.add(new PackageUpgradeView.Stage(key,label,status,message,at.toString()));log.append(label).append("：").append(message).append(System.lineSeparator());}synchronized void failRunningStages(String failure,Instant at){for(int i=0;i<stages.size();i++){PackageUpgradeView.Stage stage=stages.get(i);if("RUNNING".equals(stage.getStatus()))stages.set(i,new PackageUpgradeView.Stage(stage.getKey(),stage.getLabel(),"FAILED",failure,at.toString()));else if("WAITING".equals(stage.getStatus()))stages.set(i,new PackageUpgradeView.Stage(stage.getKey(),stage.getLabel(),"SKIPPED","前序步骤失败，未执行",at.toString()));}}synchronized void line(String value){log.append(value).append(System.lineSeparator());}void finish(String status,String message,Instant at){this.status=status;this.message=message;this.finishedAt=at;}boolean running(){return "RUNNING".equals(status);}PackageUpgradeView.Job view(){return new PackageUpgradeView.Job(id,kind,operation,status,message,log.toString(),startedAt.toString(),finishedAt==null?null:finishedAt.toString(),new ArrayList<PackageUpgradeView.Stage>(stages));}static String label(String key){Map<String,String> labels=new LinkedHashMap<String,String>();labels.put("RUNTIME_TOMCAT","Tomcat 启动");labels.put("RUNTIME_APPLICATION","HR 应用启动");labels.put("RUNTIME_FRONTEND","前端入口检查");labels.put("UPLOAD","程序包检查");labels.put("BACKUP","备份当前版本");labels.put("PREPARE","准备部署内容");labels.put("STOP","停止现有进程");labels.put("DEPLOY","部署新版本");labels.put("CACHE","清理缓存");labels.put("START","启动与验证");labels.put("INJECT","注入配置文件");labels.put("VERIFY","结果校验");return labels.containsKey(key)?labels.get(key):key;}}
}
