package com.hrtoolkit.console.features.database.relations;

import java.util.*;

/** Lexical evidence only. This deliberately does not resolve SQL aliases or PL/SQL variables. */
final class SqlIdentifiers {
    final List<Token> tokens = new ArrayList<Token>();
    private final Map<String, List<Integer>> identifiers = new HashMap<String, List<Integer>>();
    final String clean;
    final boolean complete, tokenLimited;
    private final String original;
    String originalText() { return original; }
    private final int[] statementAt;
    private final Map<List<String>, Map<Integer, Integer>> tableScopes = new HashMap<List<String>, Map<Integer, Integer>>();
    private final Map<List<String>, Map<Integer, String>> aliasScopes = new HashMap<List<String>, Map<Integer, String>>();
    private static final Set<String> TABLE_PREFIX = new HashSet<String>(Arrays.asList("FROM", "JOIN", "UPDATE", "INTO", ","));

    SqlIdentifiers(String sql) {
        this(sql, Integer.MAX_VALUE, System.nanoTime() + 5000000000L);
    }

    SqlIdentifiers(String sql, int tokenLimit, long deadline) {
        if (tokenLimit < 0) throw new IllegalArgumentException("源码 token 预算不能为负数");
        original = sql;
        char[] safe = sql.toCharArray();
        int i = 0;
        boolean finished = true, limited = false;
        try {
        while (i < sql.length()) {
            checkBudget(deadline);
            char c = sql.charAt(i);
            int start = i;
            if (c == '-' && at(sql, i + 1, '-')) {
                while (i < sql.length() && sql.charAt(i) != '\n') { checkBudget(deadline); i++; }
                erase(safe, start, i);
            } else if (c == '/' && at(sql, i + 1, '*')) {
                i += 2; int depth = 1;
                while (i < sql.length() && depth > 0) {
                    checkBudget(deadline);
                    if (at(sql, i, '/') && at(sql, i + 1, '*')) { depth++; i += 2; }
                    else if (at(sql, i, '*') && at(sql, i + 1, '/')) { depth--; i += 2; }
                    else i++;
                }
                erase(safe, start, i);
            } else if ((c == 'q' || c == 'Q') && at(sql, i + 1, '\'') && i + 2 < sql.length()) {
                char open = sql.charAt(i + 2);
                char close = open == '[' ? ']' : open == '{' ? '}' : open == '(' ? ')' : open == '<' ? '>' : open;
                i += 3;
                while (i < sql.length() && !(at(sql, i, close) && at(sql, i + 1, '\''))) { checkBudget(deadline); i++; }
                i = Math.min(sql.length(), i + 2); erase(safe, start, i);
            } else if (c == '\'') {
                i++;
                while (i < sql.length()) {
                    checkBudget(deadline);
                    if (sql.charAt(i++) == '\'') { if (at(sql, i, '\'')) i++; else break; }
                }
                erase(safe, start, i);
            } else if (c == '"') {
                StringBuilder name = new StringBuilder(); i++; boolean closed = false;
                while (i < sql.length()) {
                    checkBudget(deadline);
                    char next = sql.charAt(i++);
                    if (next == '"') { if (at(sql, i, '"')) { name.append('"'); i++; } else { closed = true; break; } }
                    else name.append(next);
                }
                if (closed) {
                    if (tokens.size() >= tokenLimit) { finished = false; limited = true; break; }
                    tokens.add(new Token(name.toString(), start, true));
                }
            } else if (Character.isLetter(c) || c == '_' || c == '$' || c == '#') {
                i++;
                while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || "_$#".indexOf(sql.charAt(i)) >= 0)) { checkBudget(deadline); i++; }
                if (tokens.size() >= tokenLimit) { finished = false; limited = true; break; }
                tokens.add(new Token(sql.substring(start, i).toUpperCase(Locale.ROOT), start, true));
            } else {
                if (!Character.isWhitespace(c)) {
                    if (tokens.size() >= tokenLimit) { finished = false; limited = true; break; }
                    tokens.add(new Token(String.valueOf(c), start, false));
                }
                i++;
            }
        }
        } catch (BudgetExceeded exhausted) { finished = false; }
        complete = finished; tokenLimited = limited;
        clean = new String(safe);
        statementAt = new int[tokens.size()];
        int statement = 0;
        for (int index = 0; index < tokens.size(); index++) {
            Token token = tokens.get(index); statementAt[index] = statement;
            if (!token.identifier && ";".equals(token.name)) statement++;
            if (!token.identifier) continue;
            List<Integer> positions = identifiers.get(token.name);
            if (positions == null) { positions = new ArrayList<Integer>(); identifiers.put(token.name, positions); }
            positions.add(index);
        }
    }

    List<String> queryParts(String original) {
        if (!complete || !clean.equals(original) || tokens.isEmpty() || tokens.size() > 5 || tokens.size() % 2 == 0) return Collections.emptyList();
        List<String> parts = new ArrayList<String>();
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (i % 2 == 0) { if (!token.identifier) return Collections.emptyList(); parts.add(token.name); }
            else if (!".".equals(token.name)) return Collections.emptyList();
        }
        return parts;
    }

    Token match(String name, String schema, boolean field) {
        return match(name, schema, field, System.nanoTime() + 5000000000L);
    }

    Token match(String name, String schema, boolean field, long deadline) {
        checkBudget(deadline);
        List<Integer> positions = identifiers.get(name); if (positions == null) return null;
        for (int i : positions) {
            checkBudget(deadline);
            Token token = tokens.get(i);
            if (!token.identifier || !token.name.equals(name)) continue;
            int first = i;
            while (first >= 2 && ".".equals(tokens.get(first - 1).name) && tokens.get(first - 2).identifier) { checkBudget(deadline); first -= 2; }
            int last = i;
            while (last + 2 < tokens.size() && ".".equals(tokens.get(last + 1).name) && tokens.get(last + 2).identifier) { checkBudget(deadline); last += 2; }
            int count = (last - first) / 2 + 1;
            if (last + 1 < tokens.size() && "@".equals(tokens.get(last + 1).name)) continue;
            if (field) {
                if (last != i || (count >= 3 && !tokens.get(first).name.equals(schema))) continue;
            } else {
                if (first != i && !(i - first == 2 && tokens.get(first).name.equals(schema))) continue;
                if (last > i && foreignTableOnly(name, schema, statementAt[i], deadline)) continue;
            }
            return token;
        }
        return null;
    }

    Token matchField(String name, String table, String schema, boolean allowTriggerRecord) {
        return matchField(name, table, schema, allowTriggerRecord, System.nanoTime() + 5000000000L);
    }

    Token matchField(String name, String table, String schema, boolean allowTriggerRecord, long deadline) {
        checkBudget(deadline);
        List<Integer> positions = identifiers.get(name); if (positions == null) return null;
        for (int position : positions) {
            checkBudget(deadline);
            int first = position;
            while (first >= 2 && ".".equals(tokens.get(first - 1).name) && tokens.get(first - 2).identifier) { checkBudget(deadline); first -= 2; }
            if (position + 1 < tokens.size() && (".".equals(tokens.get(position + 1).name) || "@".equals(tokens.get(position + 1).name))) continue;
            int count = (position - first) / 2 + 1;
            boolean triggerRecord = allowTriggerRecord && first > 0 && ":".equals(tokens.get(first - 1).name)
                    && ("NEW".equals(tokens.get(first).name) || "OLD".equals(tokens.get(first).name));
            if (count == 2 && triggerRecord) return tokens.get(position);
            int statement = statementAt[position];
            int tableScope = tableScope(table, schema, statement, deadline);
            if (tableScope == 2 || (count == 1 && (tableScope & 1) == 0)) continue;
            String qualifier = tokens.get(first).name;
            if (count == 1 || (count == 2 && (table.equals(qualifier)
                    || table.equals(aliasBindings(qualifier, schema, deadline).get(statement))))
                    || (count == 3 && schema.equals(tokens.get(first).name) && table.equals(tokens.get(first + 2).name)))
                return tokens.get(position);
        }
        return null;
    }

    private boolean foreignTableOnly(String table, String schema, int statement, long deadline) {
        return tableScope(table, schema, statement, deadline) == 2;
    }

    private int tableScope(String table, String schema, int statement, long deadline) {
        checkBudget(deadline);
        List<String> key = Arrays.asList(table, schema);
        Map<Integer, Integer> scopes = tableScopes.get(key);
        if (scopes == null) {
            scopes = new HashMap<Integer, Integer>();
            for (int position : identifiers.getOrDefault(table, Collections.<Integer>emptyList())) {
                checkBudget(deadline);
                int first = chainStart(position, deadline);
                if (first == 0 || !TABLE_PREFIX.contains(tokens.get(first - 1).name)) continue;
                boolean external = position + 1 < tokens.size() && "@".equals(tokens.get(position + 1).name);
                int state = external || (first != position && (position - first != 2 || !schema.equals(tokens.get(first).name))) ? 2 : 1;
                int scope = statementAt[position]; scopes.put(scope, scopes.getOrDefault(scope, 0) | state);
            }
            tableScopes.put(key, scopes);
        }
        return scopes.getOrDefault(statement, 0);
    }

    private Map<Integer, String> aliasBindings(String alias, String schema, long deadline) {
        checkBudget(deadline);
        List<String> key = Arrays.asList(alias, schema);
        Map<Integer, String> scopes = aliasScopes.get(key); if (scopes != null) return scopes;
        scopes = new HashMap<Integer, String>();
        List<Integer> positions = identifiers.getOrDefault(alias, Collections.<Integer>emptyList());
        for (int position : positions) {
            checkBudget(deadline);
            int table = position - 1;
            if (table >= 0 && "AS".equals(tokens.get(table).name)) table--;
            if (table < 0 || !tokens.get(table).identifier) continue;
            int first = chainStart(table, deadline);
            if (first == 0 || !TABLE_PREFIX.contains(tokens.get(first - 1).name)) continue;
            String bound = first == table || (table - first == 2 && schema.equals(tokens.get(first).name)) ? tokens.get(table).name : "";
            int statement = statementAt[position]; String previous = scopes.get(statement);
            scopes.put(statement, previous == null || previous.equals(bound) ? bound : "");
        }
        aliasScopes.put(key, scopes); return scopes;
    }

    private int chainStart(int position, long deadline) {
        while (position >= 2 && ".".equals(tokens.get(position - 1).name) && tokens.get(position - 2).identifier) {
            checkBudget(deadline); position -= 2;
        }
        return position;
    }

    static void checkBudget(long deadline) {
        if (System.nanoTime() >= deadline) throw new BudgetExceeded();
    }

    static final class BudgetExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;
        BudgetExceeded() { super("源码匹配达到时间预算", null, false, false); }
    }

    String code(Token token) {
        int start = clean.lastIndexOf('\n', Math.max(0, token.offset - 1)) + 1;
        int end = clean.indexOf('\n', token.offset); if (end < 0) end = clean.length();
        start = Math.max(start, token.offset - 120); end = Math.min(end, start + 300);
        return original.substring(start, end).trim();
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
