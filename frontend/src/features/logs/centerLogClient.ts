import { fetchService } from "../../api/transport";
import {
  api,
  SESSION_EXPIRED_EVENT,
  type CapabilitySnapshot,
  type LogChunk,
  type LogSourcesView,
  type HistoryLogChunk,
  type HistoryLogFile,
  type HistoryLogMatch,
  type LogSearchRequest,
  type LogSearchView,
  type LogSource,
  type LogCleanupView,
  type LogCleanupPreview,
  type LogCleanupRun,
  type UnlockGrant,
} from "../../api/client";

export type LogReadClient = Pick<
  typeof api,
  | "logSources"
  | "logChunk"
  | "downloadRecentLog"
  | "historyLogFiles"
  | "historyLogChunk"
  | "findHistoryLog"
  | "jumpHistoryLogTime"
  | "downloadHistoryLog"
  | "startLogSearch"
  | "stopLogSearch"
  | "logSearchView"
  | "validateCustomLog"
>;
export type RegisteredNode = {
  id: string;
  name: string;
  address: string;
  registered: boolean;
};
export function logConnectionEndpoint(address: string) {
  try { return "连接端点：" + new URL(address).host; }
  catch { return "连接端点未提供"; }
}

export type LogNode = RegisteredNode & {
  available: boolean;
  reason: string;
  canConfigure: boolean;
};

function centerPath(base: string) {
  if (
    base &&
    (!base.startsWith("/") || base.startsWith("//") || /[\\?#]/.test(base))
  )
    throw new Error("总控安装路径无效");
  return base.replace(/\/+$/, "");
}
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
function nodeRoot(base: string, id: string) {
  if (!uuid.test(id)) throw new Error("系统节点编号无效");
  return centerPath(base) + "/nodes/" + id + "/api/";
}
async function response(url: string, init: RequestInit = {}) {
  const r = await fetchService(url, { credentials: "same-origin", ...init });
  if (!r.ok) {
    const error = await r.json().catch(() => null);
    if (r.status === 401 && error?.error?.code === "AUTH_REQUIRED")
      window.dispatchEvent(new Event(SESSION_EXPIRED_EVENT));
    throw Object.assign(
      new Error(error?.error?.message || "请求失败（HTTP " + r.status + "）"),
      { code: error?.error?.code, status: r.status },
    );
  }
  return r;
}
function post(csrf: string, body: object) {
  return {
    method: "POST",
    headers: {
      "Content-Type": "application/json; charset=UTF-8",
      "X-CSRF-Token": csrf,
    },
    body: JSON.stringify(body),
  };
}
export async function getLogNodes(
  base: string,
  signal?: AbortSignal,
): Promise<LogNode[]> {
  const raw = (await (
    await response(centerPath(base) + "/api/center/nodes", { signal })
  ).json()) as RegisteredNode[];
  return Promise.all(
    raw
      .filter((n) => n.registered)
      .map(async (node) => {
        try {
          const caps: CapabilitySnapshot = await (
            await response(nodeRoot(base, node.id) + "capabilities", { signal })
          ).json();
          const cap = caps["logs.read"];
          return {
            ...node,
            available: cap?.available === true,
            reason: cap?.available ? "" : cap?.reason || "日志模块未验证",
            canConfigure: !!cap && !cap.available,
          };
        } catch (reason) {
          if (signal?.aborted) throw reason;
          return {
            ...node,
            available: false,
            reason: reason instanceof Error ? reason.message : "节点连接失败",
            canConfigure: false,
          };
        }
      }),
  );
}
export function nodeLogs(base: string, id: string) {
  const root = nodeRoot(base, id) + "logs/";
  const json = async <T>(path: string, init?: RequestInit): Promise<T> =>
    (await response(root + path, init)).json();
  const blob = async (path: string) => (await response(root + path)).blob();
  const params = (v: Record<string, string>) =>
    new URLSearchParams(v).toString();
  const reader: LogReadClient = {
    validateCustomLog: (path, csrf) =>
      json<LogSource>("custom/validate", post(csrf, { path })),
    logSources: () => json<LogSourcesView>("sources"),
    logChunk: (sourceId, offset, fileKey) =>
      json<LogChunk>(
        "chunk?" +
          params({
            sourceId,
            offset: String(offset),
            ...(fileKey ? { fileKey } : {}),
          }),
      ),
    downloadRecentLog: (sourceId, lines = 200) =>
      blob("recent?" + params({ sourceId, lines: String(lines) })),
    historyLogFiles: () =>
      json<{ files: HistoryLogFile[]; polledAt: string }>("history/files"),
    historyLogChunk: (fileId, offset) =>
      json<HistoryLogChunk>(
        "history/chunk?" + params({ fileId, offset: String(offset) }),
      ),
    findHistoryLog: (fileId, query, fromOffset, forward, caseSensitive) =>
      json<HistoryLogMatch>(
        "history/find?" +
          params({
            fileId,
            query,
            fromOffset: String(fromOffset),
            direction: forward ? "next" : "previous",
            caseSensitive: String(caseSensitive),
          }),
      ),
    jumpHistoryLogTime: (fileId, target) =>
      json<{ offset: number }>("history/time?" + params({ fileId, target })),
    downloadHistoryLog: (fileId) =>
      blob("history/download?" + params({ fileId })),
    startLogSearch: (query: LogSearchRequest, csrf) =>
      json<LogSearchView>("search", post(csrf, query)),
    logSearchView: (jobId) =>
      json<LogSearchView>("search/" + encodeURIComponent(jobId)),
    stopLogSearch: (jobId, csrf) =>
      json<LogSearchView>(
        "search/" + encodeURIComponent(jobId) + "/stop",
        post(csrf, {}),
      ),
  };
  return reader;
}
export type CleanupClient = Pick<
  typeof api,
  "logCleanup" | "previewLogCleanup" | "saveLogCleanup" | "runLogCleanup"
>;
export function nodeCleanup(base: string, id: string): CleanupClient {
  const root = nodeRoot(base, id) + "logs/cleanup";
  const json = async <T>(path: string, init?: RequestInit): Promise<T> =>
    (await response(root + path, init)).json();
  const risk = (
    csrf: string,
    body: object,
    window: string,
    token: string,
    method = "POST",
  ) => {
    const options = post(csrf, body);
    return {
      ...options,
      method,
      headers: {
        ...options.headers,
        "X-Browser-Window-Id": window,
        "X-Unlock-Token": token,
      },
    };
  };
  return {
    logCleanup: () => json<LogCleanupView>(""),
    previewLogCleanup: (scope, retentionDays, csrf) =>
      json<LogCleanupPreview>(
        "/" + scope + "/preview",
        post(csrf, { retentionDays }),
      ),
    saveLogCleanup: (scope, rule, csrf, window, token) =>
      json<LogCleanupView>(
        "/" + scope + "/rule",
        risk(csrf, rule, window, token, "PUT"),
      ),
    runLogCleanup: (scope, retentionDays, csrf, window, token, confirmed) =>
      json<LogCleanupRun>(
        "/" + scope + "/run",
        risk(csrf, { retentionDays, confirmed }, window, token),
      ),
  };
}
export async function unlockNode(
  base: string,
  id: string,
  windowId: string,
  password: string,
  csrf: string,
): Promise<UnlockGrant> {
  return (
    await response(
      nodeRoot(base, id) + "security/unlock",
      post(csrf, { windowId, password }),
    )
  ).json();
}
