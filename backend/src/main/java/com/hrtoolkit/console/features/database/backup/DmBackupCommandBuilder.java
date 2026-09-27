package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

public final class DmBackupCommandBuilder {
    public String schemaBackup(ToolkitConfig.Database database, String schema, String file, String directory,
                               String log, String fileVersion) {
        return prefix(database, "dexp") + " FILE=" + value(file) + " DIRECTORY=" + value(directory)
                + " LOG=" + value(log) + " SCHEMAS=" + value(schema) + optionalVersion(fileVersion);
    }

    public String tableBackup(ToolkitConfig.Database database, String table, String file, String directory,
                              String log, String fileVersion) {
        return prefix(database, "dexp") + " FILE=" + value(file) + " DIRECTORY=" + value(directory)
                + " LOG=" + value(log) + " TABLES=" + value(table) + optionalVersion(fileVersion);
    }

    public String tableRestore(ToolkitConfig.Database database, String table, String file, String directory,
                               String log) {
        return prefix(database, "dimp") + " FILE=" + value(file) + " DIRECTORY=" + value(directory)
                + " LOG=" + value(log) + " TABLES=" + value(table) + " TABLE_EXISTS_ACTION=REPLACE";
    }

    private static String prefix(ToolkitConfig.Database database, String tool) {
        String host = text(database.getHost());
        int port = database.getPort() > 0 ? database.getPort() : 5236;
        return tool + " USERID=" + value(text(database.getUsername()) + "/" + text(database.getPassword())
                + "@" + host + ":" + port);
    }

    private static String optionalVersion(String value) {
        return text(value).trim().isEmpty() ? "" : " FILE_VERSION=" + value(value.trim());
    }
    private static String value(String value) { return shell(text(value)); }
    static String shell(String value) { return "'" + value.replace("'", "'\"'\"'") + "'"; }
    private static String text(String value) { return value == null ? "" : value; }
}
