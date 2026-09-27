package com.hrtoolkit.console.features.database.terminal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class SqlScriptSplitter {
    private SqlScriptSplitter() { }

    static List<String> split(String source) {
        List<String> statements = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        boolean single = false, quoted = false, blockComment = false, program = false;
        String delimiter = ";";
        String normalized = source == null ? "" : source.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        for (String line : lines) {
            String directive = delimiterDirective(line);
            if (directive != null && !single && !quoted && !blockComment && !program) {
                add(statements, current); delimiter = directive; continue;
            }
            if (";".equals(delimiter) && !program && current.toString().trim().isEmpty() && isProgramStart(line)) program = true;
            if (program) {
                if ("/".equals(line.trim())) {
                    add(statements, current); program = false;
                } else {
                    if (current.length() > 0) current.append('\n');
                    current.append(line);
                }
                continue;
            }
            boolean lineComment = false;
            for (int i = 0; i < line.length(); i++) {
                char ch = line.charAt(i); char next = i + 1 < line.length() ? line.charAt(i + 1) : 0;
                if (lineComment) { current.append(ch); continue; }
                if (blockComment) {
                    current.append(ch);
                    if (ch == '*' && next == '/') { current.append(next); i++; blockComment = false; }
                    continue;
                }
                if (single) {
                    current.append(ch);
                    if (ch == '\'' && next == '\'') { current.append(next); i++; }
                    else if (ch == '\'') single = false;
                    continue;
                }
                if (quoted) {
                    current.append(ch);
                    if (ch == '"' && next == '"') { current.append(next); i++; }
                    else if (ch == '"') quoted = false;
                    continue;
                }
                if (ch == '-' && next == '-') { current.append(ch).append(next); i++; lineComment = true; }
                else if (ch == '/' && next == '*') { current.append(ch).append(next); i++; blockComment = true; }
                else if (ch == '\'') { current.append(ch); single = true; }
                else if (ch == '"') { current.append(ch); quoted = true; }
                else if (line.startsWith(delimiter, i)) { add(statements, current); i += delimiter.length() - 1; }
                else current.append(ch);
            }
            if (current.length() > 0) current.append('\n');
        }
        add(statements, current);
        return statements;
    }

    private static String delimiterDirective(String line) {
        String value = line == null ? "" : line.trim();
        if (!value.toUpperCase(Locale.ROOT).startsWith("DELIMITER ")) return null;
        String delimiter = value.substring("DELIMITER ".length()).trim();
        return delimiter.isEmpty() ? null : delimiter;
    }

    private static boolean isProgramStart(String line) {
        String value = line == null ? "" : line.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        return value.matches("CREATE( OR REPLACE)? (PROCEDURE|FUNCTION|TRIGGER|PACKAGE|TYPE)( |$).*");
    }

    private static void add(List<String> statements, StringBuilder current) {
        String value = current.toString().trim(); current.setLength(0);
        if (!value.isEmpty()) statements.add(value);
    }
}
