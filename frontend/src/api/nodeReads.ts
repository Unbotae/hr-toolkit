import type { ResourceMetrics } from "./client";

export type NodeResourceMetrics = ResourceMetrics & { nodeId: string };

export type NodeMetricsCurrent = {
  nodeId: string; timestamp: number; cpuPercent: number | null; memoryPercent: number | null;
  memoryUsedBytes: number | null; memoryTotalBytes: number | null; cpuError: string | null; memoryError: string | null;
};
export type NodeLogRoot = { id: string; available: boolean; message?: string };
export type NodeLogSource = { id: string; rootId: string; name: string; size: number; modifiedAt: number };
export type NodeLogSources = { nodeId: string; roots: NodeLogRoot[]; sources: NodeLogSource[]; truncated: boolean };
export type NodeLogHistory = { nodeId: string; sourceId: string; startOffset: number; nextOffset: number; size: number; eof: boolean; dataBase64: string; version: string };
export type NodeLogReopen = { nodeId: string; previousSourceId: string; source: NodeLogSource };
export type NodeLogCatalog = NodeLogSources & { nextCursor: string | null };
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
  if (typeof value !== "string" || value.length !== 36 || !uuid.test(value)) throw invalid();
  return value;
}

/** Only validated, explicitly allowed fields cross the node-to-page boundary. */
export function nodeMetricsCurrent(value: unknown, expectedNodeId: string): NodeMetricsCurrent {
  const root = nodeObject(value, expectedNodeId);
  const memoryUsedBytes = nullable(root.memoryUsedBytes, safeInteger);
  const memoryTotalBytes = nullable(root.memoryTotalBytes, value => safeInteger(value, 1));
  if (memoryUsedBytes !== null && memoryTotalBytes !== null && memoryUsedBytes > memoryTotalBytes) throw invalid();
  return {
    nodeId: expectedNodeId, timestamp: safeInteger(root.timestamp),
    cpuPercent: nullable(root.cpuPercent, percentage), memoryPercent: nullable(root.memoryPercent, percentage),
    memoryUsedBytes, memoryTotalBytes,
    cpuError: nullable(root.cpuError, text), memoryError: nullable(root.memoryError, text),
  };
}

export function validateNodeMetricsRange(value: unknown): asserts value is ResourceMetrics["range"] {
  if (value !== "60s" && value !== "1h" && value !== "24h") throw invalid();
}

export function nodeResourceMetrics(value: unknown, expectedNodeId: string, expectedRange: ResourceMetrics["range"]): NodeResourceMetrics {
  validateNodeMetricsRange(expectedRange);
  const root = nodeObject(value, expectedNodeId);
  if (root.range !== expectedRange) throw mismatch();
  const startAt = safeInteger(root.startAt), endAt = safeInteger(root.endAt);
  if (startAt > endAt) throw invalid();
  const current = nodeMetricsCurrent({ ...object(root.current), nodeId: expectedNodeId }, expectedNodeId);
  const diskIds = new Set<string>();
  const boundedText = (value: unknown, maximum: number) => {
    const result = text(value);
    if (!result.length || result.length > maximum) throw invalid();
    return result;
  };
  const disks = list(root.disks, 512).map(value => {
    const entry = object(value), id = boundedText(entry.id, 8193);
    if (diskIds.has(id)) throw invalid();
    diskIds.add(id);
    const totalBytes = safeInteger(entry.totalBytes, 1), usedBytes = safeInteger(entry.usedBytes), usableBytes = safeInteger(entry.usableBytes);
    if (usedBytes + usableBytes !== totalBytes) throw invalid();
    return { id, device: boundedText(entry.device, 4096), mountPoint: boundedText(entry.mountPoint, 4096),
      totalBytes, usedBytes, usableBytes, usedPercent: percentage(entry.usedPercent) };
  });
  const selectedDiskId = nullable(root.selectedDiskId, value => boundedText(value, 8193));
  if (selectedDiskId !== null && !diskIds.has(selectedDiskId)) throw invalid();
  const series = (value: unknown, validate: (value: unknown) => number) => list(value, 512).map(value => {
    const entry = object(value);
    return { timestamp: safeInteger(entry.timestamp), value: validate(entry.value) };
  });
  const logUsage = object(root.logUsage);
  return {
    nodeId: expectedNodeId, range: expectedRange, startAt, endAt,
    gapThresholdMillis: safeInteger(root.gapThresholdMillis, 1), cpuCores: safeInteger(root.cpuCores, 1),
    current: { timestamp: current.timestamp, cpuPercent: current.cpuPercent, memoryPercent: current.memoryPercent,
      memoryUsedBytes: current.memoryUsedBytes, memoryTotalBytes: current.memoryTotalBytes,
      cpuError: current.cpuError, memoryError: current.memoryError },
    cpuSeries: series(root.cpuSeries, percentage), memorySeries: series(root.memorySeries, percentage),
    disks, selectedDiskId, diskError: nullable(root.diskError, text),
    logUsage: { bytes: nullable(logUsage.bytes, safeInteger), sampledAt: nullable(logUsage.sampledAt, safeInteger), error: nullable(logUsage.error, text) },
    logSeries: series(root.logSeries, safeInteger), historyError: nullable(root.historyError, text),
  };
}

function logSources(root: Record<string, unknown>, expectedNodeId: string, maxSources: number): NodeLogSources {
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
  const sources = list(root.sources, maxSources).map(value => {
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

export function nodeLogSources(value: unknown, expectedNodeId: string): NodeLogSources {
  return logSources(nodeObject(value, expectedNodeId), expectedNodeId, 256);
}

export function validateNodeLogCatalogCursor(cursor: unknown): void {
  sourceIdentity(cursor);
}

export function nodeLogCatalog(value: unknown, expectedNodeId: string, previousCursor?: string): NodeLogCatalog {
  const root = nodeObject(value, expectedNodeId);
  const nextCursor = root.nextCursor === null ? null : sourceIdentity(root.nextCursor);
  if (nextCursor !== null && nextCursor === previousCursor) throw invalid();
  return { ...logSources(root, expectedNodeId, 64), nextCursor };
}

export function validateNodeLogChunkRequest(sourceId: string, offset: number, limit: number): void {
  sourceIdentity(sourceId);
  safeInteger(offset, -1);
  if (safeInteger(limit, 1) > 4096) throw invalid();
}

/** Feed the returned bytes to a persistent TextDecoder with { stream: true }. */
export function decodeNodeLogBytes(dataBase64: string, maxBytes = 4096): Uint8Array {
  if (typeof dataBase64 !== "string" || dataBase64.length > Math.ceil(maxBytes / 3) * 4
    || !/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(dataBase64)) throw invalid();
  let binary: string;
  try { binary = atob(dataBase64); } catch { throw invalid(); }
  if (binary.length > maxBytes || btoa(binary) !== dataBase64) throw invalid();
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

export const NODE_LOG_HISTORY_PAGE_BYTES = 32768;
const historyVersion = /^[0-9a-f]{64}$/;

export function validateNodeLogHistoryRequest(sourceId: string, offset: number, limit: number, version?: string): void {
  sourceIdentity(sourceId);
  safeInteger(offset);
  if (safeInteger(limit, 1) > NODE_LOG_HISTORY_PAGE_BYTES || (version === undefined ? offset !== 0 : typeof version !== "string" || !historyVersion.test(version))) throw invalid();
}

export function nodeLogHistory(value: unknown, nodeId: string, sourceId: string, offset: number, limit: number, expectedVersion?: string): NodeLogHistory {
  validateNodeLogHistoryRequest(sourceId, offset, limit, expectedVersion);
  const root = nodeObject(value, nodeId);
  if (root.sourceId !== sourceId) throw mismatch();
  const startOffset = safeInteger(root.startOffset), nextOffset = safeInteger(root.nextOffset), size = safeInteger(root.size);
  const eof = boolean(root.eof), dataBase64 = text(root.dataBase64), version = text(root.version);
  const bytes = decodeNodeLogBytes(dataBase64, limit);
  if (!historyVersion.test(version) || (expectedVersion !== undefined && version !== expectedVersion)
    || startOffset !== offset || offset > size || nextOffset - startOffset !== bytes.length
    || bytes.length !== Math.min(limit, size - offset) || eof !== (nextOffset === size)) throw invalid();
  return { nodeId, sourceId, startOffset, nextOffset, size, eof, dataBase64, version };
}

export function nodeLogReopen(value: unknown, nodeId: string, previousSourceId: string): NodeLogReopen {
  const root = nodeObject(value, nodeId);
  if (root.previousSourceId !== previousSourceId) throw mismatch();
  const entry = object(root.source);
  const { sources: [source] } = logSources({
    roots: [{ id: entry.rootId, available: true }], sources: [entry], truncated: false,
  }, nodeId, 1);
  if (source.id === previousSourceId) throw invalid();
  return { nodeId, previousSourceId, source };
}
