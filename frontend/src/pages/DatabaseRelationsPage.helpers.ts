import type {DatabaseRelationsView} from "../api/client";

const kindLabels: Record<string, string> = {DEPENDS: "依赖", DEPENDENCY: "依赖", CONTAINS: "包含", CODE_REFERENCE: "代码引用", CANDIDATE: "候选关系", POTENTIAL_REFERENCE: "候选引用", TRIGGER_ATTACHMENT: "触发器挂接",
  READ: "读取", WRITE: "写入", CALL: "调用", CALLS: "调用", REFERENCE: "引用", REFERENCES: "引用", FOREIGN_KEY: "外键", SELECT: "查询", INSERT: "插入", UPDATE: "更新", DELETE: "删除"};
const confidenceLabels: Record<string, string> = {resolved: "已确认", potential: "候选引用", configured: "触发配置"};
export const kindLabel = (kind: string) => kindLabels[kind.trim().toUpperCase()] ?? (kind || "未提供关系类型");
export const confidenceLabel = (confidence: string) => confidenceLabels[confidence.trim().toLowerCase()] ?? (confidence || "未提供置信度");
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

export function relationsCsv(view: DatabaseRelationsView) {
  const names = new Map(view.nodes.map(node => [node.id, node.name]));
  const cell = (value: unknown) => {
    let text = String(value ?? "");
    if (/^[\s\u0000-\u001f]*[=+@-]|^[\t\r\n]/.test(text)) text = `'${text}`;
    return `"${text.replace(/"/g, '""')}"`;
  };
  const rows: unknown[][] = [["源对象", "目标对象", "关系类型", "关系类型原值", "证据来源", "置信度", "置信度原值", "行号", "源代码", "触发事件", "触发事件原值", "触发时机", "触发时机原值", "触发状态", "触发状态原值", "距离"]];
  for (const edge of view.edges) rows.push([names.get(edge.source) ?? edge.source, names.get(edge.target) ?? edge.target,
    kindLabel(edge.kind), edge.kind, edge.evidence, confidenceLabel(edge.confidence), edge.confidence, edge.line, edge.code,
    triggerLabel(edge.triggerEvent ?? ""), edge.triggerEvent, triggerLabel(edge.triggerTiming ?? ""), edge.triggerTiming,
    triggerLabel(edge.triggerStatus ?? ""), edge.triggerStatus, edge.distance]);
  return `\uFEFF${rows.map(row => row.map(cell).join(",")).join("\r\n")}`;
}
