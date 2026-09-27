package com.hrtoolkit.console.features.database.terminal;

final class DatabaseObjectSql {
    private DatabaseObjectSql() { }

    static String qualified(String type, String schema, String object) {
        if (mysql(type)) return '`' + escape(objectOrEmpty(schema), '`') + "`.`" + escape(objectOrEmpty(object), '`') + '`';
        return '"' + escape(objectOrEmpty(schema), '"') + "\".\"" + escape(objectOrEmpty(object), '"') + '"';
    }

    static String preview(String type, String schema, String object, int rows) {
        int limit = rows < 1 ? 50 : Math.min(rows, 1000); String target = qualified(type, schema, object);
        return mysql(type) ? "SELECT * FROM " + target + " LIMIT " + limit
                : "SELECT * FROM " + target + " WHERE ROWNUM <= " + limit;
    }

    static String export(String type, String schema, String object) {
        return "SELECT * FROM " + qualified(type, schema, object);
    }

    private static boolean mysql(String type) { return type != null && type.toLowerCase().contains("mysql"); }
    private static String escape(String value, char quote) { return value.replace(String.valueOf(quote), String.valueOf(quote) + quote); }
    private static String objectOrEmpty(String value) { return value == null ? "" : value; }
}
