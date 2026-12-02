package com.hrtoolkit.console.features.initialization;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

@JsonIgnoreProperties(ignoreUnknown = true)
public final class InitializationModuleRequest {
    private InitializationPaths paths;
    private String middlewareType;
    private InterfaceInput interfacePackage;
    private BackupInput backup;

    public InitializationPaths getPaths() { return paths; }
    public void setPaths(InitializationPaths paths) { this.paths = paths; }
    public String getMiddlewareType() { return middlewareType; }
    public void setMiddlewareType(String middlewareType) { this.middlewareType = middlewareType; }
    public InterfaceInput getInterfacePackage() { return interfacePackage; }
    public void setInterfacePackage(InterfaceInput interfacePackage) { this.interfacePackage = interfacePackage; }
    public BackupInput getBackup() { return backup; }
    public void setBackup(BackupInput backup) { this.backup = backup; }

    public static class InterfaceInput extends ToolkitConfig.InterfacePackage {
        private boolean enabled;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }
    public static class BackupInput {
        private String host, username, password, installationDirectory, dexpPath, dimpPath, remoteDirectory, localDirectory;
        private String sshHostFingerprint, sshHostKeyType;
        public String getSshHostFingerprint() { return sshHostFingerprint; }
        public void setSshHostFingerprint(String value) { sshHostFingerprint=value; }
        public String getSshHostKeyType() { return sshHostKeyType; }
        public void setSshHostKeyType(String value) { sshHostKeyType=value; }
        private int sshPort = 22;
        public String getHost() { return host; } public void setHost(String v) { host = v; }
        public String getUsername() { return username; } public void setUsername(String v) { username = v; }
        public String getPassword() { return password; } public void setPassword(String v) { password = v; }
        public String getInstallationDirectory() { return installationDirectory; } public void setInstallationDirectory(String v) { installationDirectory = v; }
        public String getDexpPath() { return dexpPath; } public void setDexpPath(String v) { dexpPath = v; }
        public String getDimpPath() { return dimpPath; } public void setDimpPath(String v) { dimpPath = v; }
        public String getRemoteDirectory() { return remoteDirectory; } public void setRemoteDirectory(String v) { remoteDirectory = v; }
        public String getLocalDirectory() { return localDirectory; } public void setLocalDirectory(String v) { localDirectory = v; }
        public int getSshPort() { return sshPort; } public void setSshPort(int v) { sshPort = v; }
    }
}
