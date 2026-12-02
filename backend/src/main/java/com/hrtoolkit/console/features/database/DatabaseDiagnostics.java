package com.hrtoolkit.console.features.database;

import java.util.regex.Pattern;

/** Removes connection secrets where native diagnostics or observed SQL leave the node. */
public final class DatabaseDiagnostics {
    private static final Pattern CREDENTIAL = Pattern.compile("(?i)(\\b(?:password|pwd|userid|dump_conn_str|dump_password)\\s*=\\s*|\\bidentified\\s+by\\s+)"
            + "(?:'(?:[^']++|'')*+'|\"(?:[^\"]++|\"\")*+\"|[^\\s,;]+)");
    private DatabaseDiagnostics() {}

    public static String mask(String value, String password) {
        if (value == null) return null;
        String masked = CREDENTIAL.matcher(value).replaceAll("$1***");
        if (password==null || password.isEmpty()) return masked;
        masked=masked.replace(password.replace("'","''"),"***").replace(password.replace("'","'\"'\"'"),"***");
        return masked.replace(password,"***");
    }

    public static boolean assignsCredential(String sql) {
        return sql!=null && CREDENTIAL.matcher(sql).find();
    }
}
