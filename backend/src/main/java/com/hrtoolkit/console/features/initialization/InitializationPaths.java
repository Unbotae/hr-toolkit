package com.hrtoolkit.console.features.initialization;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.nio.file.Path;

@JsonIgnoreProperties(ignoreUnknown = true)
public final class InitializationPaths {
    private String applicationLogDirectory;
    private String tomcatHome;
    private Integer tomcatStartupTimeoutSeconds;
    private String frontendDirectory;
    private String uploadDirectory;
    private String backupDirectory;
    private String packageDirectory;
    private String injectionDirectory;
    private String nginxReferencePath;

    public static InitializationPaths defaults(Path workDirectory) {
        Path work = workDirectory.toAbsolutePath().normalize();
        InitializationPaths paths = new InitializationPaths();
        paths.uploadDirectory = work.resolve("uploads").toString();
        paths.backupDirectory = work.resolve("backups").toString();
        paths.packageDirectory = work.resolve("packages").toString();
        paths.injectionDirectory = work.resolve("packages").resolve("war-injected").toString();
        return paths;
    }

    public String getApplicationLogDirectory() { return applicationLogDirectory; }
    public void setApplicationLogDirectory(String applicationLogDirectory) { this.applicationLogDirectory = applicationLogDirectory; }
    public String getTomcatHome() { return tomcatHome; }
    public void setTomcatHome(String tomcatHome) { this.tomcatHome = tomcatHome; }
    public Integer getTomcatStartupTimeoutSeconds() { return tomcatStartupTimeoutSeconds; }
    public void setTomcatStartupTimeoutSeconds(Integer value) { this.tomcatStartupTimeoutSeconds = value; }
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
}
