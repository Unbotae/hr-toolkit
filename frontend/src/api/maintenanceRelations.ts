import { request } from "./client";

export type RelationsTarget = { targetId: string; settingsRevision: number; databaseType?: "MYSQL" };
export type RelationsSubmission = RelationsTarget & { requestKey: string; windowId: string; query?: RelationsQuery; object?: RelationSourceRequest };
export type RelationsMode = "overview" | "analysis" | "source";
export type RelationObject = { name: string; type: "PROCEDURE" | "TRIGGER" | "FUNCTION" };
export type RelationSourceRequest = RelationObject & { line: number; offset: number; sourceVersion?: string };
export type RelationSourcePage = RelationSourceRequest & {
  schema: string;
  text: string;
  nextLine: number | null;
  nextOffset: number | null;
  limited: boolean;
  changed?: boolean;
};
export type RelationsQuery = {
  query: string;
  direction: "both" | "upstream" | "downstream";
  depth: number;
  candidates: boolean;
  analysis: "update" | "references";
};
export type RelationsResult = {
  schema: string;
  databaseType: "DM" | "MYSQL";
  query: string;
  analysis: RelationsQuery["analysis"];
  rootId: string | null;
  truncated: boolean;
  nodes: { id: string; name: string; type: string; sourceAvailable?: boolean }[];
  edges: { source: string; target: string; kind: string; evidence: string }[];
  warnings: string[];
};
export type RelationsJobStatus =
  | "QUEUED" | "DISPATCHED" | "SUCCEEDED" | "FAILED_SAFE" | "UNKNOWN" | "EXPIRED_BEFORE_DISPATCH";
export type RelationsJob = {
  taskId: string;
  status: RelationsJobStatus;
  outcome: "SUCCEEDED" | "FAILED_SAFE" | "UNKNOWN" | null;
  tableCount: number | null;
  data?: RelationsResult | null;
  sourcePage?: RelationSourcePage | null;
  reason?: "SCOPE_MISMATCH";
};

export type MaintenanceWindowSession = { csrfToken: string; windowId: string; proof: string | null };
let browserWindow: MaintenanceWindowSession | undefined;

export function maintenanceRequestId() {
  return Array.from(window.crypto.getRandomValues(new Uint8Array(16)), value => value.toString(16).padStart(2, "0")).join("");
}

export function maintenanceWindowSession(csrfToken: string): MaintenanceWindowSession {
  if (browserWindow?.csrfToken !== csrfToken) browserWindow = { csrfToken, windowId: maintenanceRequestId(), proof: null };
  return browserWindow;
}

const identifier = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
const base = (nodeId: string) => `api/maintenance/nodes/${encodeURIComponent(nodeId)}`;
const route = (mode: RelationsMode) => mode === "overview" ? "relations" : `relations-${mode}`;
const invalid = () => new Error("数据库关系响应格式无效");

function isId(value: unknown): value is string {
  return typeof value === "string" && identifier.test(value);
}

export const maintenanceWindowApi = {
  async unlock(windowId: string, password: string, csrfToken: string, signal: AbortSignal): Promise<string> {
    const response = await request<{ unlocked: true; unlockToken: string }>("api/security/unlock", {
      method: "POST", headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify({ windowId, password }), signal,
    });
    if (response?.unlocked !== true || typeof response.unlockToken !== "string" || !response.unlockToken) {
      throw new Error("维护窗口解锁响应格式无效");
    }
    return response.unlockToken;
  },

  async lock(windowId: string, csrfToken: string, signal: AbortSignal): Promise<void> {
    await request<void>("api/security/lock", {
      method: "POST", headers: { "X-CSRF-Token": csrfToken }, body: JSON.stringify({ windowId }), signal,
    });
  },
};

function validGraph(data: RelationsResult | null | undefined): data is RelationsResult {
  return !!data && (data.databaseType === "DM" || data.databaseType === "MYSQL") && typeof data.schema === "string" && typeof data.query === "string"
    && (data.analysis === "update" || data.analysis === "references")
    && (data.rootId === null || typeof data.rootId === "string") && typeof data.truncated === "boolean"
    && Array.isArray(data.nodes) && data.nodes.every(node =>
      typeof node?.id === "string" && typeof node.name === "string" && typeof node.type === "string")
    && Array.isArray(data.edges) && data.edges.every(edge =>
      typeof edge?.source === "string" && typeof edge.target === "string"
      && typeof edge.kind === "string" && typeof edge.evidence === "string")
    && Array.isArray(data.warnings) && data.warnings.every(warning => typeof warning === "string");
}

export function isSourceObject(value: { name: string; type: string }): value is RelationObject {
  return typeof value.name === "string" && value.name.trim().length > 0 && value.name.length <= 128
    && (value.type === "PROCEDURE" || value.type === "TRIGGER" || value.type === "FUNCTION");
}

function validPosition(line: number, offset: number) {
  return Number.isInteger(line) && line >= 0 && line <= 2147483647
    && Number.isInteger(offset) && offset >= 0 && offset <= 262144;
}

function validSource(data: RelationSourcePage | null | undefined): data is RelationSourcePage {
  if (!data || !isSourceObject(data) || typeof data.schema !== "string" || !data.schema || data.schema.length > 128
      || typeof data.text !== "string" || data.text.length > 7000 || typeof data.limited !== "boolean"
      || !validPosition(data.line, data.offset)) return false;
  if (data.sourceVersion !== undefined || data.changed !== undefined) {
    if (typeof data.sourceVersion !== "string" || !/^[a-f0-9]{64}$/.test(data.sourceVersion)
        || typeof data.changed !== "boolean") return false;
  }
  if (data.changed) return !data.text && data.nextLine === null && data.nextOffset === null && !data.limited;
  if (data.nextLine === null && data.nextOffset === null) return true;
  return !data.limited && data.nextLine !== null && data.nextOffset !== null && validPosition(data.nextLine, data.nextOffset)
    && (data.nextLine > data.line || (data.nextLine === data.line && data.nextOffset > data.offset));
}

export const maintenanceRelationsApi = {
  ...maintenanceWindowApi,

  async targets(nodeId: string, signal: AbortSignal, mode: RelationsMode = "overview"): Promise<RelationsTarget[]> {
    const response = await request<{ targets: RelationsTarget[] }>(`${base(nodeId)}/${route(mode)}-targets`, { signal });
    if (!Array.isArray(response?.targets)) throw invalid();
    return response.targets.map(target => {
      if (!isId(target?.targetId) || !Number.isSafeInteger(target.settingsRevision) || target.settingsRevision < 1) {
        throw invalid();
      }
      if (target.databaseType !== undefined && target.databaseType !== "MYSQL") throw invalid();
      return { targetId: target.targetId, settingsRevision: target.settingsRevision,
        ...(target.databaseType ? { databaseType: target.databaseType } : {}) };
    });
  },

  async submit(nodeId: string, input: RelationsSubmission, csrfToken: string, proof: string, signal: AbortSignal): Promise<string> {
    const { targetId, settingsRevision, requestKey, windowId, query, object } = input;
    const response = await request<{ taskId: string }>(`${base(nodeId)}/${route(object ? "source" : query ? "analysis" : "overview")}-jobs`, {
      method: "POST", headers: { "X-CSRF-Token": csrfToken, "X-Unlock-Token": proof },
      body: JSON.stringify({ targetId, settingsRevision, requestKey, windowId, query, object }), signal,
    });
    if (!isId(response?.taskId)) throw invalid();
    return response.taskId;
  },

  async job(nodeId: string, taskId: string, signal: AbortSignal, mode: RelationsMode = "overview"): Promise<RelationsJob> {
    const response = await request<Omit<RelationsJob, "data"> & { data?: RelationsResult | RelationSourcePage | null }>(
      `${base(nodeId)}/${route(mode)}-jobs/${encodeURIComponent(taskId)}`, { signal });
    if (response?.taskId !== taskId) throw invalid();
    const { status, outcome, data, reason } = response;
    const detailed = mode !== "overview";
    const tableCount = detailed ? null : response.tableCount;
    if (detailed && (status === "SUCCEEDED"
      ? (mode === "source" ? !validSource(data as RelationSourcePage) : !validGraph(data as RelationsResult))
      : data !== null)) throw invalid();
    if (reason !== undefined && (status !== "FAILED_SAFE" || reason !== "SCOPE_MISMATCH")) throw invalid();
    switch (status) {
      case "SUCCEEDED":
        if (outcome !== status || (!detailed && (tableCount === null || !Number.isSafeInteger(tableCount)
            || tableCount < 0 || tableCount > 50000))) {
          throw invalid();
        }
        break;
      case "FAILED_SAFE":
      case "UNKNOWN":
        if (outcome !== status || tableCount !== null) throw invalid();
        break;
      case "QUEUED":
      case "DISPATCHED":
      case "EXPIRED_BEFORE_DISPATCH":
        if (outcome !== null || tableCount !== null) throw invalid();
        break;
      default:
        throw invalid();
    }
    return { taskId, status, outcome, tableCount, ...(reason ? { reason } : {}),
      ...(mode === "analysis" ? { data: data as RelationsResult | null } : {}),
      ...(mode === "source" ? { sourcePage: data as RelationSourcePage | null } : {}),
    };
  },
};
