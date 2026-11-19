package com.hrtoolkit.console.features.database.relations;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static com.hrtoolkit.console.features.database.relations.RelationMetadata.edge;

/** Reads catalog evidence scoped to a single exact MySQL database. */
final class MysqlRelationMetadata {
    private static final String TABLES = "SELECT TABLE_NAME,TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES "
            + "WHERE BINARY TABLE_SCHEMA=BINARY ? AND TABLE_TYPE IN ('BASE TABLE','VIEW') ORDER BY BINARY TABLE_NAME";
    private static final String COLUMNS = "SELECT TABLE_NAME,COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS "
            + "WHERE BINARY TABLE_SCHEMA=BINARY ? ORDER BY BINARY TABLE_NAME,ORDINAL_POSITION";
    private static final String FOREIGN_KEYS =
            "SELECT k.TABLE_NAME,k.COLUMN_NAME,k.REFERENCED_TABLE_NAME,k.REFERENCED_COLUMN_NAME,c.UPDATE_RULE,k.CONSTRAINT_NAME "
            + "FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE k JOIN INFORMATION_SCHEMA.REFERENTIAL_CONSTRAINTS c "
            + "ON BINARY c.CONSTRAINT_SCHEMA=BINARY k.CONSTRAINT_SCHEMA AND BINARY c.CONSTRAINT_NAME=BINARY k.CONSTRAINT_NAME "
            + "AND BINARY c.TABLE_NAME=BINARY k.TABLE_NAME WHERE BINARY k.TABLE_SCHEMA=BINARY ? "
            + "AND BINARY k.REFERENCED_TABLE_SCHEMA=BINARY ? ORDER BY BINARY k.TABLE_NAME,BINARY k.CONSTRAINT_NAME,k.ORDINAL_POSITION";
    private static final String VIEW_USAGE = "SELECT VIEW_NAME,TABLE_NAME FROM INFORMATION_SCHEMA.VIEW_TABLE_USAGE "
            + "WHERE BINARY VIEW_SCHEMA=BINARY ? AND BINARY TABLE_SCHEMA=BINARY ? ORDER BY BINARY VIEW_NAME,BINARY TABLE_NAME";
    private static final String TRIGGERS = "SELECT TRIGGER_NAME,EVENT_OBJECT_TABLE,EVENT_MANIPULATION,ACTION_TIMING "
            + "FROM INFORMATION_SCHEMA.TRIGGERS WHERE BINARY TRIGGER_SCHEMA=BINARY ? "
            + "AND BINARY EVENT_OBJECT_SCHEMA=BINARY ? ORDER BY BINARY TRIGGER_NAME";

    private final RelationMetadata data = new RelationMetadata();
    private final Map<String, RelationMetadata.Node> tables = new HashMap<>();
    private final Map<String, RelationMetadata.Node> columns = new HashMap<>();
    private final Set<String> relations = new HashSet<>();
    private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    private final Connection connection;
    private final String schema;
    private final BooleanSupplier eligible;

    private MysqlRelationMetadata(Connection connection, String schema, BooleanSupplier eligible) {
        this.connection = connection;
        this.schema = schema;
        this.eligible = eligible;
    }

    static RelationMetadata read(Connection connection, String schema, boolean impact, BooleanSupplier eligible, MysqlRelationSource source) {
        return new MysqlRelationMetadata(connection, schema, eligible).read(impact, source);
    }

    private RelationMetadata read(boolean impact, MysqlRelationSource source) {
        load(TABLES, 1, RelationMetadata.OBJECT_LIMIT, "表和视图", row -> {
            String name = row.getString(1);
            String type = "VIEW".equals(row.getString(2)) ? "VIEW" : "TABLE";
            RelationMetadata.Node node = addObject(name, type);
            if (node != null) tables.put(name, node);
        });
        load(COLUMNS, 1, RelationMetadata.COLUMN_LIMIT, "字段", row -> {
            RelationMetadata.Node table = tables.get(row.getString(1));
            if (table == null) return;
            String column = row.getString(2);
            String id = fieldId(table.name, column);
            RelationMetadata.Node node = new RelationMetadata.Node(id, table.name + "." + column, "COLUMN", table);
            columns.put(id, node);
            data.fields.add(node);
        });
        Map<List<String>, List<FieldMapping>> setNullConstraints = new LinkedHashMap<>();
        load(FOREIGN_KEYS, 2, RelationMetadata.ROW_LIMIT, "外键", row -> {
            RelationMetadata.Node child = columns.get(fieldId(row.getString(1), row.getString(2)));
            RelationMetadata.Node parent = columns.get(fieldId(row.getString(3), row.getString(4)));
            if (child == null || parent == null) return;
            String update = row.getString(5);
            if (impact) {
                if ("CASCADE".equals(update)) {
                    addRelation(parent, child, "FOREIGN_KEY_UPDATE", "外键 ON UPDATE CASCADE");
                } else if ("SET NULL".equals(update)) {
                    List<String> constraint = Arrays.asList(child.table.name, row.getString(6));
                    setNullConstraints.computeIfAbsent(constraint, key -> new ArrayList<>()).add(new FieldMapping(parent, child));
                }
            } else {
                addRelation(child, parent, "FOREIGN_KEY", "外键 ON UPDATE " + update);
                addRelation(child.table, parent.table, "FOREIGN_KEY", "外键 ON UPDATE " + update);
            }
        });
        addSetNullEdges(setNullConstraints);
        if (!impact) {
            load(VIEW_USAGE, 2, RelationMetadata.ROW_LIMIT, "视图引用", row ->
                    addRelation(tables.get(row.getString(1)), tables.get(row.getString(2)), "VIEW_REFERENCE", "VIEW_TABLE_USAGE"));
            load(TRIGGERS, 2, RelationMetadata.ROW_LIMIT, "触发器挂接", row ->
                    addRelation(addObject(row.getString(1), "TRIGGER"), tables.get(row.getString(2)),
                            "TRIGGER_ATTACHMENT", row.getString(4) + " " + row.getString(3)));
            if (source != null) loadSourceObjects(source);
        }
        checkEligibility();
        data.sourceComplete = false;
        data.warnings.add(impact
                ? "MySQL 字段影响仅展示该库外键 ON UPDATE CASCADE 或 SET NULL 的直接字段关系；例程、触发器源码及应用 SQL 未展开。"
                : "MySQL 关系覆盖当前账号可见的库内外键、视图和触发器挂接；本次未读取对象源码。");
        data.snapshotAt = Instant.now().toString();
        return data;
    }

    private void loadSourceObjects(MysqlRelationSource source) {
        checkEligibility();
        if (System.nanoTime() >= deadline) {
            data.partial("MySQL 源码对象清单达到读取时间上限。");
            return;
        }
        List<String[]> found = new ArrayList<>();
        try {
            if (!source.list(connection, RelationMetadata.OBJECT_LIMIT, deadline, eligible,
                    (name, type, table, event, timing) -> found.add(new String[]{name, type, table, event, timing}))) {
                data.partial("MySQL 源码对象清单达到时间或条目上限。");
            }
        } catch (SQLException failure) {
            if (failure instanceof SQLTimeoutException || failure instanceof SQLRecoverableException
                    || (failure.getSQLState() != null && failure.getSQLState().startsWith("08"))) {
                throw new MetadataReadInterrupted(failure);
            }
            data.partial("MySQL 源码接口未返回对象清单，请检查 DBA 配置和读取权限。");
            return;
        }
        for (String[] object : found) {
            checkEligibility();
            RelationMetadata.Node node = addObject(object[0], object[1]);
            if (node == null) continue;
            node.sourceAvailable = true;
            if ("TRIGGER".equals(object[1])) {
                addRelation(node, tables.get(object[2]), "TRIGGER_ATTACHMENT", object[4] + " " + object[3]);
            }
        }
    }
    private void addSetNullEdges(Map<List<String>, List<FieldMapping>> constraints) {
        for (List<FieldMapping> constraint : constraints.values()) {
            // MySQL sets every column of a composite child key to NULL whenever a referenced key changes.
            for (FieldMapping changed : constraint) {
                for (FieldMapping cleared : constraint) {
                    checkEligibility();
                    if (data.edges.size() >= RelationMetadata.ROW_LIMIT || System.nanoTime() >= deadline) {
                        data.partial("MySQL 外键影响达到读取上限，结果覆盖不完整。");
                        return;
                    }
                    addRelation(changed.parent, cleared.child, "FOREIGN_KEY_UPDATE", "外键 ON UPDATE SET NULL");
                }
            }
        }
    }

    private static final class FieldMapping {
        final RelationMetadata.Node parent;
        final RelationMetadata.Node child;

        FieldMapping(RelationMetadata.Node parent, RelationMetadata.Node child) {
            this.parent = parent;
            this.child = child;
        }
    }

    private RelationMetadata.Node addObject(String name, String type) {
        String id = type + ":" + name;
        RelationMetadata.Node existing = data.objects.get(id);
        if (existing != null) return existing;
        if (data.objects.size() >= RelationMetadata.OBJECT_LIMIT) {
            data.partial("MySQL 对象达到读取上限，结果覆盖不完整。");
            return null;
        }
        RelationMetadata.Node node = new RelationMetadata.Node(id, name, type, null);
        data.objects.put(node.id, node);
        return node;
    }

    private void addRelation(RelationMetadata.Node from, RelationMetadata.Node to, String kind, String evidence) {
        if (from == null || to == null) return;
        if (data.edges.size() >= RelationMetadata.ROW_LIMIT) {
            data.partial("MySQL 关系达到读取上限，结果覆盖不完整。");
            return;
        }
        String key = from.id.length() + ":" + from.id + to.id.length() + ":" + to.id + kind + evidence;
        if (relations.add(key)) data.edges.add(edge(from.id, to.id, kind, evidence, "", null, "resolved"));
    }

    private static String fieldId(String table, String name) {
        return "COLUMN:" + table.length() + ":" + table + name;
    }

    private void load(String sql, int bindings, int limit, String category, RowReader reader) {
        checkEligibility();
        if (System.nanoTime() >= deadline) {
            data.partial("MySQL 字典读取达到时间上限，结果覆盖不完整。");
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 1; index <= bindings; index++) statement.setString(index, schema);
            statement.setMaxRows(limit + 1);
            statement.setQueryTimeout((int) Math.max(1, Math.min(5, TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime()))));
            checkEligibility();
            try (ResultSet rows = statement.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    checkEligibility();
                    if (++count > limit || System.nanoTime() >= deadline) {
                        data.partial("MySQL " + category + "达到读取上限，结果覆盖不完整。");
                        break;
                    }
                    reader.read(rows);
                }
            }
        } catch (SQLException unavailable) {
            boolean interrupted = unavailable instanceof SQLTimeoutException || unavailable instanceof SQLRecoverableException
                    || (unavailable.getSQLState() != null && unavailable.getSQLState().startsWith("08"));
            if (interrupted) throw new MetadataReadInterrupted(unavailable);
            data.partial("MySQL " + category + "字典未完整读取，请检查版本和元数据权限。");
        }
    }

    private void checkEligibility() {
        if (Thread.currentThread().isInterrupted() || !eligible.getAsBoolean()) {
            throw new RelationMetadata.AuthorizationExpired();
        }
    }

    @FunctionalInterface
    private interface RowReader {
        void read(ResultSet row) throws SQLException;
    }

    static final class MetadataReadInterrupted extends RuntimeException {
        MetadataReadInterrupted(SQLException cause) {
            super(cause);
        }
    }
}
