package com.hrtoolkit.console.features.database.relations;

import java.sql.*;
import java.util.*;

/** One bounded dictionary pass; never reads business rows or invokes business code. */
final class RelationMetadata {
    static final int OBJECT_LIMIT = 5000, ROW_LIMIT = 20000, SOURCE_LIMIT = 500, COLUMN_LIMIT = 100000;
    private final long deadline = System.nanoTime() + 15000000000L;
    final Map<String, Node> objects = new LinkedHashMap<String, Node>();
    final List<Node> fields = new ArrayList<Node>();
    final List<Map<String, Object>> edges = new ArrayList<Map<String, Object>>();
    final Map<String, Source> sources = new LinkedHashMap<String, Source>();
    final List<String> warnings = new ArrayList<String>();
    boolean truncated;

    static RelationMetadata load(Connection connection, String schema) {
        RelationMetadata data = new RelationMetadata();
        data.objects(connection, schema);
        data.dependencies(connection, schema);
        data.triggers(connection, schema);
        data.columns(connection, schema);
        data.source(connection, schema);
        data.warnings.add("源码标识符命中仅为候选，不能证明执行、调用、读写或字段归属；不分析动态 SQL 字符串。");
        data.warnings.add("源码证据仅覆盖 ALL_SOURCE 中的过程、函数和触发器；不展开视图定义及跨模式依赖。元数据快照最多缓存 60 秒。");
        data.warnings.add("关系包含直接及间接依赖，非实际执行路径。");
        return data;
    }

    private void objects(Connection connection, String schema) {
        String sql = "SELECT A.OBJECT_ID,A.OBJECT_NAME,A.OBJECT_TYPE FROM ALL_OBJECTS A "
                + "JOIN SYS.SYSOBJECTS O ON O.ID=A.OBJECT_ID "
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
        } catch (SQLException e) { partial("无法完整读取原生依赖字典，请检查元数据权限或查询超时。"); }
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
        String sql = "SELECT TRIGGER_NAME,TABLE_NAME FROM ALL_TRIGGERS WHERE OWNER=? AND TABLE_OWNER=? "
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
                if (source != null && target != null && existing.add(source.id + "|" + target.id + "|TRIGGER_ATTACHMENT"))
                    edges.add(edge(source.id, target.id, "TRIGGER_ATTACHMENT", "ALL_TRIGGERS", "", null, "configured"));
            }
        } catch (SQLException e) { partial("无法完整读取触发器挂接字典，请检查元数据权限或查询超时。"); }
    }

    private void source(Connection connection, String schema) {
        String sql = "SELECT NAME,TYPE,LINE,SUBSTR(TEXT,1,4000) FROM ALL_SOURCE WHERE OWNER=? "
                + "AND TYPE IN ('PROC','PROCEDURE','FUNCTION','TRIG','TRIGGER') ORDER BY NAME,TYPE,LINE";
        Map<String, List<Node>> byName = new HashMap<String, List<Node>>();
        for (Node node : objects.values()) if (!node.table()) {
            List<Node> named = byName.get(node.name);
            if (named == null) { named = new ArrayList<Node>(); byName.put(node.name, named); }
            named.add(node);
        }
        Set<String> coverage = new HashSet<String>();
        int chars = 0;
        try (PreparedStatement statement = prepare(connection, sql, ROW_LIMIT + 1, schema);
             ResultSet rows = statement.executeQuery()) {
            int count = 0;
            while (rows.next()) {
                if (expired()) break;
                if (++count > ROW_LIMIT) { partial("源码读取达到 20000 行上限，未覆盖其余源码。"); break; }
                String name = rows.getString(1), type = rows.getString(2), key = name + ":" + type;
                if (!coverage.contains(key) && coverage.size() >= SOURCE_LIMIT) {
                    partial("源码读取达到 500 个对象上限，未覆盖其余源码。"); break;
                }
                coverage.add(key);
                List<Node> named = byName.get(name);
                if (named == null) continue;
                Node owner = null;
                for (Node node : named) if (sourceTypeMatches(node.type, type)) {
                    if (owner != null) { owner = null; break; }
                    owner = node;
                }
                if (owner == null) continue;
                String text = rows.getString(4);
                if (text == null) continue;
                if (text.length() >= 4000) partial("源码单行达到 4000 字符上限，该行可能不完整。");
                if ((chars += text.length()) > 2000000) { partial("源码总量达到 200 万字符上限，未覆盖其余源码。"); break; }
                Source source = sources.get(owner.id);
                if (source == null) { source = new Source(owner); sources.put(owner.id, source); }
                if (source.text.length() + text.length() > 64000) { partial("单个对象源码达到 64000 字符上限，该对象证据不完整。"); continue; }
                source.append(rows.getInt(3), text);
            }
        } catch (SQLException e) { partial("无法完整读取源码字典，请检查元数据权限或查询超时。"); }
        Iterator<Source> iterator = sources.values().iterator();
        while (iterator.hasNext()) {
            Source source = iterator.next();
            if (expired()) iterator.remove(); else source.scan();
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

    void partial(String warning) { truncated = true; if (!warnings.contains(warning)) warnings.add(warning); }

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
        final StringBuilder text = new StringBuilder();
        final List<Integer> nativeLines = new ArrayList<Integer>();
        SqlIdentifiers scanned;
        Source(Node owner) { this.owner = owner; }
        void append(int firstLine, String value) {
            int line = firstLine;
            for (int i = 0; i < value.length(); i++) { nativeLines.add(line); if (value.charAt(i) == '\n') line++; }
            text.append(value);
            if (!value.endsWith("\n")) { text.append('\n'); nativeLines.add(line); }
        }
        void scan() { scanned = new SqlIdentifiers(text.toString()); }
    }
}
