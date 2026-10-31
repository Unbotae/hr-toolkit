package com.hrtoolkit.console.features.database.relations;

import java.util.*;

/** Lexical evidence only. This deliberately does not resolve SQL aliases or PL/SQL variables. */
final class SqlIdentifiers {
    final List<Token> tokens = new ArrayList<Token>();
    private final Map<String, List<Integer>> identifiers = new HashMap<String, List<Integer>>();
    final String clean;

    SqlIdentifiers(String sql) {
        char[] safe = sql.toCharArray();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            int start = i;
            if (c == '-' && at(sql, i + 1, '-')) {
                while (i < sql.length() && sql.charAt(i) != '\n') i++;
                erase(safe, start, i);
            } else if (c == '/' && at(sql, i + 1, '*')) {
                i += 2; int depth = 1;
                while (i < sql.length() && depth > 0) {
                    if (at(sql, i, '/') && at(sql, i + 1, '*')) { depth++; i += 2; }
                    else if (at(sql, i, '*') && at(sql, i + 1, '/')) { depth--; i += 2; }
                    else i++;
                }
                erase(safe, start, i);
            } else if ((c == 'q' || c == 'Q') && at(sql, i + 1, '\'') && i + 2 < sql.length()) {
                char open = sql.charAt(i + 2);
                char close = open == '[' ? ']' : open == '{' ? '}' : open == '(' ? ')' : open == '<' ? '>' : open;
                i += 3;
                while (i < sql.length() && !(at(sql, i, close) && at(sql, i + 1, '\''))) i++;
                i = Math.min(sql.length(), i + 2); erase(safe, start, i);
            } else if (c == '\'') {
                i++;
                while (i < sql.length()) {
                    if (sql.charAt(i++) == '\'') { if (at(sql, i, '\'')) i++; else break; }
                }
                erase(safe, start, i);
            } else if (c == '"') {
                StringBuilder name = new StringBuilder(); i++; boolean closed = false;
                while (i < sql.length()) {
                    char next = sql.charAt(i++);
                    if (next == '"') { if (at(sql, i, '"')) { name.append('"'); i++; } else { closed = true; break; } }
                    else name.append(next);
                }
                if (closed) tokens.add(new Token(name.toString(), start, true));
            } else if (Character.isLetter(c) || c == '_' || c == '$' || c == '#') {
                i++;
                while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || "_$#".indexOf(sql.charAt(i)) >= 0)) i++;
                tokens.add(new Token(sql.substring(start, i).toUpperCase(Locale.ROOT), start, true));
            } else {
                if (!Character.isWhitespace(c)) tokens.add(new Token(String.valueOf(c), start, false));
                i++;
            }
        }
        clean = new String(safe);
        for (int index = 0; index < tokens.size(); index++) {
            Token token = tokens.get(index); if (!token.identifier) continue;
            List<Integer> positions = identifiers.get(token.name);
            if (positions == null) { positions = new ArrayList<Integer>(); identifiers.put(token.name, positions); }
            positions.add(index);
        }
    }

    List<String> queryParts(String original) {
        if (!clean.equals(original) || tokens.isEmpty() || tokens.size() > 5 || tokens.size() % 2 == 0) return Collections.emptyList();
        List<String> parts = new ArrayList<String>();
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (i % 2 == 0) { if (!token.identifier) return Collections.emptyList(); parts.add(token.name); }
            else if (!".".equals(token.name)) return Collections.emptyList();
        }
        return parts;
    }

    Token match(String name, String schema, boolean field) {
        List<Integer> positions = identifiers.get(name); if (positions == null) return null;
        for (int i : positions) {
            Token token = tokens.get(i);
            if (!token.identifier || !token.name.equals(name)) continue;
            int first = i;
            while (first >= 2 && ".".equals(tokens.get(first - 1).name) && tokens.get(first - 2).identifier) first -= 2;
            int last = i;
            while (last + 2 < tokens.size() && ".".equals(tokens.get(last + 1).name) && tokens.get(last + 2).identifier) last += 2;
            int count = (last - first) / 2 + 1;
            if (field) {
                if (last != i || (count >= 3 && !tokens.get(first).name.equals(schema))) continue;
            } else {
                if (first != i && !(i - first == 2 && tokens.get(first).name.equals(schema))) continue;
            }
            return token;
        }
        return null;
    }

    String code(Token token) {
        int start = clean.lastIndexOf('\n', Math.max(0, token.offset - 1)) + 1;
        int end = clean.indexOf('\n', token.offset); if (end < 0) end = clean.length();
        start = Math.max(start, token.offset - 120); end = Math.min(end, start + 300);
        return clean.substring(start, end).trim();
    }

    private static boolean at(String text, int i, char c) { return i < text.length() && text.charAt(i) == c; }
    private static void erase(char[] text, int start, int end) {
        for (int i = start; i < end; i++) if (text[i] != '\n' && text[i] != '\r') text[i] = ' ';
    }
    static final class Token {
        final String name; final int offset; final boolean identifier;
        Token(String name, int offset, boolean identifier) { this.name = name; this.offset = offset; this.identifier = identifier; }
    }
}
