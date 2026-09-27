package com.hrtoolkit.console.platform.capability;

public enum CapabilityKey {
    HOST_READ("host.read"),
    METRICS_READ("metrics.read"),
    LOGS_READ("logs.read"),
    LOGS_CLEANUP_APP("logs.cleanup.app"),
    LOGS_CLEANUP_TOMCAT("logs.cleanup.tomcat"),
    TOMCAT_CONTROL("tomcat.control"),
    REDIS_FLUSHDB("redis.flushdb"),
    DB_UPDATE("db.update"),
    DB_TERMINAL("db.terminal"),
    DB_BACKUP_MODE("db.backup.mode"),
    DB_BACKUP_SCHEDULE("db.backup.schedule"),
    DB_BACKUP_TABLE("db.backup.table"),
    DB_RESTORE_TABLE("db.restore.table"),
    PACKAGE_FRONTEND("package.frontend"),
    PACKAGE_WAR("package.war"),
    PACKAGE_INTERFACE("package.interface"),
    PACKAGE_INJECT("package.inject"),
    FILE_BROWSE("file.browse"),
    FILE_WRITE("file.write"),
    SHELL_OPEN("shell.open"),
    SETTINGS_WRITE("settings.write");

    private final String value;

    CapabilityKey(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
