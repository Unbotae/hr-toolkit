package com.hrtoolkit.console.features.database.relations;

import java.sql.*;
import java.util.*;
import java.time.Instant;
import com.hrtoolkit.console.features.database.terminal.JdbcTextReader;

/** One bounded dictionary pass; never reads business rows or invokes business code. */
final class RelationMetadata {
    static final int OBJECT_LIMIT = 5000, ROW_LIMIT = 20000, SOURCE_LIMIT = 5000, COLUMN_LIMIT = 100000;
    static final int SOURCE_CHAR_LIMIT = 8000000, OBJECT_CHAR_LIMIT = 262144, LINE_CHAR_LIMIT = 262144;
    private final int sourceCharBudget, sourceTokenBudget;
    private final long deadline = System.nanoTime() + 15000000000L;
    final Map<String, Node> objects = new LinkedHashMap<String, Node>();
    final List<Node> fields = new ArrayList<Node>();
    final List<Map<String, Object>> edges = new ArrayList<Map<String, Object>>();
    final Map<String, Source> sources = new LinkedHashMap<String, Source>();
    private final Set<List<String>> unmappedSources = new HashSet<List<String>>();
    final List<String> warnings = new ArrayList<String>();
    boolean truncated;
    boolean sourceComplete = true, nativeComplete = true, readingSource;
    long sourceCharacters;
    String snapshotAt;

    RelationMetadata() { this(Runtime.getRuntime().maxMemory()); }
    private RelationMetadata(long maxHeap) {
        sourceCharBudget = sourceBudget(maxHeap); sourceTokenBudget = tokenBudget(maxHeap);
    }

    static RelationMetadata load(Connection connection, String schema) {
        return load(connection, schema, Runtime.getRuntime().maxMemory());
    }

    static RelationMetadata load(Connection connection, String schema, long maxHeap) {
        RelationMetadata data = new RelationMetadata(maxHeap);
        data.objects(connection, schema);
        data.dependencies(connection, schema);
        data.triggers(connection, schema);
        data.columns(connection, schema);
        data.source(connection, schema);
        data.attachEvidence(schema, data.deadline);
        data.snapshotAt = Instant.now().toString();
        data.warnings.add("源码标识符命中仅为候选，不能证明执行、调用、读写或字段归属；不分析动态 SQL 字符串。");
        data.warnings.add("源码证据仅覆盖 ALL_SOURCE 中的过程、函数和触发器；不展开视图定义及跨模式依赖。元数据快照最多缓存 60 秒。");
        data.warnings.add("关系层数表示元数据依赖距离，非实际执行路径。");
        return data;
    }

    private void objects(Connection connection, String schema) {
        String sql = "SELECT A.OBJECT_ID,A.OBJECT_NAME,A.OBJECT_TYPE FROM ALL_OBJECTS A "
                + "WHERE A.OWNER=? AND A.OBJECT_TYPE IN ('TABLE','VIEW','PROCEDURE','FUNCTION','TRIGGER') "
                + "ORDER BY A.OBJECT_ID";
        try (PreparedStatement statement = prepare(connection, sql, OBJECT_LIMIT + 1, schema);
             ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                if (expired()) break;
                if (objects.size() >= OBJECT_LIMIT) { partial("对象读取达到 5000 个上限，未覆盖其余对象。"); break; }
                String id = "object:" + rows.getString(1);
                objects.put(id, new Node(id, rows.getString(2), rows.getString(3), null));
            }
        } catch (SQLException e) { partial("无法完整读取对象字典，请检查元数据权限或查询超时。"); }
    }

    private void dependencies(Connection connection, String schema) {
        String sql = "SELECT D.ID,D.REFED_ID FROM SYS.SYSDEPENDENCIES D "
                + "JOIN SYS.SYSOBJECTS O ON O.ID=D.ID "
                + "JOIN ALL_OBJECTS A ON A.OBJECT_ID=O.ID "
                + "JOIN SYS.SYSOBJECTS R ON R.ID=D.REFED_ID "
                + "JOIN ALL_OBJECTS B ON B.OBJECT_ID=R.ID WHERE A.OWNER=? AND B.OWNER=? "
                + "ORDER BY D.ID,D.REFED_ID";
        Set<String> seen = new HashSet<String>();
        try (PreparedStatement statement = prepare(connection, sql, ROW_LIMIT + 1, schema, schema);
             ResultSet rows = statement.executeQuery()) {
            int count = 0;
            while (rows.next()) {
                if (expired()) break;
                if (++count > ROW_LIMIT) { partial("原生依赖读取达到 20000 行上限，未覆盖其余依赖。"); break; }
                String source = "object:" + rows.getString(1), target = "object:" + rows.getString(2);
                if (objects.containsKey(source) && objects.containsKey(target) && seen.add(source + ":" + target))
                    edges.add(edge(source, target, "DEPENDENCY", "SYS.SYSDEPENDENCIES", "", null, "resolved"));
            }
        } catch (SQLException e) {
            // DM -5504 is returned for SYS catalog access with a normal application account.
            if (e.getErrorCode() == -5504 && !expired()) accessibleDependencies(connection, schema, seen);
            else partial("无法完整读取原生依赖字典，请检查元数据权限或查询超时。");
        }
    }

    private void accessibleDependencies(Connection connection, String schema, Set<String> seen) {
        String sql = "SELECT NAME,TYPE,REFERENCED_NAME,REFERENCED_TYPE FROM ALL_DEPENDENCIES "
                + "WHERE OWNER=? AND REFERENCED_OWNER=? ORDER BY NAME,TYPE,REFERENCED_NAME,REFERENCED_TYPE";
        Map<List<String>, Node> byNameAndType = new HashMap<>();
        for (Node node : objects.values()) {
            List<String> key = Arrays.asList(node.name, node.type);
            // A name and type may only be used when they identify one loaded object.
            byNameAndType.put(key, byNameAndType.containsKey(key) ? null : node);
        }
        try (PreparedStatement statement = prepare(connection, sql, ROW_LIMIT + 1, schema, schema);
             ResultSet rows = statement.executeQuery()) {
            int count = 0;
            while (rows.next()) {
                if (expired()) break;
                if (++count > ROW_LIMIT) { partial("原生依赖读取达到 20000 行上限，未覆盖其余依赖。"); break; }
                Node source = byNameAndType.get(Arrays.asList(rows.getString(1), rows.getString(2)));
                Node target = byNameAndType.get(Arrays.asList(rows.getString(3), rows.getString(4)));
                if (source != null && target != null && seen.add(source.id + ":" + target.id))
                    edges.add(edge(source.id, target.id, "DEPENDENCY", "ALL_DEPENDENCIES", "", null, "resolved"));
            }
        } catch (SQLException denied) { partial("无法完整读取原生依赖字典，请检查元数据权限或查询超时。"); }
    }

    private void columns(Connection connection, String schema) {
        String sql = "SELECT TABLE_NAME,COLUMN_NAME FROM ALL_TAB_COLUMNS WHERE OWNER=? ORDER BY TABLE_NAME,COLUMN_ID";
        Map<String, Node> tables = new HashMap<String, Node>();
        for (Node node : objects.values()) if (node.table()) tables.put(node.name, node);
        try (PreparedStatement statement = prepare(connection, sql, COLUMN_LIMIT + 1, schema);
             ResultSet rows = statement.executeQuery()) {
            int count = 0;
            while (rows.next()) {
                if (expired()) break;
                if (++count > COLUMN_LIMIT) { partial("字段字典读取达到 100000 行上限，未覆盖其余字段。"); break; }
                Node table = tables.get(rows.getString(1));
                String column = rows.getString(2);
                if (table != null) fields.add(new Node(table.id + ":column:" + column,
                        table.name + "." + column, "COLUMN", table));
            }
        } catch (SQLException e) { partial("无法完整读取字段字典，请检查元数据权限或查询超时。"); }
    }

    private void triggers(Connection connection, String schema) {
        String sql = "SELECT TRIGGER_NAME,TABLE_NAME,TRIGGERING_EVENT,STATUS,TRIGGERING_TYPE FROM ALL_TRIGGERS WHERE OWNER=? AND TABLE_OWNER=? "
                + "AND BASE_OBJECT_TYPE IN ('TABLE','VIEW') ORDER BY TRIGGER_NAME";
        Map<String, Node> triggers = new HashMap<String, Node>(), tables = new HashMap<String, Node>();
        for (Node node : objects.values()) {
            if ("TRIGGER".equals(node.type)) triggers.put(node.name, node);
            if (node.table()) tables.put(node.name, node);
        }
        Set<String> existing = new HashSet<String>();
        for (Map<String, Object> edge : edges) existing.add(edge.get("source") + "|" + edge.get("target") + "|" + edge.get("kind"));
        try (PreparedStatement statement = prepare(connection, sql, ROW_LIMIT + 1, schema, schema);
             ResultSet rows = statement.executeQuery()) {
            int count = 0;
            while (rows.next()) {
                if (expired()) break;
                if (++count > ROW_LIMIT || edges.size() >= ROW_LIMIT) { partial("触发器挂接关系达到读取上限，未完整覆盖。"); break; }
                Node source = triggers.get(rows.getString(1)), target = tables.get(rows.getString(2));
                if (source != null && target != null && existing.add(source.id + "|" + target.id + "|TRIGGER_ATTACHMENT")) {
                    Map<String, Object> edge = edge(source.id, target.id, "TRIGGER_ATTACHMENT", "ALL_TRIGGERS", "", null, "configured");
                    edge.put("triggerEvent", rows.getString(3)); edge.put("triggerStatus", rows.getString(4));
                    edge.put("triggerTiming", rows.getString(5)); edges.add(edge);
                }
            }
        } catch (SQLException e) { partial("无法完整读取触发器挂接字典，请检查元数据权限或查询超时。"); }
    }

    static Map<String, Object> objectSource(Connection connection, String schema, long objectId) throws SQLException {
        String sql = "SELECT S.TEXT FROM ALL_OBJECTS A JOIN ALL_SOURCE S ON S.OWNER=A.OWNER AND S.NAME=A.OBJECT_NAME "
                + "AND (S.TYPE=A.OBJECT_TYPE OR (S.TYPE='TRIG' AND A.OBJECT_TYPE='TRIGGER') "
                + "OR (S.TYPE='PROC' AND A.OBJECT_TYPE IN ('PROCEDURE','FUNCTION'))) "
                + "WHERE A.OWNER=? AND A.OBJECT_ID=? AND A.OBJECT_TYPE IN ('PROCEDURE','FUNCTION','TRIGGER') ORDER BY S.LINE";
        StringBuilder source = new StringBuilder();
        boolean truncated = false;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setLong(2, objectId);
            statement.setQueryTimeout(10);
            statement.setMaxRows(ROW_LIMIT + 1);
            try (ResultSet rows = statement.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    int remaining = OBJECT_CHAR_LIMIT - source.length();
                    if (++count > ROW_LIMIT || remaining <= 0) { truncated = true; break; }
                    String line = JdbcTextReader.read(rows, 1, remaining + 1);
                    if (line == null) continue;
                    if (source.length() > 0 && source.charAt(source.length() - 1) != '\n') {
                        source.append('\n'); remaining--;
                    }
                    source.append(line, 0, Math.min(remaining, line.length()));
                    if (line.length() > remaining) { truncated = true; break; }
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("source", source.toString());
        result.put("truncated", truncated);
        return result;
    }

    private void source(Connection connection, String schema) {
        readingSource = true;
        if (sourceCharBudget == 0) {
            partial("最大堆内存不足 32 MiB，未读取源码；原生依赖仍可查看。"); readingSource = false; return;
        }
        String sql = "SELECT NAME,TYPE,LINE,TEXT FROM ALL_SOURCE WHERE OWNER=? "
                + "AND TYPE IN ('PROC','PROCEDURE','FUNCTION','TRIG','TRIGGER') ORDER BY NAME,TYPE,LINE";
        Map<String, List<Node>> byName = new HashMap<String, List<Node>>();
        for (Node node : objects.values()) if (!node.table()) {
            List<Node> named = byName.get(node.name);
            if (named == null) { named = new ArrayList<Node>(); byName.put(node.name, named); }
            named.add(node);
        }
        Set<String> coverage = new HashSet<String>();
        try (PreparedStatement statement = prepare(connection, sql, ROW_LIMIT + 1, schema);
             ResultSet rows = statement.executeQuery()) {
            int count = 0;
            while (rows.next()) {
                if (expired()) break;
                if (++count > ROW_LIMIT) { partial("源码读取达到 20000 行上限，未覆盖其余源码。"); break; }
                String name = rows.getString(1), type = rows.getString(2), key = name + ":" + type;
                if (!coverage.contains(key) && coverage.size() >= SOURCE_LIMIT) {
                    partial("源码读取达到 5000 个对象上限，未覆盖其余源码。"); break;
                }
                coverage.add(key);
                List<Node> named = byName.get(name);
                if (named == null) { unmappedSources.add(Arrays.asList(name, type)); continue; }
                Node owner = null;
                for (Node node : named) if (sourceTypeMatches(node.type, type)) {
                    if (owner != null) { owner = null; break; }
                    owner = node;
                }
                if (owner == null) { unmappedSources.add(Arrays.asList(name, type)); continue; }
                Source source = sources.get(owner.id);
                if (source == null) { source = new Source(owner); sources.put(owner.id, source); }
                int remaining = Math.min(OBJECT_CHAR_LIMIT - source.characters,
                        (int) (sourceCharBudget - sourceCharacters));
                int limit = Math.min(LINE_CHAR_LIMIT, remaining);
                String text = JdbcTextReader.read(rows, 4, limit + 1);
                if (text == null) continue;
                if (text.length() > limit) {
                    partial("源码达到单行 262144、单对象 262144 或固定总字符预算 " + sourceCharBudget + "，证据不完整。");
                    text = text.substring(0, limit);
                }
                sourceCharacters += text.length(); source.characters += text.length();
                source.append(rows.getInt(3), text);
                if (sourceCharacters >= sourceCharBudget) {
                    if (rows.next()) partial("源码总量达到固定 " + sourceCharBudget + " 字符上限，未覆盖其余源码。");
                    break;
                }
            }
        } catch (SQLException e) { partial("无法完整读取源码字典，请检查元数据权限或查询超时。"); }
        if (!unmappedSources.isEmpty()) partial("有 " + unmappedSources.size()
                + " 个可访问源码对象不在已加载对象字典中或类型无法唯一匹配；源码证据覆盖不完整，未推断为可见业务对象。");
        Iterator<Source> iterator = sources.values().iterator();
        int indexedTokens = 0;
        while (iterator.hasNext()) {
            Source source = iterator.next();
            if (expired()) break;
            source.scan(sourceTokenBudget - indexedTokens, deadline);
            indexedTokens += source.scanned.tokens.size();
            if (!source.scanned.complete) {
                if (source.scanned.tokenLimited) partial("源码索引达到固定 " + sourceTokenBudget + " 个 token 总预算，部分源码未完整索引。");
                else partial("源码标识符扫描达到元数据时间预算，部分源码未完整索引。");
            }
        }
        readingSource = false;
    }

    static int sourceBudget(long maxHeap) {
        return maxHeap < 32L * 1024 * 1024 ? 0 : (int) Math.min(SOURCE_CHAR_LIMIT, maxHeap / 48);
    }

    static int tokenBudget(long maxHeap) {
        // Fixed per snapshot so unreclaimed garbage cannot change normal refresh coverage.
        return maxHeap < 32L * 1024 * 1024 ? 0 : (int) Math.min(Integer.MAX_VALUE, maxHeap / 768);
    }

    Map<String, Object> coverage() {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("objects", objects.size()); result.put("columns", fields.size()); result.put("sources", sources.size());
        result.put("sourceCharacters", sourceCharacters); result.put("sourceComplete", sourceComplete);
        result.put("unmappedSources", unmappedSources.size());
        result.put("nativeComplete", nativeComplete); return result;
    }

    void attachEvidence(String schema, long deadline) {
        try {
            for (Map<String, Object> edge : edges) {
                SqlIdentifiers.checkBudget(deadline);
                Source source = sources.get(edge.get("source")); Node target = objects.get(edge.get("target"));
                if (source == null || source.scanned == null || target == null) continue;
                SqlIdentifiers.Token token = source.scanned.match(target.name, schema, false, deadline);
                if (token != null) { edge.put("code", source.scanned.code(token)); edge.put("line", source.lineAt(token.offset)); }
            }
        } catch (SqlIdentifiers.BudgetExceeded exhausted) {
            truncated = true; sourceComplete = false;
            warnings.add("源码证据附加达到元数据时间预算，部分原生关系没有源码片段。");
        }
    }

    private static boolean sourceTypeMatches(String object, String source) {
        return object.equals(source) || ("PROC".equals(source) && ("FUNCTION".equals(object) || "PROCEDURE".equals(object)))
                || ("TRIG".equals(source) && "TRIGGER".equals(object));
    }

    private PreparedStatement prepare(Connection connection, String sql, int rows, String... values) throws SQLException {
        if (expired()) throw new SQLTimeoutException();
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            int seconds = (int) Math.max(1L, Math.min(5L, (deadline - System.nanoTime()) / 1000000000L));
            statement.setQueryTimeout(seconds); statement.setMaxRows(rows);
            for (int i = 0; i < values.length; i++) statement.setString(i + 1, values[i]);
            return statement;
        } catch (SQLException e) { statement.close(); throw e; }
    }

    private boolean expired() {
        if (System.nanoTime() < deadline) return false;
        partial("元数据读取已达到 15 秒总预算，结果覆盖不完整。"); return true;
    }

    void partial(String warning) {
        truncated = true;
        if (readingSource) sourceComplete = false; else nativeComplete = false;
        if (!warnings.contains(warning)) warnings.add(warning);
    }

    static Map<String, Object> edge(String source, String target, String kind, String evidence, String code, Integer line, String confidence) {
        Map<String, Object> edge = new LinkedHashMap<String, Object>();
        edge.put("source", source); edge.put("target", target); edge.put("kind", kind); edge.put("evidence", evidence);
        edge.put("code", code); edge.put("line", line); edge.put("confidence", confidence);
        return edge;
    }

    static final class Node {
        final String id, name, type;
        final Node table;
        Node(String id, String name, String type, Node table) { this.id = id; this.name = name; this.type = type; this.table = table; }
        boolean table() { return "TABLE".equals(type) || "VIEW".equals(type); }
        Map<String, Object> view() {
            Map<String, Object> view = new LinkedHashMap<String, Object>();
            view.put("id", id); view.put("name", name); view.put("type", type); return view;
        }
    }

    static final class Source {
        final Node owner;
        private StringBuilder text = new StringBuilder();
        private int[] offsets = new int[16], lines = new int[16];
        private int size;
        int characters;
        SqlIdentifiers scanned;
        Source(Node owner) { this.owner = owner; }
        void append(int firstLine, String value) {
            int line = firstLine;
            addLine(text.length(), line);
            for (int i = 0; i < value.length(); i++) if (value.charAt(i) == '\n') addLine(text.length() + i + 1, ++line);
            text.append(value);
            if (!value.endsWith("\n")) text.append('\n');
        }
        private void addLine(int offset, int line) {
            if (size > 0 && offsets[size - 1] == offset) { lines[size - 1] = line; return; }
            if (size == offsets.length) { offsets = Arrays.copyOf(offsets, size * 2); lines = Arrays.copyOf(lines, size * 2); }
            offsets[size] = offset; lines[size++] = line;
        }
        int lineAt(int offset) {
            int index = Arrays.binarySearch(offsets, 0, size, offset);
            if (index < 0) index = -index - 2;
            return index < 0 ? 1 : lines[index];
        }
        void scan() { scan(Integer.MAX_VALUE, System.nanoTime() + 5000000000L); }
        void scan(int tokenLimit, long deadline) {
            scanned = new SqlIdentifiers(text.toString(), tokenLimit, deadline);
            text = null;
        }
    }
}
