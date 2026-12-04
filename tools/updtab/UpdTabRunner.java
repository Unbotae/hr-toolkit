package com.longshine.updtab;

import org.yaml.snakeyaml.Yaml;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.sql.*;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class UpdTabRunner {
    private static final Pattern GO_LINE = Pattern.compile("(?im)^[ \\t]*go\\b.*$");
    private static final Pattern SPECIAL_OBJECT_START = Pattern.compile(
            "(?is)\\bcreate\\s+(?:or\\s+replace\\s+)?(?:trigger|procedure|function)\\b");
    private static final Pattern ANONYMOUS_BLOCK_START = Pattern.compile("(?is)\\b(?:declare|begin)\\b");

    public static void main(String[] args) throws Exception {
        Options opt = Options.parse(args);
        if (opt.help) {
            Options.printHelp();
            return;
        }
        if (opt.dbPath == null || opt.dbPath.trim().isEmpty()) {
            throw new IllegalArgumentException("--db is required");
        }

        if (opt.inspect) {
            Class.forName("org.sqlite.JDBC");
            try (Connection sqlite = DriverManager.getConnection("jdbc:sqlite:" + opt.dbPath)) {
                inspectUpdTab(sqlite);
            }
            return;
        }

        DbConfig cfg = opt.configPath != null ? readYamlConfig(opt.configPath) : new DbConfig();
        if (opt.jdbcUrl != null) cfg.url = opt.jdbcUrl;
        if (opt.username != null) cfg.username = opt.username;
        if (opt.password != null) cfg.password = opt.password;
        if (opt.driver != null) cfg.driver = opt.driver;
        if (opt.type != null) cfg.type = opt.type;
        if (cfg.type == null || cfg.type.trim().isEmpty()) cfg.type = guessType(cfg);
        if (cfg.driver == null || cfg.driver.trim().isEmpty()) cfg.driver = defaultDriver(cfg.type);
        if (!isSupportedExecutionType(cfg.type)) {
            throw new IllegalArgumentException("current version supports execution for dm/mysql; current type=" + cfg.type);
        }

        require(cfg.url, "jdbc url");
        require(cfg.username, "username");
        require(cfg.password, "password");
        require(cfg.driver, "driver");

        System.out.println("UpdTab Runner database-only mode");
        System.out.println("type=" + cfg.type);
        System.out.println("driver=" + cfg.driver);
        System.out.println("url=" + cfg.url);
        System.out.println("updtab=" + opt.dbPath);
        System.out.println("begin=" + empty(opt.begin));
        System.out.println("end=" + empty(opt.end));
        System.out.println("dryRun=" + opt.dryRun);

        Class.forName("org.sqlite.JDBC");
        Class.forName(cfg.driver);

        try (Connection sqlite = DriverManager.getConnection("jdbc:sqlite:" + opt.dbPath);
             Connection target = DriverManager.getConnection(cfg.url, cfg.username, cfg.password)) {
            target.setAutoCommit(true);
            if (!opt.dryRun) {
                ensureUpdateTables(target, cfg.type);
            }

            String customerTag = readCustomerTag(target);
            String effectiveBegin = opt.begin;
            if (isBlank(effectiveBegin)) {
                effectiveBegin = readLastUpdateTime(target);
            }
            System.out.println("customerTag=" + customerTag);
            System.out.println("effectiveBegin=" + empty(effectiveBegin));

            boolean dameng = "dm".equals(normalizeType(cfg.type));
            Set<String> executedMd5 = loadExecutedMd5(target, cfg.type, opt.dryRun);
            List<ScriptRow> scripts = loadScripts(sqlite, cfg.type, customerTag, effectiveBegin, opt.end);
            System.out.println("candidate scripts=" + scripts.size());

            File errorLog = new File("DBUpdateLog.txt");
            if (errorLog.exists()) errorLog.delete();

            int ok = 0;
            int skipped = 0;
            int failed = 0;
            for (int i = 0; i < scripts.size(); i++) {
                ScriptRow row = scripts.get(i);
                String label = "[" + (i + 1) + "/" + scripts.size() + "] Sql_ID=" + row.sqlId + " " + row.sqlName;
                if (!isBlank(row.md5code) && executedMd5.contains(row.md5code)) {
                    skipped++;
                    System.out.println(label + " skipped md5");
                    continue;
                }
                System.out.println(label);
                if (opt.dryRun) {
                    ok++;
                    continue;
                }
                try {
                    executeScript(target, cfg.type, row.sqlCon, opt.ignoreExistingObjectErrors);
                    if (!dameng) {
                        writeLog(target, row, "", false);
                        updateTime(target, row.sqlDate);
                    }
                } catch (Exception ex) {
                    failed++;
                    String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                    appendError(errorLog, row, ex);
                    writeLog(target, row, msg, dameng);
                    System.out.println("  failed: " + msg);
                    if (!opt.continueOnError) {
                        throw new RuntimeException("stopped on failed script: " + row.sqlName, ex);
                    }
                    continue;
                }
                if (dameng) writeLog(target, row, "", true);
                if (!isBlank(row.md5code)) executedMd5.add(row.md5code);
                ok++;
                System.out.println("  ok");
            }
            if (dameng && !opt.dryRun && failed == 0 && ok > 0)
                advanceDmWatermark(target, scripts.get(scripts.size() - 1).sqlDate);
            System.out.println("done. ok=" + ok + ", skipped=" + skipped + ", failed=" + failed);
            if (failed > 0) {
                System.out.println("errors: " + errorLog.getAbsolutePath());
                System.exit(1);
            }
        }
    }

    private static void executeScript(Connection conn, String type, String sql, boolean ignoreExistingObjectErrors) throws Exception {
        List<String> goBatches = splitGo(sql);
        for (String goBatch : goBatches) {
            if ("dm".equalsIgnoreCase(type) || "dameng".equalsIgnoreCase(type)) {
                List<String> errors = new ArrayList<>();
                for (String stmt : splitExecutableStatements(type, goBatch)) {
                    try {
                        executeOne(conn, stmt);
                    } catch (Exception ex) {
                        if (ignoreExistingObjectErrors && isExistingObjectError(stmt, ex)) {
                            System.out.println("  ignored existing object: " + firstLine(stmt));
                            continue;
                        }
                        errors.add(stmt + System.lineSeparator() + ex.getMessage());
                    }
                }
                if (!errors.isEmpty()) {
                    throw new RuntimeException(join(errors, System.lineSeparator()));
                }
            } else {
                for (String stmt : splitExecutableStatements(type, goBatch)) {
                    executeOne(conn, stmt);
                }
            }
        }
    }

    private static List<String> splitExecutableStatements(String type, String sql) {
        String[] parts = normalize(sql).split(Pattern.quote("--##--"), -1);
        List<String> statements = new ArrayList<>();
        for (String part : parts) {
            for (String stmt : splitJdbcStatements(part)) {
                if (stmt.length() == 0) continue;
                if (stripLeadingComments(stmt).length() == 0) continue;
                statements.add(stmt);
            }
        }
        return statements;
    }

    private static void executeOne(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static boolean isExistingObjectError(String stmt, Exception ex) {
        String sql = stripLeadingComments(stmt).toLowerCase(Locale.ROOT).trim();
        if (!(sql.startsWith("create table")
                || sql.startsWith("create sequence")
                || sql.startsWith("create index")
                || sql.startsWith("create unique index")
                || sql.startsWith("alter table"))) {
            return false;
        }
        String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("already exists")
                || msg.contains("already exist")
                || msg.contains("column [")
                || msg.contains("duplicate column")
                || msg.contains("已经存在")
                || msg.contains("已存在")
                || msg.contains("存在");
    }

    private static String firstLine(String text) {
        String s = stripLeadingComments(text).trim();
        int n = s.indexOf('\n');
        if (n >= 0) s = s.substring(0, n);
        if (s.length() > 120) s = s.substring(0, 120) + "...";
        return s;
    }

    private static List<String> splitGo(String sql) {
        String text = normalize(sql);
        List<String> list = new ArrayList<>();
        Matcher m = GO_LINE.matcher(text);
        int start = 0;
        while (m.find()) {
            String part = text.substring(start, m.start()).trim();
            if (part.length() > 0) list.add(part);
            start = m.end();
        }
        String tail = text.substring(start).trim();
        if (tail.length() > 0) list.add(tail);
        return list;
    }

    private static List<String> splitJdbcStatements(String sql) {
        String text = normalize(sql).trim();
        List<String> list = new ArrayList<>();
        if (text.length() == 0) return list;

        int blockStart = findBlockStart(text);
        if (blockStart > 0) {
            list.addAll(splitJdbcStatements(text.substring(0, blockStart)));
            String block = text.substring(blockStart).trim();
            if (block.length() > 0) list.addAll(splitJdbcStatements(block));
            return list;
        }

        String lower = stripLeadingComments(text).toLowerCase(Locale.ROOT).trim();
        if (isSpecialScriptStart(text)
                || lower.startsWith("begin")
                || lower.startsWith("declare")) {
            boolean shouldSplitAtEnd = lower.startsWith("begin")
                    || lower.startsWith("declare")
                    || lower.startsWith("create or replace trigger")
                    || lower.startsWith("create trigger");
            int blockEnd = shouldSplitAtEnd ? findPlsqlBlockEnd(text) : -1;
            if (blockEnd > 0 && blockEnd < text.length()) {
                String first = text.substring(0, blockEnd).trim();
                if (first.length() > 0) list.add(first);
                list.addAll(splitJdbcStatements(text.substring(blockEnd)));
                return list;
            }
            int nextSpecial = findNextSpecialObjectStart(text);
            if (nextSpecial > 0) {
                String first = text.substring(0, nextSpecial).trim();
                if (first.length() > 0) list.add(first);
                list.addAll(splitJdbcStatements(text.substring(nextSpecial)));
                return list;
            }
            list.add(text);
            return list;
        }

        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';
            if (inLineComment) {
                cur.append(ch);
                if (ch == '\n') inLineComment = false;
                continue;
            }
            if (inBlockComment) {
                cur.append(ch);
                if (ch == '*' && next == '/') {
                    cur.append(next);
                    i++;
                    inBlockComment = false;
                }
                continue;
            }
            if (ch == '\'' && !inDouble) {
                cur.append(ch);
                if (inSingle && i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                    cur.append(text.charAt(++i));
                } else {
                    inSingle = !inSingle;
                }
                continue;
            }
            if (!inSingle && !inDouble && ch == '-' && next == '-') {
                cur.append(ch);
                cur.append(next);
                i++;
                inLineComment = true;
                continue;
            }
            if (!inSingle && !inDouble && ch == '/' && next == '*') {
                cur.append(ch);
                cur.append(next);
                i++;
                inBlockComment = true;
                continue;
            }
            if (ch == '"' && !inSingle) {
                inDouble = !inDouble;
                cur.append(ch);
                continue;
            }
            if (ch == ';' && !inSingle && !inDouble) {
                String stmt = cur.toString().trim();
                if (stmt.length() > 0) list.add(stmt);
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        String tail = cur.toString().trim();
        if (tail.length() > 0) list.add(tail);
        return list;
    }

    private static int findSpecialObjectStart(String text) {
        return findSpecialObjectStartAfter(text, 0);
    }

    private static int findBlockStart(String text) {
        int special = findSpecialObjectStartAfter(text, 0);
        int anonymous = findAnonymousBlockStartAfter(text, 0);
        if (special < 0) return anonymous;
        if (anonymous < 0) return special;
        return Math.min(special, anonymous);
    }

    private static int findSpecialObjectStartAfter(String text, int fromIndex) {
        Matcher matcher = SPECIAL_OBJECT_START.matcher(text);
        int best = -1;
        while (matcher.find()) {
            int pos = matcher.start();
            if (pos < fromIndex) continue;
            if (isStatementBoundaryBefore(text, pos)) {
                if (best < 0 || pos < best) {
                    best = pos;
                }
                break;
            }
        }
        return best;
    }

    private static int findAnonymousBlockStartAfter(String text, int fromIndex) {
        Matcher matcher = ANONYMOUS_BLOCK_START.matcher(text);
        while (matcher.find()) {
            int pos = matcher.start();
            if (pos < fromIndex) continue;
            if (isStatementBoundaryBefore(text, pos)) return pos;
        }
        return -1;
    }

    private static int findNextSpecialObjectStart(String text) {
        Matcher matcher = SPECIAL_OBJECT_START.matcher(text);
        if (!matcher.find()) return -1;
        while (matcher.find()) {
            int pos = matcher.start();
            if (isStatementBoundaryBefore(text, pos)) {
                return pos;
            }
        }
        return -1;
    }

    private static boolean isSpecialScriptStart(String text) {
        String s = stripLeadingComments(text);
        Matcher matcher = SPECIAL_OBJECT_START.matcher(s);
        return matcher.find() && matcher.start() == 0;
    }

    private static int findPlsqlBlockEnd(String text) {
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        int depth = 0;
        boolean sawBody = false;

        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';

            if (inLineComment) {
                if (ch == '\n') inLineComment = false;
                continue;
            }
            if (inBlockComment) {
                if (ch == '*' && next == '/') {
                    i++;
                    inBlockComment = false;
                }
                continue;
            }
            if (inSingle) {
                if (ch == '\'' && next == '\'') {
                    i++;
                } else if (ch == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                if (ch == '"') inDouble = false;
                continue;
            }
            if (ch == '-' && next == '-') {
                i++;
                inLineComment = true;
                continue;
            }
            if (ch == '/' && next == '*') {
                i++;
                inBlockComment = true;
                continue;
            }
            if (ch == '\'') {
                inSingle = true;
                continue;
            }
            if (ch == '"') {
                inDouble = true;
                continue;
            }
            if (!isWordStart(ch)) continue;

            int start = i;
            int end = i + 1;
            while (end < text.length() && isWordPart(text.charAt(end))) end++;
            String word = text.substring(start, end).toLowerCase(Locale.ROOT);
            if ("begin".equals(word) || "if".equals(word) || "loop".equals(word) || "case".equals(word)) {
                depth++;
                if ("begin".equals(word)) sawBody = true;
            } else if ("end".equals(word)) {
                if (depth > 0) depth--;
                int semi = findEndSemicolon(text, end);
                if (sawBody && depth == 0) {
                    if (semi > 0) return semi + 1;
                }
                if (semi > 0) {
                    i = semi;
                    continue;
                }
            }
            i = end - 1;
        }
        return -1;
    }

    private static int findEndSemicolon(String text, int pos) {
        int i = pos;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
        if (startsWithWordIgnoreCase(text, i, "if")
                || startsWithWordIgnoreCase(text, i, "loop")
                || startsWithWordIgnoreCase(text, i, "case")) {
            while (i < text.length() && isWordPart(text.charAt(i))) i++;
            while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
        }
        return i < text.length() && text.charAt(i) == ';' ? i : -1;
    }

    private static boolean startsWithWordIgnoreCase(String text, int pos, String word) {
        int end = pos + word.length();
        if (end > text.length()) return false;
        if (!text.regionMatches(true, pos, word, 0, word.length())) return false;
        if (pos > 0 && isWordPart(text.charAt(pos - 1))) return false;
        return end >= text.length() || !isWordPart(text.charAt(end));
    }

    private static boolean isWordStart(char ch) {
        return Character.isLetter(ch) || ch == '_';
    }

    private static boolean isWordPart(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_' || ch == '$' || ch == '#';
    }

    private static boolean isStatementBoundaryBefore(String text, int pos) {
        String prefix = text.substring(0, pos);
        while (true) {
            String trimmed = trimRight(prefix);
            int lineStart = Math.max(trimmed.lastIndexOf('\n'), trimmed.lastIndexOf('\r')) + 1;
            String lastLine = trimmed.substring(lineStart).trim();
            if (lastLine.startsWith("--")) {
                prefix = trimmed.substring(0, lineStart);
                continue;
            }
            if (trimmed.endsWith("*/")) {
                int start = trimmed.lastIndexOf("/*");
                if (start >= 0) {
                    prefix = trimmed.substring(0, start);
                    continue;
                }
            }
            if (trimmed.length() == 0) return true;
            return trimmed.endsWith(";");
        }
    }

    private static String trimRight(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) end--;
        return s.substring(0, end);
    }

    private static String stripLeadingComments(String text) {
        String s = text == null ? "" : text;
        while (true) {
            String t = s.trim();
            if (t.startsWith("--")) {
                int nl = t.indexOf('\n');
                if (nl < 0) return "";
                s = t.substring(nl + 1);
                continue;
            }
            if (t.startsWith("/*")) {
                int end = t.indexOf("*/");
                if (end < 0) return t;
                s = t.substring(end + 2);
                continue;
            }
            return t;
        }
    }

    private static List<ScriptRow> loadScripts(Connection sqlite, String type, String customerTag, String begin, String end) throws SQLException {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder();
        sql.append("select Sql_ID, Sql_Type, Sql_Name, Sql_Ver, Sql_Con, Sql_Date, md5code ");
        sql.append("from Update1 where lower(ifnull(Sql_Type,'')) = lower(?) ");
        params.add(normalizeType(type));
        if (!isBlank(begin)) {
            sql.append("and Sql_Date > ? ");
            params.add(begin);
        }
        if (!isBlank(end)) {
            sql.append("and Sql_Date <= ? ");
            params.add(end);
        }
        sql.append("and (ifnull(Sql_Ver,'') = '' or Sql_Ver like ? or Sql_Ver like ?) ");
        params.add("数据库对象%");
        params.add("项目_" + nullToEmpty(customerTag) + "%");
        sql.append("order by Sql_Date, Sql_ID");

        try (PreparedStatement ps = sqlite.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            List<ScriptRow> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ScriptRow row = new ScriptRow();
                    row.sqlId = rs.getInt("Sql_ID");
                    row.sqlType = rs.getString("Sql_Type");
                    row.sqlName = rs.getString("Sql_Name");
                    row.sqlVer = rs.getString("Sql_Ver");
                    row.sqlCon = rs.getString("Sql_Con");
                    row.sqlDate = rs.getString("Sql_Date");
                    row.md5code = rs.getString("md5code");
                    rows.add(row);
                }
            }
            return rows;
        }
    }

    private static void inspectUpdTab(Connection sqlite) throws SQLException {
        String sql = "select Sql_Type, count(*) as C, min(Sql_Date) as MIN_DATE, max(Sql_Date) as MAX_DATE " +
                "from Update1 group by Sql_Type order by Sql_Type";
        try (Statement st = sqlite.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                System.out.println(rs.getString("Sql_Type") + "\t" +
                        rs.getInt("C") + "\t" +
                        rs.getString("MIN_DATE") + "\t" +
                        rs.getString("MAX_DATE"));
            }
        }
    }

    private static String readCustomerTag(Connection conn) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("select Content from B01 where Dept_Id = 1")) {
            if (rs.next()) return rs.getString(1);
        } catch (Exception ignored) {
        }
        return "";
    }

    private static Set<String> loadExecutedMd5(Connection conn, String type, boolean preflight) throws SQLException {
        boolean dameng = "dm".equals(normalizeType(type));
        String predicate = dameng ? "(MSG is null or length(MSG)=0)" : "ifnull(MSG,'') = ''";
        Set<String> set = new HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("select MD5CODE from YSYSSQLUPDATELOG where MD5CODE is not null and " + predicate)) {
            while (rs.next()) set.add(rs.getString(1));
        } catch (SQLException unreadable) {
            if (dameng) {
                // On a new schema a read-only preflight cannot create tracking tables.
                if (preflight && unreadable.getErrorCode() == -2106) {
                    try (Statement st = conn.createStatement();
                         ResultSet rs = st.executeQuery("select count(*) from user_tables where table_name='YSYSSQLUPDATELOG'")) {
                        if (rs.next() && rs.getInt(1) == 0) return set;
                    }
                }
                throw unreadable;
            }
        }
        return set;
    }

    private static void advanceDmWatermark(Connection conn, String date) throws SQLException, ParseException {
        Timestamp completed = parseTimestamp(date);
        boolean original = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try (Statement statement = conn.createStatement()) {
            Timestamp previous;
            try (ResultSet rows = statement.executeQuery("select max(SQL_DATE) from YSYSSQLUPDATETIME")) {
                if (!rows.next()) throw new SQLException("Missing upgrade timestamp result");
                previous = rows.getTimestamp(1);
            }
            if (previous == null || previous.before(completed)) {
                statement.executeUpdate("delete from YSYSSQLUPDATETIME");
                try (PreparedStatement insert = conn.prepareStatement("insert into YSYSSQLUPDATETIME (EXETIME, SQL_DATE) values (?, ?)")) {
                    insert.setTimestamp(1, new Timestamp(System.currentTimeMillis()));
                    insert.setTimestamp(2, completed);
                    insert.executeUpdate();
                }
            }
            conn.commit();
        } catch (SQLException failure) {
            try { conn.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
            throw failure;
        } finally {
            conn.setAutoCommit(original);
        }
    }

    private static String readLastUpdateTime(Connection conn) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("select max(SQL_DATE) from YSYSSQLUPDATETIME")) {
            if (rs.next()) {
                Timestamp ts = rs.getTimestamp(1);
                if (ts != null) return formatTimestamp(ts);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void ensureUpdateTables(Connection conn, String type) throws SQLException {
        executeIgnore(conn, createUpdateLogTableSql(type));
        executeIgnore(conn, createUpdateTimeTableSql(type));
    }

    private static String createUpdateLogTableSql(String type) {
        if ("mysql".equalsIgnoreCase(normalizeType(type))) {
            return "create table if not exists YSYSSQLUPDATELOG (" +
                    "ID int auto_increment primary key, " +
                    "MC0000 varchar(200) not null, " +
                    "EXETIME datetime(6) default current_timestamp(6) not null, " +
                    "MD5CODE varchar(50), " +
                    "MSG longtext)";
        }
        return "create table if not exists YSYSSQLUPDATELOG (" +
                "ID int identity(1,1) primary key, " +
                "MC0000 varchar(200) not null, " +
                "EXETIME datetime(6) default sysdate not null, " +
                "MD5CODE varchar(50), " +
                "MSG clob)";
    }

    private static String createUpdateTimeTableSql(String type) {
        if ("mysql".equalsIgnoreCase(normalizeType(type))) {
            return "create table if not exists YSYSSQLUPDATETIME (" +
                    "EXETIME datetime(6) default current_timestamp(6), " +
                    "SQL_DATE datetime(6))";
        }
        return "create table if not exists YSYSSQLUPDATETIME (" +
                "EXETIME datetime(6) default sysdate, " +
                "SQL_DATE datetime(6))";
    }

    private static void executeIgnore(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        } catch (SQLException ex) {
            String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
            if (msg.contains("already") || msg.contains("存在") || msg.contains("重复")) return;
            throw ex;
        }
    }

    private static void writeLog(Connection conn, ScriptRow row, String msg, boolean strict) throws SQLException {
        String sql = "insert into YSYSSQLUPDATELOG (MC0000, EXETIME, MD5CODE, MSG) values (?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, row.sqlName);
            ps.setTimestamp(2, new Timestamp(System.currentTimeMillis()));
            ps.setString(3, row.md5code);
            ps.setString(4, msg == null ? "" : msg);
            ps.executeUpdate();
        } catch (SQLException ex) {
            if (strict) throw ex;
            System.out.println("  warn: failed to write YSYSSQLUPDATELOG: " + ex.getMessage());
        }
    }

    private static void updateTime(Connection conn, String sqlDate) {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("delete from YSYSSQLUPDATETIME");
        } catch (Exception ignored) {
        }
        try (PreparedStatement ps = conn.prepareStatement("insert into YSYSSQLUPDATETIME (EXETIME, SQL_DATE) values (?, ?)")) {
            ps.setTimestamp(1, new Timestamp(System.currentTimeMillis()));
            ps.setTimestamp(2, parseTimestamp(sqlDate));
            ps.executeUpdate();
        } catch (Exception ex) {
            System.out.println("  warn: failed to write YSYSSQLUPDATETIME: " + ex.getMessage());
        }
    }

    private static void appendError(File file, ScriptRow row, Exception ex) {
        try (BufferedWriter bw = new BufferedWriter(new FileWriter(file, true))) {
            bw.write(row.sqlName + ":");
            bw.newLine();
            bw.write(row.sqlCon == null ? "" : row.sqlCon);
            bw.newLine();
            bw.write(ex.toString());
            bw.newLine();
        } catch (Exception ignored) {
        }
    }

    private static DbConfig readYamlConfig(String path) throws Exception {
        Yaml yaml = new Yaml();
        List<Object> docs = new ArrayList<>();
        try (FileInputStream in = new FileInputStream(path)) {
            for (Object doc : yaml.loadAll(in)) {
                if (doc != null) docs.add(doc);
            }
        }
        String active = null;
        for (Object doc : docs) {
            Object value = getPath(doc, "spring", "profiles", "active");
            if (value != null) active = String.valueOf(value);
        }

        Object selected = null;
        for (Object doc : docs) {
            Object ds = getPath(doc, "spring", "datasource");
            if (ds == null) continue;
            Object profile = getPath(doc, "spring", "profiles");
            if (active == null || profile == null || String.valueOf(profile).contains(active)) {
                selected = doc;
            }
        }
        if (selected == null && !docs.isEmpty()) selected = docs.get(0);

        DbConfig cfg = new DbConfig();
        cfg.url = stringValue(getPath(selected, "spring", "datasource", "url"));
        cfg.username = stringValue(getPath(selected, "spring", "datasource", "username"));
        cfg.password = stringValue(getPath(selected, "spring", "datasource", "password"));
        cfg.driver = stringValue(getPath(selected, "spring", "datasource", "driver-class-name"));
        cfg.type = guessType(cfg);
        return cfg;
    }

    @SuppressWarnings("unchecked")
    private static Object getPath(Object root, String... keys) {
        Object cur = root;
        for (String key : keys) {
            if (!(cur instanceof Map)) return null;
            cur = ((Map<Object, Object>) cur).get(key);
            if (cur == null) return null;
        }
        return cur;
    }

    private static String guessType(DbConfig cfg) {
        String s = (nullToEmpty(cfg.driver) + " " + nullToEmpty(cfg.url)).toLowerCase(Locale.ROOT);
        if (s.contains("dm") || s.contains("dameng")) return "dm";
        if (s.contains("mysql")) return "mysql";
        if (s.contains("kingbase") || s.contains("kb")) return "kb";
        return "dm";
    }

    private static String defaultDriver(String type) {
        if ("mysql".equalsIgnoreCase(type)) return "com.mysql.cj.jdbc.Driver";
        if ("kb".equalsIgnoreCase(type) || "kingbase".equalsIgnoreCase(type)) return "com.kingbase8.Driver";
        return "dm.jdbc.driver.DmDriver";
    }

    private static String normalizeType(String type) {
        if ("dameng".equalsIgnoreCase(type)) return "dm";
        if ("kingbase".equalsIgnoreCase(type)) return "kb";
        return type;
    }

    private static boolean isSupportedExecutionType(String type) {
        String normalized = normalizeType(type);
        return "dm".equalsIgnoreCase(normalized) || "mysql".equalsIgnoreCase(normalized);
    }

    private static String normalize(String text) {
        return text == null ? "" : text.replace("\r\n", "\n").replace("\r", "\n");
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String empty(String s) {
        return s == null ? "" : s;
    }

    private static String stringValue(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static void require(String value, String name) {
        if (isBlank(value)) throw new IllegalArgumentException("missing " + name);
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static Timestamp parseTimestamp(String text) throws ParseException {
        String s = text.trim();
        if (s.length() == 10) s += " 00:00:00";
        return Timestamp.valueOf(s);
    }

    private static String formatTimestamp(Timestamp ts) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(ts);
    }

    static class DbConfig {
        String url;
        String username;
        String password;
        String driver;
        String type;
    }

    static class ScriptRow {
        int sqlId;
        String sqlType;
        String sqlName;
        String sqlVer;
        String sqlCon;
        String sqlDate;
        String md5code;
    }

    static class Options {
        String dbPath;
        String configPath;
        String type;
        String begin;
        String end;
        String jdbcUrl;
        String username;
        String password;
        String driver;
        boolean dryRun;
        boolean continueOnError;
        boolean ignoreExistingObjectErrors;
        boolean inspect;
        boolean help;

        static Options parse(String[] args) {
            Options opt = new Options();
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                if ("--help".equals(a) || "-h".equals(a)) opt.help = true;
                else if ("--db".equals(a)) opt.dbPath = next(args, ++i, a);
                else if ("--config".equals(a)) opt.configPath = next(args, ++i, a);
                else if ("--type".equals(a)) opt.type = next(args, ++i, a);
                else if ("--begin".equals(a)) opt.begin = next(args, ++i, a);
                else if ("--end".equals(a)) opt.end = next(args, ++i, a);
                else if ("--jdbc-url".equals(a)) opt.jdbcUrl = next(args, ++i, a);
                else if ("--username".equals(a)) opt.username = next(args, ++i, a);
                else if ("--password".equals(a)) opt.password = next(args, ++i, a);
                else if ("--driver".equals(a)) opt.driver = next(args, ++i, a);
                else if ("--dry-run".equals(a)) opt.dryRun = true;
                else if ("--continue-on-error".equals(a)) opt.continueOnError = true;
                else if ("--ignore-existing-object-errors".equals(a)) opt.ignoreExistingObjectErrors = true;
                else if ("--inspect".equals(a)) opt.inspect = true;
                else throw new IllegalArgumentException("unknown arg: " + a);
            }
            return opt;
        }

        static String next(String[] args, int i, String name) {
            if (i >= args.length) throw new IllegalArgumentException("missing value for " + name);
            return args[i];
        }

        static void printHelp() {
            System.out.println("Usage:");
            System.out.println("  bin/run.sh --db /path/UpdTabSql.db --config /path/application.yml --type dm --begin \"2026-05-01 00:00:00\"");
            System.out.println();
            System.out.println("Options:");
            System.out.println("  --db <path>                         External UpdTabSql.db path. Required.");
            System.out.println("  --inspect                           Inspect UpdTabSql.db only; no target DB connection.");
            System.out.println("  --config <application.yml>          Read JDBC connection from Spring application.yml.");
            System.out.println("  --type <dm|mysql|kb|dameng|kingbase> Database type. DM execution is implemented and verified.");
            System.out.println("  --jdbc-url <url>                    Direct JDBC URL; overrides config URL.");
            System.out.println("  --username <user>                   Direct JDBC username; overrides config username.");
            System.out.println("  --password <password>               Direct JDBC password; overrides config password.");
            System.out.println("  --driver <class>                    JDBC driver class; optional.");
            System.out.println("  --begin <timestamp>                 Include scripts with Sql_Date > begin.");
            System.out.println("  --end <timestamp>                   Include scripts with Sql_Date <= end.");
            System.out.println("  --dry-run                           Print candidate scripts without executing SQL.");
            System.out.println("  --continue-on-error                 Continue after a failed script.");
            System.out.println("  --ignore-existing-object-errors     Ignore safe object/column already exists errors for retries.");
            System.out.println("  --help, -h                          Show this help.");
        }
    }
}
