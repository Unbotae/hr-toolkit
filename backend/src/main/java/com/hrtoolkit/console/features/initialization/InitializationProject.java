package com.hrtoolkit.console.features.initialization;

public final class InitializationProject {
    private String applicationName;
    private String middlewareType;
    private String databaseType;
    private boolean redisEnabled;
    private boolean interfaceEnabled;

    public InitializationProject() { }

    public InitializationProject(String applicationName, String middlewareType, String databaseType,
                                 boolean redisEnabled, boolean interfaceEnabled) {
        this.applicationName = applicationName;
        this.middlewareType = middlewareType;
        this.databaseType = databaseType;
        this.redisEnabled = redisEnabled;
        this.interfaceEnabled = interfaceEnabled;
    }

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
}
