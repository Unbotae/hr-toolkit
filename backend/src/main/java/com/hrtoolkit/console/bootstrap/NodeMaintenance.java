package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.features.logs.LogCleanupService;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.platform.capability.CapabilityService;
import com.hrtoolkit.console.features.database.backup.ScheduledBackupSpool;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.auth.SecondaryUnlockService;
import com.hrtoolkit.console.platform.auth.SecondaryPasswordRecoveryService;
import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.capability.RiskOperationDeniedException;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.BooleanSupplier;
import com.hrtoolkit.console.platform.transport.NodeRoutePolicy;

public final class NodeMaintenance implements AutoCloseable {
    private static final long IDLE_NANOS = Duration.ofMinutes(30).toNanos();
    private static final long OBSERVER_PRESENCE_NANOS = Duration.ofSeconds(40).toNanos();

    private final SecondaryUnlockService passwords;
    private final SecondaryPasswordRecoveryService recovery;
    private final Path configuration;
    private final Path work;
    private final LongSupplier nanoClock;
    private final ScheduledExecutorService collector;
    private final BooleanSupplier observerAvailable;
    private final Map<String, Lease> leases = new HashMap<>();
    private MaintenanceProcess worker;
    private CapabilityService cleanupCapabilities;
    private NotificationService cleanupNotifications;
    private ScheduledExecutorService cleanupTimer;
    private int activeCalls;
    private boolean backupVerificationInProgress;
    private boolean scheduledHistoryInProgress;
    private boolean closed;

    NodeMaintenance(ToolkitConfig config, YamlConfigStore store, Path configuration, Path work, LongSupplier nanoClock) {
        this(config, store, configuration, work, nanoClock, () -> true);
    }

    NodeMaintenance(ToolkitConfig config, YamlConfigStore store, Path configuration, Path work,
                    LongSupplier nanoClock, BooleanSupplier observerAvailable) {
        SecretHasher hasher = new SecretHasher();
        this.passwords = new SecondaryUnlockService(config.getInitialization().getSecurity(), hasher, Instant::now);
        this.recovery = new SecondaryPasswordRecoveryService(config, store, hasher, passwords, Instant::now);
        this.configuration = configuration;
        this.work = work;
        this.nanoClock = nanoClock;
        this.observerAvailable = observerAvailable;
        collector = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "hr-toolkit-maintenance-idle");
            thread.setDaemon(true);
            return thread;
        });
        collector.scheduleWithFixedDelay(this::collectIdle, 1, 1, TimeUnit.SECONDS);
    }

    public synchronized SecondaryUnlockService.UnlockGrant unlock(Session session, String window, String password)
            throws IOException {
        return enable(session, window, password, false);
    }

    public synchronized SecondaryUnlockService.UnlockGrant unlockFromCenter(Session session, String window) throws IOException {
        if (!centralAuthorization()) throw new IllegalArgumentException("节点未使用主控身份配置");
        return enable(session, window, null, true);
    }

    public boolean backupStopPending() throws IOException {
        ToolkitConfig.DatabaseBackup backup=DatabaseServerBackupPlan.snapshot(work.resolve("automatic-backup")).getDatabaseBackup();
        return !backup.getSchedule().isEnabled() && backup.getScheduleBinding()!=null && backup.getScheduleBinding().stopped;
    }

    public Map<String,String> backupHostFingerprint(String host,int port,String type) throws IOException {
        return com.hrtoolkit.console.features.database.backup.BackupSshHostProbe.probe(new YamlConfigStore(configuration).load(),host,port,type);
    }

    public ToolkitConfig.DatabaseBackup verifyInitializationBackup(Session actor, String window, String token,
                                                                  boolean settings, byte[] body) throws IOException {
        if (settings) {
            backupAction(actor,window,token,"POST","/backup/verify",body);
        } else {
            synchronized (this) {
                if ("READY".equals(new YamlConfigStore(configuration).load().getInitializationState()))
                    throw new IllegalArgumentException("初始化已完成，请通过设置重新验证");
                if (closed || worker != null || activeCalls != 0 || backupVerificationInProgress)
                    throw new IllegalArgumentException("维护进程正在处理请求，请稍后重试");
                backupVerificationInProgress = true;
            }
            try (MaintenanceProcess verifier=MaintenanceProcess.start(configuration,work)) {
                verifier.backupAction("POST","/backup/verify",actor.getUsername(),body);
            } finally {
                synchronized (this) { backupVerificationInProgress=false; }
            }
        }
        return new YamlConfigStore(configuration).load().getDatabaseBackup();
    }

    public JsonNode databaseIdentity(boolean matched) throws IOException {
        ToolkitConfig node = new YamlConfigStore(configuration).load();
        ToolkitConfig.Initialization init = node.getInitialization();
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode result = json.createObjectNode();
        if (matched && "READY".equals(node.getInitializationState()) && init.isDatabaseVerified() && !init.isRevalidationPending())
            result.set("binding", com.hrtoolkit.console.features.database.CenterDatabaseCoordinator.identity(init.getDatabase()));
        Path file = work.resolve("automatic-backup/plan.vault");
        if (Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            ToolkitConfig plan = new YamlConfigStore(file).load();
            ToolkitConfig.BackupSchedule schedule = plan.getDatabaseBackup().getSchedule();
            com.fasterxml.jackson.databind.node.ObjectNode state = result.putObject("plan")
                    .put("enabled",schedule.isEnabled()).put("publication",schedule.getPublicationId())
                    .put("previousPublication",schedule.getSupersededPublicationId())
                    .put("pending",!schedule.isEnabled() && plan.getDatabaseBackup().getScheduleBinding()!=null && plan.getDatabaseBackup().getScheduleBinding().stopped);
            if (plan.getInitialization().isDatabaseVerified())
                state.set("binding",com.hrtoolkit.console.features.database.CenterDatabaseCoordinator.identity(plan.getInitialization().getDatabase()));
        }
        Path summary = work.resolve("database-upgrade/shared-result.json");
        if (Files.isRegularFile(summary, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(summary) < 8192)
            result.set("upgrade",json.readTree(summary.toFile()));
        return result;
    }

    public boolean centralAuthorization() { return YamlConfigStore.isVault(configuration); }

    private SecondaryUnlockService.UnlockGrant enable(Session session, String window, String password, boolean trusted) throws IOException {
        if (closed) {
            throw new IOException("维护服务已关闭");
        }
        if (session == null || session.getToken().isEmpty()) {
            throw new IllegalArgumentException("登录会话无效");
        }
        collectIdle();
        SecondaryUnlockService.UnlockGrant grant = trusted ? passwords.grantAuthenticatedWindow(session, window) : passwords.unlock(session, window, password);
        removeWindow(session, window);
        if (worker != null && worker.isDraining()) {
            if (!worker.awaitExit(1)) {
                passwords.lock(session, window);
                throw new IOException("维护进程正在收尾，请稍后再启用");
            }
            worker = null;
        }
        if (worker == null) {
            try {
                worker = MaintenanceProcess.start(configuration, work);
            } catch (IOException | RuntimeException failure) {
                passwords.lock(session, window);
                throw failure;
            }
        }
        leases.put(grant.getToken(), new Lease(session, window, nanoClock.getAsLong()));
        return grant;
    }

    public synchronized boolean isUnlocked(Session session, String window, String token) {
        collectIdle();
        return worker != null && leases.containsKey(token) && passwords.isUnlocked(session, window, token);
    }

    public synchronized void lock(Session session, String window) {
        if (centralAuthorization() && worker != null && worker.isAlive()) {
            if (leases.values().stream().noneMatch(lease -> lease.matches(session, window)))
                throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先验证当前系统的二级密码");
            if (activeCalls > 0 || backupVerificationInProgress || workerBusy() ||
                    leases.values().stream().anyMatch(lease -> lease.observing)) {
                throw new IllegalArgumentException("还有正在执行的操作，不能关闭运维包");
            }
            clearLeases();
            stopWorker();
            return;
        }
        if (session != null && window != null) {
            passwords.lock(session, window);
            removeWindow(session, window);
        }
        collectIdle();
    }

    public synchronized String recoveryQuestion() {
        return recovery.question();
    }

    public synchronized void resetPassword(Session session, String answer, String password, String confirmation) {
        recovery.reset(session, answer, password, confirmation);
        passwords.revokeAll();
        clearLeases();
        collectIdle();
    }

    synchronized void startLogCleanup(CapabilityService capabilities,NotificationService notifications) {
        cleanupCapabilities = capabilities;
        cleanupNotifications = notifications;
        cleanupTimer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task,"hr-node-log-cleanup-timer"); thread.setDaemon(true); return thread;
        });
        cleanupTimer.scheduleWithFixedDelay(this::runScheduledCleanup,10,60,TimeUnit.SECONDS);
    }

    public LogCleanupService cleanupSnapshot() throws IOException {
        return LogCleanupService.snapshot(new YamlConfigStore(configuration).load(),work,
                scope -> cleanupCapabilities.decision(MaintenanceLogCleanup.capability(scope)).isAvailable());
    }

    public JsonNode changeLogCleanup(Session session,String window,String token,String scope,String action,String body) throws IOException {
        JsonNode result = callWorker(session,window,token,p -> p.logCleanup(scope,action,session.getUsername(),body));
        reportCleanupFailure(scope,result);
        return result;
    }

    private void runScheduledCleanup() {
        try (LogCleanupService snapshot = cleanupSnapshot()) {
            for (String scope : new String[]{"app","tomcat"}) {
                if (!snapshot.isDue(scope)) continue;
                MaintenanceProcess selected;
                synchronized(this) {
                    if (closed || backupVerificationInProgress) return;
                    if (worker == null || !worker.isAlive()) worker = MaintenanceProcess.start(configuration,work);
                    selected = worker; activeCalls++;
                }
                try {
                    if (cleanupCapabilities.decision(MaintenanceLogCleanup.capability(scope)).isAvailable())
                        reportCleanupFailure(scope,selected.logCleanup(scope,"scheduled","system","{}"));
                } finally { synchronized(this) {activeCalls--; } }
            }
        } catch (IOException | RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(NodeMaintenance.class).warn("自动清理检查失败",failure);
        }
    }

    private void reportCleanupFailure(String scope, JsonNode result) {
        if (cleanupNotifications!=null && result!=null && "FAILED".equals(result.path("status").asText()))
            cleanupNotifications.publishWarning("LOG_CLEANUP:"+scope,"日志清理","app".equals(scope)?"应用日志清理失败":"Tomcat 日志清理失败");
    }

    public JsonNode middlewareStatus(Session session, String window, String token) throws IOException {
        return middlewareStatus(session, window, token, false);
    }

    public JsonNode middlewareStatus(Session session, String window, String token, boolean polling) throws IOException {
        return callWorker(session, window, token, !polling, MaintenanceProcess::middlewareStatus);
    }

    public JsonNode databaseRelations(Session session, String window, String token, String query,
                                      boolean interactive) throws IOException {
        return callWorker(session, window, token, interactive, process -> {
            JsonNode result = process.databaseRelations(query);
            if (!isUnlocked(session, window, token)) {
                throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先输入二级密码启用运维功能");
            }
            return result;
        });
    }

    public JsonNode sqlDebug(Session session, String window, String token, String action, String query) throws IOException {
        MaintenanceProcess process;
        String scope;
        synchronized (this) {
            if (!isUnlocked(session, window, token)) throw observerAuthorizationRequired();
            Lease lease = leases.get(token);
            if (!"view".equals(action)) lease.lastUsed = nanoClock.getAsLong();
            if (lease.observerScope == null) lease.observerScope = UUID.randomUUID().toString().replace("-", "");
            if ("start".equals(action)) lease.observing = true;
            if (lease.observing) lease.lastObserverContact = nanoClock.getAsLong();
            scope = lease.observerScope;
            process = worker;
        }
        JsonNode result = process.sqlDebug(scope, session.getUsername(), action, query);
        synchronized (this) {
            if (!isUnlocked(session, window, token) || !Objects.equals(scope, leases.get(token).observerScope)) {
                throw observerAuthorizationRequired();
            }
        }
        return result;
    }

    public synchronized boolean windowStatus(Session session, String window, String token) {
        if (!isUnlocked(session, window, token)) return false;
        Lease lease = leases.get(token);
        if (lease.observing) lease.lastObserverContact = nanoClock.getAsLong();
        return true;
    }

    private static RiskOperationDeniedException observerAuthorizationRequired() {
        return new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先输入二级密码启用运维功能");
    }

    public JsonNode backupHistory(Session session, String window, String token) throws IOException {
        return backupHistory(session, window, token, false);
    }

    public JsonNode backupHistory(Session session, String window, String token, boolean poll) throws IOException {
        return callWorker(session, window, token, !poll, MaintenanceProcess::backupHistory);
    }

    public JsonNode backupSchedule(Session session, String window, String token) throws IOException {
        return callWorker(session, window, token, MaintenanceProcess::backupSchedule);
    }

    public JsonNode scheduledBackupHistory(Session session, String window, String token) throws IOException {
        return callWorker(session, window, token, true, false, true, MaintenanceProcess::scheduledBackupHistory);
    }

    public Path prepareScheduledBackupDownload(Session session, String window, String token) throws IOException {
        if (!isUnlocked(session, window, token)) {
            throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先输入二级密码启用运维功能");
        }
        return ScheduledBackupSpool.prepare(work);
    }

    public boolean hasBackupDownloadGrant(Session session, String window, String token) {
        return passwords.isUnlocked(session, window, token);
    }

    public Path scheduledBackupArtifact(Session session, String window, String token, String id, boolean log,
                                        Path receiver) throws IOException {
        JsonNode reply = callWorker(session, window, token, true, false, true,
                process -> process.scheduledBackupArtifact(id, log, receiver.getFileName().toString()));
        Path file = ScheduledBackupSpool.require(ScheduledBackupSpool.root(work), reply.path("path").asText());
        if (!receiver.equals(file.getParent())) throw new IOException("自动备份接收目录不一致");
        if (!isUnlocked(session, window, token)) {
            ScheduledBackupSpool.release(file);
            throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先输入二级密码启用运维功能");
        }
        return file;
    }

    public JsonNode backupAction(Session session, String window, String token, String method, String path,
                                 byte[] body) throws IOException {
        return callWorker(session, window, token, true, "/backup/verify".equals(path) || "/backup/schedule".equals(path),
                process -> process.backupAction(method, path, session.getUsername(), body));
    }

    public Path backupArtifact(Session session, String window, String token, String id, boolean log) throws IOException {
        JsonNode artifact = callWorker(session, window, token, process -> process.backupArtifact(id, log));
        return java.nio.file.Paths.get(artifact.path("path").asText());
    }

    public JsonNode databaseUpgrade(Session session, String window, String token, String method, String path,
                                    String query, byte[] body) throws IOException {
        return callWorker(session, window, token, !"GET".equals(method) || NodeRoutePolicy.isDatabaseUpgradeLog(path),
                process -> {
                    if ((NodeRoutePolicy.DATABASE_UPGRADE + "/upload/init").equals(path)) {
                        synchronized (this) {
                            if (!isUnlocked(session, window, token)) throw observerAuthorizationRequired();
                            leases.get(token).upgradeUploadRequested = true;
                        }
                    }
                    JsonNode result = process.databaseUpgrade(method, path, query, session.getUsername(), token, body);
                    if (!isUnlocked(session, window, token)) throw observerAuthorizationRequired();
                    return result;
                });
    }

    public Path databaseUpgradeLog(JsonNode result, boolean failures) throws IOException {
        Path jobs = work.resolve("database-upgrade").resolve("jobs").toRealPath();
        Path file = Paths.get(result.path("path").asText()).toAbsolutePath().normalize();
        Path directory = file.getParent();
        if (directory == null || !jobs.equals(directory.getParent()) || Files.isSymbolicLink(directory)
                || !file.getFileName().toString().equals(failures ? "DBUpdateLog.txt" : "output.log")
                || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("升级日志不在节点记录目录中");
        }
        return file;
    }

    public JsonNode packageHistory(String recordId) throws IOException {
        return recordId == null ? com.hrtoolkit.console.features.packages.PackageHistory.read(work, new YamlConfigStore(configuration).load())
                : com.hrtoolkit.console.features.packages.PackageHistory.catalina(work, new YamlConfigStore(configuration).load(), recordId);
    }

    public JsonNode packageUpgrade(Session session, String window, String token, String method, String path,
                                   String query, byte[] body) throws IOException {
        return callWorker(session, window, token, !"GET".equals(method) || NodeRoutePolicy.isPackageArtifact(path),
                process -> {
                    if (!"GET".equals(method)) {
                        synchronized (this) {
                            if (!isUnlocked(session, window, token)) throw observerAuthorizationRequired();
                            leases.get(token).upgradeUploadRequested = true;
                        }
                    }
                    JsonNode result = process.packageUpgrade(method, path, query, session.getUsername(), token, body);
                    if (!isUnlocked(session, window, token)) throw observerAuthorizationRequired();
                    return result;
                });
    }

    public Path retainedPackage(JsonNode result, String kind) throws IOException {
        if (!java.util.Arrays.asList("WAR", "FRONTEND", "INTERFACE").contains(kind)) throw new IOException("程序包类型无效");
        String relative = "package-upgrade/versions/" + kind.toLowerCase(java.util.Locale.ROOT);
        Path directory = work.toAbsolutePath().normalize().resolve(relative);
        Path file = Paths.get(result.path("path").asText()).toAbsolutePath().normalize();
        if (!directory.equals(file.getParent()) || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || !directory.toRealPath().equals(work.toRealPath().resolve(relative))) {
            throw new IOException("版本包不在节点版本目录中");
        }
        return file;
    }

    public Path packageArtifact(JsonNode result, boolean injection) throws IOException {
        Path file = Paths.get(result.path("path").asText()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("程序包产物不可用");
        }
        if (injection) {
            String binding = new YamlConfigStore(configuration).load().getInitialization().getPaths().getInjectionDirectory();
            if (binding == null || binding.trim().isEmpty()
                    || !file.equals(Paths.get(binding).toAbsolutePath().normalize().resolve("longshine.war"))) {
                throw new IOException("注入后的 WAR 不在当前配置的输出目录中");
            }
        } else {
            Path logs = work.resolve("package-upgrade/jobs").toAbsolutePath().normalize();
            if (!logs.equals(file.getParent()) || Files.isSymbolicLink(logs)
                    || !file.getFileName().toString().matches(NodeRoutePolicy.SCHEDULED_BACKUP_ID + "\\.log")) {
                throw new IOException("操作日志不在节点记录目录中");
            }
        }
        return file;
    }

    public JsonNode startTomcat(Session session, String window, String token, String action) throws IOException {
        return callWorker(session, window, token, process -> process.startTomcat(action, session.getUsername()));
    }

    public JsonNode flushRedis(Session session, String window, String token) throws IOException {
        return callWorker(session, window, token, process -> process.flushRedis(session.getUsername()));
    }

    private JsonNode callWorker(Session session, String window, String token, WorkerCall call) throws IOException {
        return callWorker(session, window, token, true, call);
    }

    private JsonNode callWorker(Session session, String window, String token, boolean touch, WorkerCall call) throws IOException {
        return callWorker(session, window, token, touch, false, call);
    }

    private JsonNode callWorker(Session session, String window, String token, boolean touch, boolean backupVerification,
                                WorkerCall call) throws IOException {
        return callWorker(session, window, token, touch, backupVerification, false, call);
    }

    private JsonNode callWorker(Session session, String window, String token, boolean touch, boolean backupVerification,
                                boolean scheduledHistory, WorkerCall call) throws IOException {
        MaintenanceProcess selected;
        Lease lease;
        synchronized (this) {
            if (!isUnlocked(session, window, token)) {
                throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先输入二级密码启用运维功能");
            }
            if (backupVerificationInProgress || backupVerification && activeCalls != 0
                    || scheduledHistory && scheduledHistoryInProgress) {
                throw new IllegalArgumentException("维护进程正在处理请求，请稍后重试");
            }
            backupVerificationInProgress = backupVerification;
            lease = leases.get(token);
            if (touch) lease.lastUsed = nanoClock.getAsLong();
            if (scheduledHistory) scheduledHistoryInProgress = true;
            else activeCalls++;
            selected = worker;
        }
        try {
            return call.invoke(selected);
        } finally {
            synchronized (this) {
                if (touch) lease.lastUsed = nanoClock.getAsLong();
                if (scheduledHistory) scheduledHistoryInProgress = false;
                else activeCalls--;
                if (backupVerification) backupVerificationInProgress = false;
                collectIdle();
            }
        }
    }

    synchronized void collectIdle() {
        if (worker != null && !worker.isAlive()) {
            clearLeases();
            stopWorker();
            return;
        }
        long now = nanoClock.getAsLong();
        if (centralAuthorization() && worker != null && !worker.isDraining() &&
                leases.values().stream().anyMatch(l -> now - l.lastUsed >= IDLE_NANOS)) {
            if (activeCalls > 0 || backupVerificationInProgress) return;
            try {
                JsonNode info = worker.activity();
                if (info.path("busy").asBoolean(true)) return;
                long since = info.path("sinceFinishedNanos").asLong(Long.MAX_VALUE);
                if (since < IDLE_NANOS) {
                    for (Lease l : leases.values()) if (now - l.lastUsed > since) l.lastUsed = now - since;
                }
            } catch (IOException unavailable) { return; }
        }
        leases.entrySet().removeIf(entry -> {
            Lease lease = entry.getValue();
            if (lease.observing && (!observerAvailable.getAsBoolean()
                    || now - lease.lastObserverContact >= OBSERVER_PRESENCE_NANOS)) {
                discardObserver(lease);
            }
            if (now - lease.lastUsed < IDLE_NANOS) {
                return false;
            }
            passwords.lock(lease.session, lease.window);
            discardObserver(lease);
            discardUpgradeUpload(entry.getKey(), lease);
            return true;
        });
        if (leases.isEmpty() && activeCalls == 0 && !scheduledHistoryInProgress) {
            stopWorker();
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (cleanupTimer!=null) cleanupTimer.shutdownNow();
        collector.shutdownNow();
        clearLeases();
        passwords.revokeAll();
        if (worker != null) {
            worker.close();
            if (!worker.isAlive()) worker = null;
        }
    }

    private void clearLeases() {
        leases.forEach((token, lease) -> {
            passwords.lock(lease.session, lease.window);
            discardObserver(lease);
            discardUpgradeUpload(token, lease);
        });
        leases.clear();
    }

    private void removeWindow(Session session, String window) {
        leases.entrySet().removeIf(entry -> {
            Lease lease = entry.getValue();
            if (!lease.matches(session, window)) return false;
            discardObserver(lease);
            discardUpgradeUpload(entry.getKey(), lease);
            return true;
        });
    }

    private void discardObserver(Lease lease) {
        if (worker != null && worker.isAlive() && lease.observerScope != null) {
            worker.discardSqlDebug(lease.observerScope);
        }
        lease.observerScope = null;
        lease.observing = false;
    }

    private void discardUpgradeUpload(String token, Lease lease) {
        if (lease.upgradeUploadRequested && worker != null && worker.isAlive()) worker.discardUpgradeUpload(token);
    }

    private void stopWorker() {
        if (worker != null) {
            worker.drain();
            if (!worker.isAlive()) worker = null;
        }
    }

    private boolean workerBusy() {
        try { return worker.activity().path("busy").asBoolean(true); }
        catch (IOException unavailable) { return true; }
    }

    @FunctionalInterface
    private interface WorkerCall {
        JsonNode invoke(MaintenanceProcess worker) throws IOException;
    }

    private static final class Lease {
        private final Session session;
        private final String window;
        private long lastUsed;
        private boolean observing;
        private boolean upgradeUploadRequested;
        private String observerScope;
        private long lastObserverContact;

        private Lease(Session session, String window, long lastUsed) {
            this.session = session;
            this.window = window;
            this.lastUsed = lastUsed;
        }

        private boolean matches(Session otherSession, String otherWindow) {
            return session.getToken().equals(otherSession.getToken()) && window.equals(otherWindow);
        }
    }
}
