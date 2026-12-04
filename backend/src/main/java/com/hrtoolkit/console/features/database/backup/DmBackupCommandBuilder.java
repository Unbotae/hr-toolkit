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
        return "dimp CONFIG_FILE=/proc/self/fd/3" + restoreOptions(table,file,directory,log);
    }

    static String restoreOptions(String table,String file,String directory,String log) {
        return " FILE=" + value(file) + " DIRECTORY=" + value(directory)
                + " LOG=" + value(log) + " TABLES=" + value(table) + " TABLE_EXISTS_ACTION=REPLACE";
    }

    static String connectionInput(ToolkitConfig.Database database) {
        String host = text(database.getHost());
        int port = database.getPort() > 0 ? database.getPort() : 5236;
        String value = text(database.getUsername()) + "/" + text(database.getPassword()) + "@" + host + ":" + port;
        if (value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("达梦连接参数包含控制字符");
        return "DUMP_CONN_STR=(" + value + ")\n";
    }

    static List<String> exportArguments(String tool, ToolkitConfig.Database database, String target, String file,
                                        String directory, String log, String fileVersion, boolean table) {
        List<String> args = new ArrayList<>(Arrays.asList(tool, "CONFIG_FILE=/proc/self/fd/3", "FILE=" + text(file),
                "DIRECTORY=" + text(directory), "LOG=" + text(log), (table ? "TABLES=" : "SCHEMAS=") + text(target)));
        if (!text(fileVersion).trim().isEmpty()) args.add("FILE_VERSION=" + fileVersion.trim());
        return args;
    }

    static void addSupportedSchemaThreadLimits(List<String> arguments, String help) {
        for (String line : help.split("\\r?\\n")) {
            String option = line.trim().split("[\\s=|]+", 2)[0].toUpperCase(java.util.Locale.ROOT);
            if ("PARALLEL".equals(option) || "TABLE_PARALLEL".equals(option)) {
                String argument = option + "=1";
                if (!arguments.contains(argument)) arguments.add(argument);
            }
        }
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
