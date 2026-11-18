import { request } from "./client";

export type RelationsTarget = { targetId: string; settingsRevision: number };
export type RelationsSubmission = RelationsTarget & { requestKey: string; windowId: string; query?: RelationsQuery };
export type RelationsMode = "overview" | "analysis";
export type RelationsQuery = {
  query: string;
  direction: "both" | "upstream" | "downstream";
  depth: number;
  candidates: boolean;
  analysis: "update" | "references";
};
export type RelationsResult = {
  schema: string;
  databaseType: "DM";
  query: string;
  analysis: RelationsQuery["analysis"];
  rootId: string | null;
  truncated: boolean;
  nodes: { id: string; name: string; type: string }[];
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
const route = (mode: RelationsMode) => mode === "analysis" ? "relations-analysis" : "relations";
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
  return !!data && data.databaseType === "DM" && typeof data.schema === "string" && typeof data.query === "string"
    && (data.analysis === "update" || data.analysis === "references")
    && (data.rootId === null || typeof data.rootId === "string") && typeof data.truncated === "boolean"
    && Array.isArray(data.nodes) && data.nodes.every(node =>
      typeof node?.id === "string" && typeof node.name === "string" && typeof node.type === "string")
    && Array.isArray(data.edges) && data.edges.every(edge =>
      typeof edge?.source === "string" && typeof edge.target === "string"
      && typeof edge.kind === "string" && typeof edge.evidence === "string")
    && Array.isArray(data.warnings) && data.warnings.every(warning => typeof warning === "string");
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
      return { targetId: target.targetId, settingsRevision: target.settingsRevision };
    });
  },

  async submit(nodeId: string, input: RelationsSubmission, csrfToken: string, proof: string, signal: AbortSignal): Promise<string> {
    const { targetId, settingsRevision, requestKey, windowId, query } = input;
    const response = await request<{ taskId: string }>(`${base(nodeId)}/${route(query ? "analysis" : "overview")}-jobs`, {
      method: "POST", headers: { "X-CSRF-Token": csrfToken, "X-Unlock-Token": proof },
      body: JSON.stringify({ targetId, settingsRevision, requestKey, windowId, query }), signal,
    });
    if (!isId(response?.taskId)) throw invalid();
    return response.taskId;
  },

  async job(nodeId: string, taskId: string, signal: AbortSignal, mode: RelationsMode = "overview"): Promise<RelationsJob> {
    const response = await request<RelationsJob>(`${base(nodeId)}/${route(mode)}-jobs/${encodeURIComponent(taskId)}`, { signal });
    if (response?.taskId !== taskId) throw invalid();
    const { status, outcome, data, reason } = response;
    const detailed = mode === "analysis";
    const tableCount = detailed ? null : response.tableCount;
    if (detailed && (status === "SUCCEEDED" ? !validGraph(data) : data !== null)) throw invalid();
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
    return { taskId, status, outcome, tableCount, ...(detailed ? { data } : {}), ...(reason ? { reason } : {}) };
  },
};
