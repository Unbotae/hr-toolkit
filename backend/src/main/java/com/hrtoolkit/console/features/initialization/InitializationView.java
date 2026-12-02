package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

public final class InitializationView {
    private final String state;
    private final InitializationProject project;
    private final ApplicationConfigView applicationConfig;
    private final PathsView paths;
    private final boolean bindingVerified;
    private final java.util.List<InitializationModuleView> modules;
    private final InterfacePackageView interfacePackage;
    private final BackupView backup;

    public InitializationView(String state, InitializationProject project,
                              ApplicationConfigView applicationConfig, PathsView paths) {
        this(state, project, applicationConfig, paths, false, java.util.Collections.<InitializationModuleView>emptyList());
    }

    public InitializationView(String state, InitializationProject project,
                              ApplicationConfigView applicationConfig, PathsView paths,
                              boolean bindingVerified, java.util.List<InitializationModuleView> modules) {
        this(state, project, applicationConfig, paths, bindingVerified, modules, null, null);
    }

    public InitializationView(String state, InitializationProject project,
                              ApplicationConfigView applicationConfig, PathsView paths,
                              boolean bindingVerified, java.util.List<InitializationModuleView> modules,
                              InterfacePackageView interfacePackage, BackupView backup) {
        this.state = state;
        this.project = project;
        this.applicationConfig = applicationConfig;
        this.paths = paths;
        this.bindingVerified = bindingVerified;
        this.modules = modules == null ? java.util.Collections.<InitializationModuleView>emptyList()
                : java.util.Collections.unmodifiableList(modules);
        this.interfacePackage = interfacePackage;
        this.backup = backup;
    }

    public String getState() { return state; }
    public InitializationProject getProject() { return project; }
    public ApplicationConfigView getApplicationConfig() { return applicationConfig; }
    public PathsView getPaths() { return paths; }
    public boolean isBindingVerified() { return bindingVerified; }
    public java.util.List<InitializationModuleView> getModules() { return modules; }
    public InterfacePackageView getInterfacePackage() { return interfacePackage; }
    public BackupView getBackup() { return backup; }

    public static final class InterfacePackageView {
        private final String jarPath, configPath, startCommand, healthUrl;
        private final Integer port;
        private final int startupTimeoutSeconds;

        public InterfacePackageView(ToolkitConfig.InterfacePackage value) {
            this.jarPath = value.getJarPath();
            this.configPath = value.getConfigPath();
            this.startCommand = value.getStartCommand();
            this.port = value.getPort();
            this.healthUrl = value.getHealthUrl();
            this.startupTimeoutSeconds = value.getStartupTimeoutSeconds();
        }

        public String getJarPath() { return jarPath; }
        public String getConfigPath() { return configPath; }
        public String getStartCommand() { return startCommand; }
        public Integer getPort() { return port; }
        public String getHealthUrl() { return healthUrl; }
        public int getStartupTimeoutSeconds() { return startupTimeoutSeconds; }
    }

    public static final class BackupView {
        private final String host, username, installationDirectory, dexpPath, dimpPath, remoteDirectory, localDirectory;
        private final int sshPort;
        private final String sshHostFingerprint, sshHostKeyType;
        public String getSshHostFingerprint() { return sshHostFingerprint; }
        public String getSshHostKeyType() { return sshHostKeyType; }

        public BackupView(ToolkitConfig.DatabaseBackup value) {
            this.host = value.getHost();
            this.sshHostFingerprint=value.getSshHostFingerprint();
            this.sshHostKeyType=value.getSshHostKeyType();
            this.sshPort = value.getSshPort();
            this.username = value.getUsername();
            this.installationDirectory = value.getInstallationDirectory();
            this.dexpPath = value.getDexpPath();
            this.dimpPath = value.getDimpPath();
            this.remoteDirectory = value.getRemoteDirectory();
            this.localDirectory = value.getLocalDirectory();
        }

        public String getHost() { return host; }
        public int getSshPort() { return sshPort; }
        public String getUsername() { return username; }
        public String getInstallationDirectory() { return installationDirectory; }
        public String getDexpPath() { return dexpPath; }
        public String getDimpPath() { return dimpPath; }
        public String getRemoteDirectory() { return remoteDirectory; }
        public String getLocalDirectory() { return localDirectory; }
    }

    public static final class ApplicationConfigView {
        private final String path;
        private final String fingerprint;
        private final String selectedDatabaseId;
        private final String databaseType;
        private final String databaseHost;
        private final int databasePort;
        private final String databaseName;
        private final String databaseUsername;
        private final String databasePassword;
        private final String redisHost;
        private final int redisPort;
        private final int redisDatabase;
        private final boolean redisPasswordConfigured;
        private final String logDirectory;

        public ApplicationConfigView(String path, String fingerprint, String selectedDatabaseId,
                                     String databaseType, String databaseHost, int databasePort,
                                     String databaseName, String databaseUsername,
                                     String redisHost, int redisPort, int redisDatabase,
                                     boolean redisPasswordConfigured, String logDirectory) {
            this.path = path;
            this.fingerprint = fingerprint;
            this.selectedDatabaseId = selectedDatabaseId;
            this.databaseType = databaseType;
            this.databaseHost = databaseHost;
            this.databasePort = databasePort;
            this.databaseName = databaseName;
            this.databaseUsername = databaseUsername;
            this.databasePassword = null;
            this.redisHost = redisHost;
            this.redisPort = redisPort;
            this.redisDatabase = redisDatabase;
            this.redisPasswordConfigured = redisPasswordConfigured;
            this.logDirectory = logDirectory;
        }

        public String getPath() { return path; }
        public String getFingerprint() { return fingerprint; }
        public String getSelectedDatabaseId() { return selectedDatabaseId; }
        public String getDatabaseType() { return databaseType; }
        public String getDatabaseHost() { return databaseHost; }
        public int getDatabasePort() { return databasePort; }
        public String getDatabaseName() { return databaseName; }
        public String getDatabaseUsername() { return databaseUsername; }
        public String getDatabasePassword() { return databasePassword; }
        public String getRedisHost() { return redisHost; }
        public int getRedisPort() { return redisPort; }
        public int getRedisDatabase() { return redisDatabase; }
        public boolean isRedisPasswordConfigured() { return redisPasswordConfigured; }
        public String getLogDirectory() { return logDirectory; }
    }

    public static final class PathsView {
        private final InitializationPaths values;
        private final boolean workDirectoriesVerified;
        private final boolean tomcatVerified;

        public PathsView(InitializationPaths values, boolean workDirectoriesVerified, boolean tomcatVerified) {
            this.values = values;
            this.workDirectoriesVerified = workDirectoriesVerified;
            this.tomcatVerified = tomcatVerified;
        }

        public String getTomcatHome() { return values.getTomcatHome(); }
        public Integer getTomcatStartupTimeoutSeconds() { return values.getTomcatStartupTimeoutSeconds(); }
        public String getFrontendDirectory() { return values.getFrontendDirectory(); }
        public String getUploadDirectory() { return values.getUploadDirectory(); }
        public String getBackupDirectory() { return values.getBackupDirectory(); }
        public String getPackageDirectory() { return values.getPackageDirectory(); }
        public String getInjectionDirectory() { return values.getInjectionDirectory(); }
        public String getNginxReferencePath() { return values.getNginxReferencePath(); }
        public boolean isWorkDirectoriesVerified() { return workDirectoriesVerified; }
        public boolean isTomcatVerified() { return tomcatVerified; }
    }
}
