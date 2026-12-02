package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class DmBackupCommandBuilder {
    public String schemaBackup(ToolkitConfig.Database database, String schema, String file, String directory,
                               String log, String fileVersion) {
        return renderExport(exportArguments("dexp", database, schema, file, directory, log, fileVersion, false), false);
    }

    public String tableBackup(ToolkitConfig.Database database, String table, String file, String directory,
                              String log, String fileVersion) {
        return renderExport(exportArguments("dexp", database, table, file, directory, log, fileVersion, true), false);
    }

    public String tableRestore(ToolkitConfig.Database database, String table, String file, String directory,
                               String log) {
        return prefix(database, "dimp") + restoreOptions(table,file,directory,log);
    }

    static String restoreOptions(String table,String file,String directory,String log) {
        return " FILE=" + value(file) + " DIRECTORY=" + value(directory)
                + " LOG=" + value(log) + " TABLES=" + value(table) + " TABLE_EXISTS_ACTION=REPLACE";
    }

    private static String prefix(ToolkitConfig.Database database, String tool) {
        return tool + " USERID=" + value(credentials(database));
    }

    private static String credentials(ToolkitConfig.Database database) {
        String host = text(database.getHost());
        int port = database.getPort() > 0 ? database.getPort() : 5236;
        return text(database.getUsername()) + "/" + text(database.getPassword()) + "@" + host + ":" + port;
    }

    static List<String> exportArguments(String tool, ToolkitConfig.Database database, String target, String file,
                                        String directory, String log, String fileVersion, boolean table) {
        List<String> args = new ArrayList<>(Arrays.asList(tool, "USERID=" + credentials(database), "FILE=" + text(file),
                "DIRECTORY=" + text(directory), "LOG=" + text(log), (table ? "TABLES=" : "SCHEMAS=") + text(target)));
        if (!text(fileVersion).trim().isEmpty()) args.add("FILE_VERSION=" + fileVersion.trim());
        return args;
    }

    static String renderExport(List<String> arguments, boolean quoteTool) {
        String tool = arguments.get(0);
        StringBuilder command = new StringBuilder(quoteTool ? shell(tool) : tool);
        for (String argument : arguments.subList(1, arguments.size())) {
            int delimiter = argument.indexOf('=') + 1;
            command.append(' ').append(argument, 0, delimiter).append(value(argument.substring(delimiter)));
        }
        return command.toString();
    }
    private static String value(String value) { return shell(text(value)); }
    static String shell(String value) { return "'" + value.replace("'", "'\"'\"'") + "'"; }
    private static String text(String value) { return value == null ? "" : value; }
}
