package com.hrtoolkit.console.features.database.relations;

import java.util.*;

/** Bounded lexical candidates and shortest-hop projection, never an execution graph. */
final class RelationGraph {
    private RelationGraph() { }

    static void expand(RelationMetadata data, Map<String, RelationMetadata.Node> all, RelationMetadata.Node root,
                       String schema, String mode, int depth, boolean candidates,
                       List<Map<String, Object>> nodes, List<Map<String, Object>> edges,
                       List<String> warnings, Map<String, Object> result) {
        List<Map<String, Object>> available = new ArrayList<Map<String, Object>>(data.edges);
        if (candidates) {
            try { candidates(data, schema, available, warnings, result); }
            catch (SqlIdentifiers.BudgetExceeded exhausted) { partial(warnings, result); }
        }
        available.sort(Comparator.comparing((Map<String, Object> e) -> e.get("source").toString())
                .thenComparing(e -> e.get("target").toString()).thenComparing(e -> e.get("kind").toString()));
        Map<String, List<String>> adjacent = new HashMap<String, List<String>>();
        for (Map<String, Object> edge : available) {
            String source = (String) edge.get("source"), target = (String) edge.get("target");
            if (!"upstream".equals(mode)) adjacent.computeIfAbsent(source, k -> new ArrayList<String>()).add(target);
            if (!"downstream".equals(mode)) adjacent.computeIfAbsent(target, k -> new ArrayList<String>()).add(source);
        }
        for (List<String> ids : adjacent.values()) Collections.sort(ids);
        Map<String, Integer> distance = new LinkedHashMap<String, Integer>(); distance.put(root.id, 0);
        Deque<String> queue = new ArrayDeque<String>(); queue.add(root.id);
        while (!queue.isEmpty()) {
            String current = queue.removeFirst(); int level = distance.get(current);
            if (level >= depth) continue;
            for (String next : adjacent.getOrDefault(current, Collections.<String>emptyList())) {
                if (distance.containsKey(next) || !all.containsKey(next)) continue;
                if (distance.size() >= RelationMetadata.OBJECT_LIMIT) { partial(warnings, result); continue; }
                distance.put(next, level + 1); queue.addLast(next);
            }
        }
        for (Map.Entry<String, Integer> entry : distance.entrySet()) {
            Map<String, Object> node = all.get(entry.getKey()).view();
            node.put("distance", entry.getValue()); node.put("root", root.id.equals(entry.getKey())); nodes.add(node);
        }
        // A reached endpoint alone does not make an edge direct in the requested direction.
        for (Map<String, Object> edge : available) {
            if (!distance.containsKey(edge.get("source")) || !distance.containsKey(edge.get("target"))) continue;
            int sourceDistance = distance.get(edge.get("source")), targetDistance = distance.get(edge.get("target"));
            int hop = 1 + ("upstream".equals(mode) ? targetDistance
                    : "downstream".equals(mode) ? sourceDistance : Math.min(sourceDistance, targetDistance));
            if (hop > depth) continue;
            if (edges.size() >= RelationMetadata.ROW_LIMIT) { partial(warnings, result); break; }
            Map<String, Object> view = new LinkedHashMap<String, Object>(edge); view.put("distance", hop); edges.add(view);
        }
    }

    private static void candidates(RelationMetadata data, String schema, List<Map<String, Object>> edges,
                                   List<String> warnings, Map<String, Object> result) {
        long deadline = System.nanoTime() + 5000000000L;
        Set<String> nativePairs = new HashSet<String>();
        Map<String, Set<String>> nativeTables = new HashMap<String, Set<String>>();
        Map<String, Set<String>> attachedTables = new HashMap<String, Set<String>>();
        Map<String, List<RelationMetadata.Node>> columns = new HashMap<String, List<RelationMetadata.Node>>();
        for (RelationMetadata.Node field : data.fields)
            columns.computeIfAbsent(field.table.id, k -> new ArrayList<RelationMetadata.Node>()).add(field);
        for (Map<String, Object> edge : data.edges) {
            nativePairs.add(edge.get("source") + "|" + edge.get("target"));
            RelationMetadata.Node target = data.objects.get(edge.get("target"));
            if (target != null && target.table())
                nativeTables.computeIfAbsent((String) edge.get("source"), k -> new LinkedHashSet<String>()).add(target.id);
            if ("TRIGGER_ATTACHMENT".equals(edge.get("kind")))
                attachedTables.computeIfAbsent((String) edge.get("source"), k -> new HashSet<String>()).add((String) edge.get("target"));
        }
        boolean fields = false;
        for (RelationMetadata.Source source : data.sources.values()) {
            if (source.scanned == null) continue;
            Set<String> tables = new LinkedHashSet<String>(nativeTables.getOrDefault(source.owner.id, Collections.<String>emptySet()));
            for (RelationMetadata.Node target : data.objects.values()) {
                if (System.nanoTime() >= deadline || edges.size() >= RelationMetadata.ROW_LIMIT) { partial(warnings, result); return; }
                if (target.id.equals(source.owner.id)) continue;
                SqlIdentifiers.Token token = source.scanned.match(target.name, schema, false, deadline);
                if (token == null) continue;
                if (target.table()) tables.add(target.id);
                if (!nativePairs.contains(source.owner.id + "|" + target.id)) edges.add(candidate(source, target, token));
            }
            for (String table : tables) for (RelationMetadata.Node field : columns.getOrDefault(table, Collections.<RelationMetadata.Node>emptyList())) {
                if (System.nanoTime() >= deadline || edges.size() >= RelationMetadata.ROW_LIMIT) { partial(warnings, result); return; }
                boolean triggerRecord = "TRIGGER".equals(source.owner.type)
                        && attachedTables.getOrDefault(source.owner.id, Collections.<String>emptySet()).contains(table);
                SqlIdentifiers.Token token = source.scanned.matchField(field.name.substring(field.table.name.length() + 1), field.table.name, schema, triggerRecord, deadline);
                if (token != null) { edges.add(candidate(source, field, token)); fields = true; }
            }
        }
        if (fields) warnings.add("字段候选仅来自源码的原生或词法表绑定；仍可能存在别名、局部变量及同名字段歧义，不能确认字段归属。");
    }

    private static Map<String, Object> candidate(RelationMetadata.Source source, RelationMetadata.Node target, SqlIdentifiers.Token token) {
        return RelationMetadata.edge(source.owner.id, target.id, "POTENTIAL_REFERENCE", "ALL_SOURCE",
                source.scanned.code(token), source.lineAt(token.offset), "potential");
    }

    private static void partial(List<String> warnings, Map<String, Object> result) {
        result.put("truncated", true);
        String warning = "图结果达到节点、关系数量或候选分析时间预算，未完整展开。";
        if (!warnings.contains(warning)) warnings.add(warning);
    }
}
