package com.hrtoolkit.console.features.database.terminal;

import java.util.ArrayList;
import java.util.List;

public final class DatabaseObjectTreeView {
    private final String schema;
    private final List<Group> groups;
    private final String polledAt;
    public DatabaseObjectTreeView(String schema, List<Group> groups, String polledAt) {
        this.schema = schema; this.groups = groups == null ? new ArrayList<Group>() : groups; this.polledAt = polledAt;
    }
    public String getSchema() { return schema; }
    public List<Group> getGroups() { return groups; }
    public String getPolledAt() { return polledAt; }

    public static final class Group {
        private final String key, label, error;
        private final List<Item> items;
        public Group(String key, String label, List<Item> items, String error) {
            this.key = key; this.label = label; this.items = items == null ? new ArrayList<Item>() : items; this.error = error;
        }
        public String getKey() { return key; }
        public String getLabel() { return label; }
        public List<Item> getItems() { return items; }
        public String getError() { return error; }
    }
    public static final class Item {
        private final String kind, name, previewSql, exportSql;
        public Item(String kind, String name, String previewSql, String exportSql) { this.kind = kind; this.name = name; this.previewSql = previewSql; this.exportSql = exportSql; }
        public String getKind() { return kind; }
        public String getName() { return name; }
        public String getPreviewSql() { return previewSql; }
        public String getExportSql() { return exportSql; }
    }
}
