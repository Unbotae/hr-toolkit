package com.hrtoolkit.console.platform.config;

import java.util.LinkedHashMap;
import java.util.Map;

public class ToolkitConfig {
    private int version = 1;
    private String instanceId;
    private Login login = new Login();
    private String initializationState = "UNINITIALIZED";
    private int sessionIdleMinutes = 30;
    private Initialization initialization = new Initialization();
    private LogCleanup logCleanup = new LogCleanup();
    private DatabaseBackup databaseBackup = new DatabaseBackup();
    private Monitoring monitoring = new Monitoring();
    private Retention retention = new Retention();

    public static ToolkitConfig defaults() {
        ToolkitConfig config = new ToolkitConfig();
        config.setInstanceId(java.util.UUID.randomUUID().toString());
        return config;
    }

    public String getInstanceId() { return instanceId; }
    public void setInstanceId(String instanceId) { this.instanceId = instanceId; }
    public int getVersion() { return version; }
    public void setVersion(int version) { this.version = version; }
    public Login getLogin() { return login; }
    public void setLogin(Login login) { this.login = login == null ? new Login() : login; }
    public String getInitializationState() { return initializationState; }
    public void setInitializationState(String initializationState) { this.initializationState = initializationState; }
    public int getSessionIdleMinutes() { return sessionIdleMinutes; }
    public void setSessionIdleMinutes(int sessionIdleMinutes) { this.sessionIdleMinutes = sessionIdleMinutes; }
    public Initialization getInitialization() { return initialization; }
    public void setInitialization(Initialization initialization) {
        this.initialization = initialization == null ? new Initialization() : initialization;
    }
    public LogCleanup getLogCleanup() { return logCleanup; }
    public void setLogCleanup(LogCleanup logCleanup) {
        this.logCleanup = logCleanup == null ? new LogCleanup() : logCleanup;
    }
    public DatabaseBackup getDatabaseBackup() { return databaseBackup; }
    public void setDatabaseBackup(DatabaseBackup databaseBackup) {
        this.databaseBackup = databaseBackup == null ? new DatabaseBackup() : databaseBackup;
    }
    public Monitoring getMonitoring() { return monitoring; }
    public void setMonitoring(Monitoring monitoring) {
        this.monitoring = monitoring == null ? new Monitoring() : monitoring;
    }
    public Retention getRetention() { return retention; }
    public void setRetention(Retention retention) {
        this.retention = retention == null ? new Retention() : retention;
    }

    public static class Login {
        private String username = "admin";
        private String password = "admin";

        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
    }

    public static class Initialization {
        private String applicationName;
        private String middlewareType;
        private String databaseType;
        private boolean redisEnabled;
        private boolean interfaceEnabled;
        private String applicationConfigPath;
        private String applicationConfigFingerprint;
        private Database database = new Database();
        private Redis redis = new Redis();
        private String logDirectory;
        private String logSourcePath;
        private Paths paths = new Paths();
        private Security security = new Security();
        private InterfacePackage interfacePackage = new InterfacePackage();
        private boolean databaseVerified;
        private boolean redisVerified;
        private String verifiedAt;
        private boolean bindingVerified;
        private boolean revalidationPending;
        private Map<String, ModuleState> modules = new LinkedHashMap<String, ModuleState>();

        public String getApplicationName() { return applicationName; }
        public void setApplicationName(String applicationName) { this.applicationName = applicationName; }
        public String getMiddlewareType() { return middlewareType; }
        public void setMiddlewareType(String middlewareType) { this.middlewareType = middlewareType; }
        public String getDatabaseType() { return databaseType; }
        public void setDatabaseType(String databaseType) { this.databaseType = databaseType; }
        public boolean isRedisEnabled() { return redisEnabled; }
        public void setRedisEnabled(boolean redisEnabled) { this.redisEnabled = redisEnabled; }
        public boolean isInterfaceEnabled() { return interfaceEnabled; }
        public void setInterfaceEnabled(boolean interfaceEnabled) { this.interfaceEnabled = interfaceEnabled; }
        public String getApplicationConfigPath() { return applicationConfigPath; }
        public void setApplicationConfigPath(String applicationConfigPath) { this.applicationConfigPath = applicationConfigPath; }
        public String getApplicationConfigFingerprint() { return applicationConfigFingerprint; }
        public void setApplicationConfigFingerprint(String applicationConfigFingerprint) { this.applicationConfigFingerprint = applicationConfigFingerprint; }
        public Database getDatabase() { return database; }
        public void setDatabase(Database database) { this.database = database == null ? new Database() : database; }
        public Redis getRedis() { return redis; }
        public void setRedis(Redis redis) { this.redis = redis == null ? new Redis() : redis; }
        public String getLogDirectory() { return logDirectory; }
        public void setLogDirectory(String logDirectory) { this.logDirectory = logDirectory; }
        public String getLogSourcePath() { return logSourcePath; }
        public void setLogSourcePath(String logSourcePath) { this.logSourcePath = logSourcePath; }
        public Paths getPaths() { return paths; }
        public void setPaths(Paths paths) { this.paths = paths == null ? new Paths() : paths; }
        public Security getSecurity() { return security; }
        public void setSecurity(Security security) { this.security = security == null ? new Security() : security; }
        public InterfacePackage getInterfacePackage() { return interfacePackage; }
        public void setInterfacePackage(InterfacePackage interfacePackage) {
            this.interfacePackage = interfacePackage == null ? new InterfacePackage() : interfacePackage;
        }
        public boolean isDatabaseVerified() { return databaseVerified; }
        public void setDatabaseVerified(boolean databaseVerified) { this.databaseVerified = databaseVerified; }
        public boolean isRedisVerified() { return redisVerified; }
        public void setRedisVerified(boolean redisVerified) { this.redisVerified = redisVerified; }
        public String getVerifiedAt() { return verifiedAt; }
        public void setVerifiedAt(String verifiedAt) { this.verifiedAt = verifiedAt; }
        public boolean isBindingVerified() { return bindingVerified; }
        public void setBindingVerified(boolean bindingVerified) { this.bindingVerified = bindingVerified; }
        public boolean isRevalidationPending() { return revalidationPending; }
        public void setRevalidationPending(boolean value) { this.revalidationPending = value; }
        public Map<String, ModuleState> getModules() { return modules; }
        public void setModules(Map<String, ModuleState> modules) {
            this.modules = modules == null ? new LinkedHashMap<String, ModuleState>() : modules;
        }
    }

    public static class ModuleState {
        private String status = "UNVERIFIED";
        private String message;
        private String detail;
        private String verifiedAt;

        public ModuleState() { }
        public ModuleState(String status, String message, String detail, String verifiedAt) {
            this.status = status;
            this.message = message;
            this.detail = detail;
            this.verifiedAt = verifiedAt;
        }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
        public String getDetail() { return detail; }
        public void setDetail(String detail) { this.detail = detail; }
        public String getVerifiedAt() { return verifiedAt; }
        public void setVerifiedAt(String verifiedAt) { this.verifiedAt = verifiedAt; }
    }

    public static class Database {
        private String id;
        private String type;
        private String host;
        private int port;
        private String database;
        private String username;
        private String password;
        private String url;
        private String sourcePath;

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public String getHost() { return host; }
        public void setHost(String host) { this.host = host; }
        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }
        public String getDatabase() { return database; }
        public void setDatabase(String database) { this.database = database; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getSourcePath() { return sourcePath; }
        public void setSourcePath(String sourcePath) { this.sourcePath = sourcePath; }
    }

    public static class Redis {
        private String host;
        private int port = 6379;
        private int database;
        private String password;
        private String sourcePath;

        public String getHost() { return host; }
        public void setHost(String host) { this.host = host; }
        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }
        public int getDatabase() { return database; }
        public void setDatabase(int database) { this.database = database; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String getSourcePath() { return sourcePath; }
        public void setSourcePath(String sourcePath) { this.sourcePath = sourcePath; }
    }

    public static class Paths {
        private String tomcatHome;
        private int tomcatStartupTimeoutSeconds = 900;
        private String frontendDirectory;
        private String uploadDirectory;
        private String backupDirectory;
        private String packageDirectory;
        private String injectionDirectory;
        private String nginxReferencePath;
        private boolean workDirectoriesVerified;
        private boolean tomcatVerified;

        public String getTomcatHome() { return tomcatHome; }
        public void setTomcatHome(String tomcatHome) { this.tomcatHome = tomcatHome; }
        public int getTomcatStartupTimeoutSeconds() { return tomcatStartupTimeoutSeconds; }
        public void setTomcatStartupTimeoutSeconds(int value) { this.tomcatStartupTimeoutSeconds = value; }
        public String getFrontendDirectory() { return frontendDirectory; }
        public void setFrontendDirectory(String frontendDirectory) { this.frontendDirectory = frontendDirectory; }
        public String getUploadDirectory() { return uploadDirectory; }
        public void setUploadDirectory(String uploadDirectory) { this.uploadDirectory = uploadDirectory; }
        public String getBackupDirectory() { return backupDirectory; }
        public void setBackupDirectory(String backupDirectory) { this.backupDirectory = backupDirectory; }
        public String getPackageDirectory() { return packageDirectory; }
        public void setPackageDirectory(String packageDirectory) { this.packageDirectory = packageDirectory; }
        public String getInjectionDirectory() { return injectionDirectory; }
        public void setInjectionDirectory(String injectionDirectory) { this.injectionDirectory = injectionDirectory; }
        public String getNginxReferencePath() { return nginxReferencePath; }
        public void setNginxReferencePath(String nginxReferencePath) { this.nginxReferencePath = nginxReferencePath; }
        public boolean isWorkDirectoriesVerified() { return workDirectoriesVerified; }
        public void setWorkDirectoriesVerified(boolean workDirectoriesVerified) { this.workDirectoriesVerified = workDirectoriesVerified; }
        public boolean isTomcatVerified() { return tomcatVerified; }
        public void setTomcatVerified(boolean tomcatVerified) { this.tomcatVerified = tomcatVerified; }
    }

    public static class Security {
        private String secondaryPasswordSalt;
        private String secondaryPasswordHash;
        private int iterations;
        private String securityQuestion;
        private String securityAnswerSalt;
        private String securityAnswerHash;

        public String getSecondaryPasswordSalt() { return secondaryPasswordSalt; }
        public void setSecondaryPasswordSalt(String value) { this.secondaryPasswordSalt = value; }
        public String getSecondaryPasswordHash() { return secondaryPasswordHash; }
        public void setSecondaryPasswordHash(String value) { this.secondaryPasswordHash = value; }
        public int getIterations() { return iterations; }
        public void setIterations(int iterations) { this.iterations = iterations; }
        public String getSecurityQuestion() { return securityQuestion; }
        public void setSecurityQuestion(String value) { this.securityQuestion = value; }
        public String getSecurityAnswerSalt() { return securityAnswerSalt; }
        public void setSecurityAnswerSalt(String value) { this.securityAnswerSalt = value; }
        public String getSecurityAnswerHash() { return securityAnswerHash; }
        public void setSecurityAnswerHash(String value) { this.securityAnswerHash = value; }
    }

    public static class InterfacePackage {
        private String jarPath;
        private String configPath;
        private String startCommand;
        private Integer port;
        private String healthUrl;
        private int startupTimeoutSeconds = 600;
        private boolean verified;

        public String getJarPath() { return jarPath; }
        public void setJarPath(String jarPath) { this.jarPath = jarPath; }
        public String getConfigPath() { return configPath; }
        public void setConfigPath(String configPath) { this.configPath = configPath; }
        public String getStartCommand() { return startCommand; }
        public void setStartCommand(String startCommand) { this.startCommand = startCommand; }
        public Integer getPort() { return port; }
        public void setPort(Integer port) { this.port = port; }
        public String getHealthUrl() { return healthUrl; }
        public void setHealthUrl(String healthUrl) { this.healthUrl = healthUrl; }
        public int getStartupTimeoutSeconds() { return startupTimeoutSeconds; }
        public void setStartupTimeoutSeconds(int value) { this.startupTimeoutSeconds = value; }
        public boolean isVerified() { return verified; }
        public void setVerified(boolean verified) { this.verified = verified; }
    }

    public static class LogCleanup {
        private CleanupRule application = new CleanupRule();
        private CleanupRule tomcat = new CleanupRule();

        public CleanupRule getApplication() { return application; }
        public void setApplication(CleanupRule application) {
            this.application = application == null ? new CleanupRule() : application;
        }
        public CleanupRule getTomcat() { return tomcat; }
        public void setTomcat(CleanupRule tomcat) {
            this.tomcat = tomcat == null ? new CleanupRule() : tomcat;
        }
    }

    public static class CleanupRule {
        private boolean enabled;
        private int retentionDays = 60;
        private String dailyTime = "00:00";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getRetentionDays() { return retentionDays; }
        public void setRetentionDays(int retentionDays) { this.retentionDays = retentionDays; }
        public String getDailyTime() { return dailyTime; }
        public void setDailyTime(String dailyTime) { this.dailyTime = dailyTime; }
    }

    public static class DatabaseBackup {
        private boolean verified;
        private String host;
        private int sshPort = 22;
        private String username;
        private String privateKeyPath;
        private String sshHostFingerprint;
        private String sshHostKeyType;
        private String installationDirectory;
        private String dexpPath;
        private String dimpPath;
        private String remoteDirectory;
        private String localDirectory;
        private String verifiedAt;
        private BackupSchedule schedule = new BackupSchedule();
        private BackupScheduleBinding scheduleBinding;

        public boolean isVerified() { return verified; }
        public void setVerified(boolean verified) { this.verified = verified; }
        public String getHost() { return host; }
        public void setHost(String host) { this.host = host; }
        public int getSshPort() { return sshPort; }
        public void setSshPort(int sshPort) { this.sshPort = sshPort; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPrivateKeyPath() { return privateKeyPath; }
        public void setPrivateKeyPath(String privateKeyPath) { this.privateKeyPath = privateKeyPath; }
        public String getSshHostFingerprint() { return sshHostFingerprint; }
        public void setSshHostFingerprint(String fingerprint) { this.sshHostFingerprint = fingerprint; }
        public String getSshHostKeyType() { return sshHostKeyType; }
        public void setSshHostKeyType(String type) { this.sshHostKeyType = type; }
        public String getInstallationDirectory() { return installationDirectory; }
        public void setInstallationDirectory(String installationDirectory) { this.installationDirectory = installationDirectory; }
        public String getDexpPath() { return dexpPath; }
        public void setDexpPath(String dexpPath) { this.dexpPath = dexpPath; }
        public String getDimpPath() { return dimpPath; }
        public void setDimpPath(String dimpPath) { this.dimpPath = dimpPath; }
        public String getRemoteDirectory() { return remoteDirectory; }
        public void setRemoteDirectory(String remoteDirectory) { this.remoteDirectory = remoteDirectory; }
        public String getLocalDirectory() { return localDirectory; }
        public void setLocalDirectory(String localDirectory) { this.localDirectory = localDirectory; }
        public String getVerifiedAt() { return verifiedAt; }
        public void setVerifiedAt(String verifiedAt) { this.verifiedAt = verifiedAt; }
        public BackupSchedule getSchedule() { return schedule; }
        public BackupScheduleBinding getScheduleBinding() { return scheduleBinding; }
        public void setScheduleBinding(BackupScheduleBinding scheduleBinding) { this.scheduleBinding = scheduleBinding; }
        public void setSchedule(BackupSchedule schedule) {
            this.schedule = schedule == null ? new BackupSchedule() : schedule;
        }
    }

    public static class BackupScheduleBinding {
        public String host, database, username;
        public int port;
        public boolean stopped;
    }

    public static class BackupSchedule {
        private boolean enabled;
        private String cycle = "DAILY";
        private int weekday = 1;
        private int hour;
        private int retentionCopies = 7;
        private int retentionDays = 30;
        private String fileVersion;
        private String nextRunAt;
        private String lastRunAt;
        private String retryAt;
        private int failedAttempts;
        private String timezone;
        private String locale;
        private String publicationId;
        private String supersededPublicationId;
        public String getSupersededPublicationId() { return supersededPublicationId; }
        public void setSupersededPublicationId(String value) { supersededPublicationId = value; }
        private String schedulerNodeConfig;
        public String getSchedulerNodeConfig() { return schedulerNodeConfig; }
        public void setSchedulerNodeConfig(String value) { schedulerNodeConfig = value; }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getCycle() { return cycle; }
        public void setCycle(String cycle) { this.cycle = cycle; }
        public int getWeekday() { return weekday; }
        public void setWeekday(int weekday) { this.weekday = weekday; }
        public int getHour() { return hour; }
        public void setHour(int hour) { this.hour = hour; }
        public int getRetentionCopies() { return retentionCopies; }
        public void setRetentionCopies(int retentionCopies) { this.retentionCopies = retentionCopies; }
        public int getRetentionDays() { return retentionDays; }
        public void setRetentionDays(int retentionDays) { this.retentionDays = retentionDays; }
        public String getFileVersion() { return fileVersion; }
        public void setFileVersion(String fileVersion) { this.fileVersion = fileVersion; }
        public String getNextRunAt() { return nextRunAt; }
        public void setNextRunAt(String nextRunAt) { this.nextRunAt = nextRunAt; }
        public String getLastRunAt() { return lastRunAt; }
        public void setLastRunAt(String lastRunAt) { this.lastRunAt = lastRunAt; }
        public String getRetryAt() { return retryAt; }
        public void setRetryAt(String retryAt) { this.retryAt = retryAt; }
        public int getFailedAttempts() { return failedAttempts; }
        public void setFailedAttempts(int failedAttempts) { this.failedAttempts = failedAttempts; }
        public String getTimezone() { return timezone; }
        public void setTimezone(String timezone) { this.timezone = timezone; }
        public String getLocale() { return locale; }
        public void setLocale(String locale) { this.locale = locale; }
        public String getPublicationId() { return publicationId; }
        public void setPublicationId(String publicationId) { this.publicationId = publicationId; }
    }

    public static class Monitoring {
        private double cpuReminder = 80.0d;
        private double cpuWarning = 95.0d;
        private double memoryReminder = 80.0d;
        private double memoryWarning = 95.0d;
        private double diskReminder = 80.0d;
        private double diskWarning = 90.0d;

        public double getCpuReminder() { return cpuReminder; }
        public void setCpuReminder(double value) { this.cpuReminder = value; }
        public double getCpuWarning() { return cpuWarning; }
        public void setCpuWarning(double value) { this.cpuWarning = value; }
        public double getMemoryReminder() { return memoryReminder; }
        public void setMemoryReminder(double value) { this.memoryReminder = value; }
        public double getMemoryWarning() { return memoryWarning; }
        public void setMemoryWarning(double value) { this.memoryWarning = value; }
        public double getDiskReminder() { return diskReminder; }
        public void setDiskReminder(double value) { this.diskReminder = value; }
        public double getDiskWarning() { return diskWarning; }
        public void setDiskWarning(double value) { this.diskWarning = value; }
    }

    public static class Retention {
        private int executionRecordDays = 180;
        private int notificationDays = 180;

        public int getExecutionRecordDays() { return executionRecordDays; }
        public void setExecutionRecordDays(int value) { this.executionRecordDays = value; }
        public int getNotificationDays() { return notificationDays; }
        public void setNotificationDays(int value) { this.notificationDays = value; }
    }
}
