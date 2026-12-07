package com.hrtoolkit.console.features.packages;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

public final class PackageUpgradeView {
    private final Map<String, PackageState> packages;
    private final Job activeJob;
    private final Upload activeUpload;
    private final List<Record> records;
    private final InterfaceSettings interfaceSettings;
    private final String polledAt;
    public PackageUpgradeView(Map<String,PackageState> packages,Job activeJob,List<Record> records,InterfaceSettings interfaceSettings,String polledAt){
        this(packages, activeJob, records, interfaceSettings, polledAt, null);
    }
    public PackageUpgradeView(Map<String,PackageState> packages,Job activeJob,List<Record> records,InterfaceSettings interfaceSettings,String polledAt,Upload activeUpload){
        this.packages=packages;this.activeJob=activeJob;this.records=records;this.interfaceSettings=interfaceSettings;
        this.polledAt=polledAt;this.activeUpload=activeUpload;
    }
    public Upload getActiveUpload() { return activeUpload; }
    public Map<String,PackageState> getPackages(){return packages;} public Job getActiveJob(){return activeJob;} public List<Record> getRecords(){return records;} public InterfaceSettings getInterfaceSettings(){return interfaceSettings;} public String getPolledAt(){return polledAt;}
    public static final class InterfaceSettings{
        private final boolean enabled,verified;private final String jarPath,configPath,startCommand,healthUrl;private final Integer port;
        private final int startupTimeoutSeconds;
        public InterfaceSettings(boolean enabled,boolean verified,String jarPath,String configPath,String startCommand,Integer port,String healthUrl,int startupTimeoutSeconds){this.enabled=enabled;this.verified=verified;this.jarPath=jarPath;this.configPath=configPath;this.startCommand=startCommand;this.port=port;this.healthUrl=healthUrl;this.startupTimeoutSeconds=startupTimeoutSeconds;}
        public int getStartupTimeoutSeconds(){return startupTimeoutSeconds;}
        public boolean isEnabled(){return enabled;}public boolean isVerified(){return verified;}public String getJarPath(){return jarPath;}public String getConfigPath(){return configPath;}public String getStartCommand(){return startCommand;}public Integer getPort(){return port;}public String getHealthUrl(){return healthUrl;}
    }
    public static final class PackageState{
        private final String kind,label,currentPath,currentVersion,versionSource,uploadedName,uploadedVersion,uploadedAt,error,uploadedRevision;
        private final boolean available,uploadedValid;
        public PackageState(String kind,String label,boolean available,String currentPath,String currentVersion,String versionSource,
                            String uploadedName,String uploadedVersion,String uploadedAt,boolean uploadedValid,String error,String uploadedRevision){this.kind=kind;this.label=label;this.available=available;this.currentPath=currentPath;this.currentVersion=currentVersion;this.versionSource=versionSource;this.uploadedName=uploadedName;this.uploadedVersion=uploadedVersion;this.uploadedAt=uploadedAt;this.uploadedValid=uploadedValid;this.error=error;this.uploadedRevision=uploadedRevision;}
        public String getUploadedRevision() { return uploadedRevision; }
        public String getKind(){return kind;}public String getLabel(){return label;}public boolean isAvailable(){return available;}public String getCurrentPath(){return currentPath;}public String getCurrentVersion(){return currentVersion;}public String getVersionSource(){return versionSource;}public String getUploadedName(){return uploadedName;}public String getUploadedVersion(){return uploadedVersion;}public String getUploadedAt(){return uploadedAt;}public boolean isUploadedValid(){return uploadedValid;}public String getError(){return error;}
    }
    public static final class Job{
        private final String id,kind,operation,status,message,log,startedAt,finishedAt;private final List<Stage> stages;
        public Job(String id,String kind,String operation,String status,String message,String log,String startedAt,String finishedAt,List<Stage> stages){this.id=id;this.kind=kind;this.operation=operation;this.status=status;this.message=message;this.log=log;this.startedAt=startedAt;this.finishedAt=finishedAt;this.stages=stages;}
        public String getId(){return id;}public String getKind(){return kind;}public String getOperation(){return operation;}public String getStatus(){return status;}public String getMessage(){return message;}public String getLog(){return log;}public String getStartedAt(){return startedAt;}public String getFinishedAt(){return finishedAt;}public List<Stage> getStages(){return stages;}
    }
    public static final class Stage {
        private final String key, label, status, message, updatedAt;

        @JsonCreator
        public Stage(@JsonProperty("key") String key, @JsonProperty("label") String label,
                     @JsonProperty("status") String status, @JsonProperty("message") String message,
                     @JsonProperty("updatedAt") String updatedAt) {
            this.key = key;
            this.label = label;
            this.status = status;
            this.message = message;
            this.updatedAt = updatedAt;
        }

        public String getKey() { return key; }
        public String getLabel() { return label; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public String getUpdatedAt() { return updatedAt; }
    }

        public static final class Record {
        private final String id, kind, operation, status, version, packagePath, logPath, startedAt, finishedAt, message;
        private final long sizeBytes;
        private final String packageName, sha256, baselineRecordId, targetPath, warning, recoveryOf, applicationName, batchId;
        private final boolean warReplaced;
        private boolean downloadable;
        void setDownloadable(boolean value) { downloadable = value; }
        public boolean isDownloadable() { return downloadable; }

        public Record(String id, String kind, String operation, String status, String version, String packagePath,
                      String logPath, long sizeBytes, String startedAt, String finishedAt, String message) {
            this(id, kind, operation, status, version, packagePath, logPath, sizeBytes, startedAt, finishedAt, message,
                    null, null, null, null, false, null, null, null, null);
        }

        Record(String id, String kind, String operation, String status, String version, String packagePath,
               String logPath, long sizeBytes, String startedAt, String finishedAt, String message, String packageName,
               String sha256, String baselineRecordId, String targetPath, boolean warReplaced, String warning, String recoveryOf, String applicationName, String batchId) {
            this.id = id; this.kind = kind; this.operation = operation; this.status = status; this.version = version;
            this.packagePath = packagePath; this.logPath = logPath; this.sizeBytes = sizeBytes; this.startedAt = startedAt;
            this.finishedAt = finishedAt; this.message = message; this.packageName = packageName; this.sha256 = sha256;
            this.baselineRecordId = baselineRecordId; this.targetPath = targetPath; this.warReplaced = warReplaced;
            this.warning = warning; this.recoveryOf = recoveryOf; this.applicationName=applicationName; this.batchId=batchId;
        }

        public String getId() { return id; }
        public String getKind() { return kind; }
        public String getOperation() { return operation; }
        public String getStatus() { return status; }
        public String getVersion() { return version; }
        public String getPackagePath() { return packagePath; }
        public String getLogPath() { return logPath; }
        public long getSizeBytes() { return sizeBytes; }
        public String getStartedAt() { return startedAt; }
        public String getFinishedAt() { return finishedAt; }
        public String getMessage() { return message; }
        public String getPackageName() { return packageName; }
        public String getSha256() { return sha256; }
        public String getBaselineRecordId() { return baselineRecordId; }
        public String getTargetPath() { return targetPath; }
        public boolean isWarReplaced() { return warReplaced; }
        public String getWarning() { return warning; }
        public String getRecoveryOf() { return recoveryOf; }
        public String getBatchId() { return batchId; }
        public String getApplicationName() { return applicationName; }
    }
    public static final class Upload {
        private final String id, state, message, kind, name;
        private final long uploadedBytes, totalBytes;
        public Upload(String id, String state, String message, long uploadedBytes, long totalBytes) {
            this(id, state, message, uploadedBytes, totalBytes, null, null);
        }
        public Upload(String id, String state, String message, long uploadedBytes, long totalBytes, String kind, String name) {
            this.id=id;this.state=state;this.message=message;this.uploadedBytes=uploadedBytes;
            this.totalBytes=totalBytes;this.kind=kind;this.name=name;
        }
        public String getId(){return id;} public String getState(){return state;}
        public String getMessage(){return message;} public long getUploadedBytes(){return uploadedBytes;}
        public long getTotalBytes(){return totalBytes;} public String getKind(){return kind;}
        public String getName(){return name;}
    }
}
