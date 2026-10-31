import type {DatabaseRelationsView} from "../api/client";

export type Analysis = "update" | "references";
export type RelationNode = DatabaseRelationsView["nodes"][number] & {operations?: string[]};
export type RelationEdge = DatabaseRelationsView["edges"][number];
export type RelationsView = Omit<DatabaseRelationsView, "nodes"> & {nodes: RelationNode[]};
export type VisualRelationEdge = RelationEdge & {index: number; groupCount?: number; conditional?: boolean; laneOffset?: number};
export const sameRelationGroup = (edge: RelationEdge, other?: RelationEdge) => !!other && edge.source === other.source && edge.target === other.target && edge.kind === other.kind;

const kindLabels: Record<string, string> = {DEPENDS: "依赖", DEPENDENCY: "依赖", CONTAINS: "包含", CODE_REFERENCE: "代码引用", CANDIDATE: "候选关系", POTENTIAL_REFERENCE: "候选引用", TRIGGER_ATTACHMENT: "触发器挂接",
  UPDATE_TRIGGER: "更新触发", WRITE_UPDATE: "更新写入", WRITE_INSERT: "插入写入", WRITE_DELETE: "删除写入", WRITE_MERGE: "合并写入", WRITE_ROW_ASSIGNMENT: "修改当前行", ROW_ASSIGNMENT: "修改当前行", CHANGED_FIELD: "字段变更", TRIGGER_CASCADE: "级联触发", CHANGE: "修改", UNRESOLVED: "未解析目标",
  READ: "读取", WRITE: "写入", CALL: "调用", CALLS: "调用", REFERENCE: "引用", REFERENCES: "引用", FOREIGN_KEY: "外键", SELECT: "查询", INSERT: "插入", UPDATE: "更新", DELETE: "删除", MERGE: "合并"};
const confidenceLabels: Record<string, string> = {resolved: "已确认", potential: "候选引用", configured: "触发配置", static: "源码语句", conditional: "条件成立时", unknown: "待确认", inferred: "静态推导"};
export const kindLabel = (kind: string) => kindLabels[kind.trim().toUpperCase()] ?? (kind || "未提供关系类型");
export const confidenceLabel = (confidence: string, analysis?: Analysis) => analysis === "update" && confidence.trim().toLowerCase() === "potential" ? "静态潜在" : confidenceLabels[confidence.trim().toLowerCase()] ?? (confidence || "未提供置信度");
export const operationLabel = (operation: string) => operation.trim().toUpperCase() === "INSERT" ? "新增" : operation.trim().toUpperCase() === "MULTIPLE" ? "多种操作" : kindLabel(operation);
export const nodeOperationsLabel = (node: RelationNode) => node.operations?.length ? [...new Set(node.operations)].map(operationLabel).join(" / ") : node.operation ? operationLabel(node.operation) : "";
const triggerLabels: Record<string, string> = {INSERT: "插入", UPDATE: "更新", DELETE: "删除", TRUNCATE: "截断", LOGON: "登录", LOGOFF: "退出登录",
  BEFORE: "执行前", AFTER: "执行后", "BEFORE EACH ROW": "每行执行前", "AFTER EACH ROW": "每行执行后",
  "BEFORE ROW": "每行执行前", "AFTER ROW": "每行执行后",
  "INSTEAD OF": "替代执行", INSTEAD_OF: "替代执行", ENABLED: "启用", DISABLED: "禁用", ENABLE: "启用", DISABLE: "禁用", Y: "启用", N: "禁用"};
export function triggerLabel(value: string) {
  const normalized = value.trim().toUpperCase().replace(/\s+/g, " ");
  if (triggerLabels[normalized]) return triggerLabels[normalized];
  const events = normalized.split(" OR ");
  return events.length > 1 && events.every(event => ["INSERT", "UPDATE", "DELETE"].includes(event)) ?
    events.map(event => triggerLabels[event]).join("或") : value;
}

export const assignmentLabel = (assignments?: Record<string, string>) => Object.entries(assignments ?? {}).map(([column, expression]) => `${column} = ${expression}`).join("\n");

export function impactLayout(view: RelationsView, limit: number) {
  const root = view.nodes.find(node => node.id === view.rootId) ?? view.nodes.find(node => node.operation === "CHANGE") ?? view.nodes[0];
  const allowed = /^(UPDATE_TRIGGER|CALL|WRITE_UPDATE|WRITE_INSERT|WRITE_DELETE|WRITE_MERGE|WRITE_ROW_ASSIGNMENT|CHANGED_FIELD|TRIGGER_CASCADE|UNRESOLVED)$/;
  const indexed = view.edges.map((edge, index) => ({...edge, index})).filter(edge => allowed.test(edge.kind));
  const available = new Map(view.nodes.map(node => [node.id, node]));
  const layers = new Map<string, number>();
  const queue = root ? [root.id] : [];
  if (root) layers.set(root.id, 0);
  // A visited object keeps its first layer. Back edges remain real cycle edges.
  for (let i = 0; i < queue.length && i < limit; i++) {
    for (const edge of indexed.filter(edge => edge.source === queue[i])) {
      if (!available.has(edge.target) || layers.has(edge.target) || queue.length >= limit) continue;
      layers.set(edge.target, layers.get(queue[i])! + 1); queue.push(edge.target);
    }
  }
  const groups = new Map<number, string[]>();
  for (const id of queue) {const layer = layers.get(id)!; groups.set(layer, [...(groups.get(layer) ?? []), id]);}
  const height = Math.max(340, ...[...groups.values()].map(group => group.length * 144 + 64));
  const nodes = [...groups].flatMap(([layer, ids]) => ids.map((id, row) => ({...available.get(id)!,
    x: 32 + layer * 320, y: (height - ids.length * 144 + 28) / 2 + row * 144})));
  const ids = new Set(nodes.map(node => node.id));
  const visualGroups = new Map<string, VisualRelationEdge>();
  for (const edge of indexed.filter(edge => ids.has(edge.source) && ids.has(edge.target))) {
    const key = JSON.stringify([edge.source, edge.target, edge.kind]);
    const group = visualGroups.get(key);
    if (group) {group.groupCount!++; group.conditional ||= !!edge.condition;}
    else visualGroups.set(key, {...edge, groupCount: 1, conditional: !!edge.condition});
  }
  const edges = [...visualGroups.values()].slice(0, 250);
  const pairs = new Map<string, VisualRelationEdge[]>();
  for (const edge of edges) {
    const key = JSON.stringify([edge.source, edge.target]);
    pairs.set(key, [...(pairs.get(key) ?? []), edge]);
  }
  for (const pair of pairs.values()) pair.forEach((edge, index) => {edge.laneOffset = (index - (pair.length - 1) / 2) * 26;});
  return {nodes, edges, rootId: root?.id, width: Math.max(340, groups.size * 320 - 36), height,
    omittedEdges: view.edges.length - edges.reduce((count, edge) => count + edge.groupCount!, 0)};
}

export function relationsCsv(view: RelationsView) {
  const names = new Map(view.nodes.map(node => [node.id, node.name]));
  const cell = (value: unknown) => {
    let text = String(value ?? "");
    if (/^[\s\u0000-\u001f]*[=+@-]|^[\t\r\n]/.test(text)) text = `'${text}`;
    return `"${text.replace(/"/g, '""')}"`;
  };
  const nodes = new Map(view.nodes.map(node => [node.id, node]));
  const rows: unknown[][] = [["源对象", "目标对象", "关系类型", "关系类型原值", "证据来源", "置信度", "置信度原值", "行号", "源代码", "触发事件", "触发事件原值", "触发时机", "触发时机原值", "触发状态", "触发状态原值", "距离", "分析模式", "操作", "目标字段", "WHERE", "赋值表达式", "分支条件", "源操作", "源字段", "源阶段", "目标操作", "目标节点字段", "目标阶段", "参数绑定", "传入实参", "源操作集合", "目标操作集合"]];
  for (const edge of view.edges) rows.push([names.get(edge.source) ?? edge.source, names.get(edge.target) ?? edge.target,
    kindLabel(edge.kind), edge.kind, edge.evidence, confidenceLabel(edge.confidence, view.analysis), edge.confidence, edge.line, edge.code,
    triggerLabel(edge.triggerEvent ?? ""), edge.triggerEvent, triggerLabel(edge.triggerTiming ?? ""), edge.triggerTiming,
    triggerLabel(edge.triggerStatus ?? ""), edge.triggerStatus, edge.distance, view.analysis ?? "references", edge.operation, edge.columns?.join("; "), edge.predicate,
    assignmentLabel(edge.assignments), edge.condition, nodes.get(edge.source)?.operation, nodes.get(edge.source)?.columns?.join("; "), nodes.get(edge.source)?.stage,
    nodes.get(edge.target)?.operation, nodes.get(edge.target)?.columns?.join("; "), nodes.get(edge.target)?.stage,
    Object.entries(edge.parameterBindings ?? {}).map(([parameter, expression]) => `${parameter} ← ${expression}`).join("\n"), edge.arguments?.join("\n"),
    nodes.get(edge.source)?.operations?.join("; "), nodes.get(edge.target)?.operations?.join("; ")]);
  return `\uFEFF${rows.map(row => row.map(cell).join(",")).join("\r\n")}`;
}
