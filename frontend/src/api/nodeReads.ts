export type NodeMetricsCurrent = {
  nodeId: string; timestamp: number; cpuPercent: number | null; memoryPercent: number | null;
  memoryUsedBytes: number | null; memoryTotalBytes: number | null; cpuError: string | null; memoryError: string | null;
};
export type NodeLogRoot = { id: string; available: boolean; message?: string };
export type NodeLogSource = { id: string; rootId: string; name: string; size: number; modifiedAt: number };
export type NodeLogSources = { nodeId: string; roots: NodeLogRoot[]; sources: NodeLogSource[]; truncated: boolean };
export type NodeLogChunk = {
  nodeId: string; sourceId: string; startOffset: number; nextOffset: number; size: number;
  eof: boolean; truncated: boolean; dataBase64: string;
};

const invalid = () => Object.assign(new Error("节点读取结果格式无效，请检查节点版本后重试"), { code: "INVALID_NODE_READ" });
const mismatch = () => Object.assign(new Error("读取结果与当前服务器或日志源不一致，请重新读取"), { code: "NODE_IDENTITY_MISMATCH" });
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const alias = /^[A-Za-z0-9_-]{1,40}$/;
function object(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw invalid();
  return value as Record<string, unknown>;
}
function nodeObject(value: unknown, expectedNodeId: string): Record<string, unknown> {
  const root = object(value);
  if (root.nodeId !== expectedNodeId) throw mismatch();
  return root;
}
function safeInteger(value: unknown, minimum = 0): number {
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value < minimum) throw invalid();
  return value;
}
function boolean(value: unknown): boolean {
  if (typeof value !== "boolean") throw invalid();
  return value;
}
function text(value: unknown): string {
  if (typeof value !== "string") throw invalid();
  return value;
}
function nullable<T>(value: unknown, validate: (value: unknown) => T): T | null {
  return value == null ? null : validate(value);
}
function percentage(value: unknown): number {
  if (typeof value !== "number" || !Number.isFinite(value) || value < 0 || value > 100) throw invalid();
  return value;
}
function list(value: unknown, maximum: number): unknown[] {
  if (!Array.isArray(value) || value.length > maximum) throw invalid();
  return value;
}
function sourceIdentity(value: unknown): string {
  if (typeof value !== "string" || !uuid.test(value)) throw invalid();
  return value;
}

/** Only validated, explicitly allowed fields cross the node-to-page boundary. */
export function nodeMetricsCurrent(value: unknown, expectedNodeId: string): NodeMetricsCurrent {
  const root = nodeObject(value, expectedNodeId);
  return {
    nodeId: expectedNodeId, timestamp: safeInteger(root.timestamp),
    cpuPercent: nullable(root.cpuPercent, percentage), memoryPercent: nullable(root.memoryPercent, percentage),
    memoryUsedBytes: nullable(root.memoryUsedBytes, safeInteger),
    memoryTotalBytes: nullable(root.memoryTotalBytes, value => safeInteger(value, 1)),
    cpuError: nullable(root.cpuError, text), memoryError: nullable(root.memoryError, text),
  };
}

export function nodeLogSources(value: unknown, expectedNodeId: string): NodeLogSources {
  const root = nodeObject(value, expectedNodeId);
  const rootIds = new Set<string>();
  const roots = list(root.roots, 8).map(value => {
    const entry = object(value), id = text(entry.id);
    if (!alias.test(id) || rootIds.has(id)) throw invalid();
    rootIds.add(id);
    const result: NodeLogRoot = { id, available: boolean(entry.available) };
    if (entry.message !== undefined) result.message = text(entry.message);
    return result;
  });
  const sourceIds = new Set<string>();
  const sources = list(root.sources, 256).map(value => {
    const entry = object(value), id = sourceIdentity(entry.id), rootId = text(entry.rootId), name = text(entry.name);
    // This is a relative display label, never an input to filesystem access.
    if (!rootIds.has(rootId) || sourceIds.has(id) || !name.trim() || name.length > 4096
      || name.startsWith("/") || /[\u0000-\u001f\u007f]/.test(name)
      || name.split("/").some(part => !part || part === "." || part === "..")) throw invalid();
    sourceIds.add(id);
    return { id, rootId, name, size: safeInteger(entry.size), modifiedAt: safeInteger(entry.modifiedAt) };
  });
  return { nodeId: expectedNodeId, roots, sources, truncated: boolean(root.truncated) };
}

export function validateNodeLogChunkRequest(sourceId: string, offset: number, limit: number): void {
  sourceIdentity(sourceId);
  safeInteger(offset, -1);
  if (safeInteger(limit, 1) > 4096) throw invalid();
}

/** Feed the returned bytes to a persistent TextDecoder with { stream: true }. */
export function decodeNodeLogBytes(dataBase64: string): Uint8Array {
  if (typeof dataBase64 !== "string" || dataBase64.length > 5464
    || !/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(dataBase64)) throw invalid();
  let binary: string;
  try { binary = atob(dataBase64); } catch { throw invalid(); }
  if (binary.length > 4096 || btoa(binary) !== dataBase64) throw invalid();
  return Uint8Array.from(binary, character => character.charCodeAt(0));
}

export function nodeLogChunk(value: unknown, expectedNodeId: string, expectedSourceId: string, offset: number, limit: number): NodeLogChunk {
  validateNodeLogChunkRequest(expectedSourceId, offset, limit);
  const root = nodeObject(value, expectedNodeId);
  if (root.sourceId !== expectedSourceId) throw mismatch();
  const startOffset = safeInteger(root.startOffset), nextOffset = safeInteger(root.nextOffset), size = safeInteger(root.size);
  const eof = boolean(root.eof), truncated = boolean(root.truncated), dataBase64 = text(root.dataBase64);
  const bytes = decodeNodeLogBytes(dataBase64);
  const expectedStart = offset === -1 ? Math.max(0, size - limit) : offset > size && truncated ? 0 : offset;
  if (truncated !== (offset > size) || bytes.length > limit || startOffset !== expectedStart || nextOffset - startOffset !== bytes.length
    || nextOffset > size || eof !== (nextOffset >= size)) throw invalid();
  return { nodeId: expectedNodeId, sourceId: expectedSourceId, startOffset, nextOffset, size, eof, truncated, dataBase64 };
}
