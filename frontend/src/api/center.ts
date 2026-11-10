import { request, type ResourceMetrics } from "./client";
import type { AccountsApi, Account, AccountNode } from "../pages/admin/contracts";
import { nodeHostEnvironment, type NodeHostEnvironment } from "./nodeHostEnvironment";
import { nodeMetricsCurrent, nodeResourceMetrics, validateNodeMetricsRange, nodeLogSources, nodeLogCatalog, validateNodeLogCatalogCursor, nodeLogChunk, validateNodeLogChunkRequest, nodeLogHistory, validateNodeLogHistoryRequest, nodeLogReopen,
  type NodeResourceMetrics, type NodeMetricsCurrent, type NodeLogSources, type NodeLogCatalog, type NodeLogChunk, type NodeLogHistory, type NodeLogReopen } from "./nodeReads";
export type { NodeHostEnvironment } from "./nodeHostEnvironment";
export type { NodeResourceMetrics, NodeMetricsCurrent, NodeLogSources, NodeLogCatalog, NodeLogChunk, NodeLogHistory, NodeLogReopen } from "./nodeReads";

export type CenterNode = AccountNode & { lifecycle: "PENDING" | "PAIRED" | "REVOKED"; lastSeenAt: string | null; online: boolean; configurationStatus?: "UNVERIFIED" };
export type NodeInvitation = { nodeId: string; code: string; expiresAt: string; fingerprint: string };
export type NodeEnrollment = { centerUrl: string; centerFingerprint: string; nodeId: string; pairingCode: string };
export type NodeManagementApi = {
  list: () => Promise<CenterNode[]>;
  invite: (name: string) => Promise<NodeInvitation>;
  enrollment: (nodeId: string, centerUrl: string, code: string) => Promise<NodeEnrollment>;
  revoke: (nodeId: string) => Promise<void>;
};

export type CenterApi = {
  accounts: AccountsApi;
  nodes: NodeManagementApi;
  operatorNodes: () => Promise<CenterNode[]>;
  hostEnvironment: (nodeId: string) => Promise<NodeHostEnvironment>;
  metricsCurrent: (nodeId: string) => Promise<NodeMetricsCurrent>;
  metricsView: (nodeId: string, range: ResourceMetrics["range"]) => Promise<NodeResourceMetrics>;
  logSources: (nodeId: string) => Promise<NodeLogSources>;
  logCatalog: (nodeId: string, cursor?: string) => Promise<NodeLogCatalog>;
  logChunk: (nodeId: string, sourceId: string, offset?: number, limit?: number) => Promise<NodeLogChunk>;
  logHistory: (nodeId: string, sourceId: string, offset: number, limit: number, version?: string, signal?: AbortSignal) => Promise<NodeLogHistory>;
  logReopen: (nodeId: string, sourceId: string, signal?: AbortSignal) => Promise<NodeLogReopen>;
  changePassword: (currentPassword: string, newPassword: string) => Promise<void>;
  setupSecondary: (loginPassword: string, secondaryPassword: string) => Promise<void>;
  logout: () => Promise<void>;
};

export function createCenterApi(csrfToken: string): CenterApi {
  const postJson = <T,>(path: string, body: unknown): Promise<T> => request<T>(path, { method: "POST", headers: { "X-CSRF-Token": csrfToken }, body: JSON.stringify(body) });
  const post = async (path: string, body: unknown = {}): Promise<void> => {
    await request<unknown>(path, { method: "POST", headers: { "X-CSRF-Token": csrfToken }, body: JSON.stringify(body) });
  };
  const accountAction = (id: string, action: string, body?: unknown) => post(`api/admin/accounts/${encodeURIComponent(id)}/${action}`, body);
  return {
    accounts: {
      listAccounts: () => request<Account[]>("api/admin/accounts"),
      listNodes: async () => (await request<Array<AccountNode & { lifecycle?: string }>>("api/admin/nodes")).filter(node => node.lifecycle !== "REVOKED"),
      createAccount: input => post("api/admin/accounts", input),
      updateGrants: (id, grants) => accountAction(id, "grants", grants),
      resetLoginPassword: (id, initialPassword) => accountAction(id, "reset-login-password", { initialPassword }),
      resetSecondaryPassword: id => accountAction(id, "reset-secondary-password"),
      disableAccount: id => accountAction(id, "disable"),
      enableAccount: id => accountAction(id, "enable"),
      deleteAccount: id => accountAction(id, "delete"),
    },
    nodes: {
      list: () => request<CenterNode[]>("api/admin/nodes"),
      invite: name => postJson<NodeInvitation>("api/admin/nodes/invitations", { name }),
      enrollment: (id, centerUrl, code) => postJson<NodeEnrollment>(`api/admin/nodes/${encodeURIComponent(id)}/enrollment`, { centerUrl, code }),
      revoke: id => post(`api/admin/nodes/${encodeURIComponent(id)}/revoke`),
    },
    operatorNodes: () => request<CenterNode[]>("api/nodes"),
    hostEnvironment: async id => nodeHostEnvironment(await request<unknown>(`api/nodes/${encodeURIComponent(id)}/host-environment`), id),
    metricsCurrent: async id => nodeMetricsCurrent(await request<unknown>(`api/nodes/${encodeURIComponent(id)}/metrics/current`), id),
    metricsView: async (id, range) => {
      validateNodeMetricsRange(range);
      return nodeResourceMetrics(await request<unknown>(`api/nodes/${encodeURIComponent(id)}/metrics?range=${encodeURIComponent(range)}`), id, range);
    },
    logSources: async id => nodeLogSources(await request<unknown>(`api/nodes/${encodeURIComponent(id)}/logs/sources`), id),
    logCatalog: async (id, cursor) => {
      if (cursor !== undefined) validateNodeLogCatalogCursor(cursor);
      const query = cursor === undefined ? "" : "?cursor=" + encodeURIComponent(cursor);
      return nodeLogCatalog(await request<unknown>(`api/nodes/${encodeURIComponent(id)}/logs/catalog${query}`), id, cursor);
    },
    logChunk: async (id, sourceId, offset = -1, limit = 4096) => {
      validateNodeLogChunkRequest(sourceId, offset, limit);
      return nodeLogChunk(await request<unknown>(`api/nodes/${encodeURIComponent(id)}/logs/${encodeURIComponent(sourceId)}/chunk?offset=${offset}&limit=${limit}`),
        id, sourceId, offset, limit);
    },
    logHistory: async (id, sourceId, offset, limit, version, signal) => {
      validateNodeLogHistoryRequest(sourceId, offset, limit, version);
      const pin = version === undefined ? "" : "&version=" + version;
      return nodeLogHistory(await request<unknown>(`api/nodes/${encodeURIComponent(id)}/logs/${encodeURIComponent(sourceId)}/history?offset=${offset}&limit=${limit}${pin}`, { signal }),
        id, sourceId, offset, limit, version);
    },
    logReopen: async (id, sourceId, signal) => {
      validateNodeLogChunkRequest(sourceId, 0, 1);
      return nodeLogReopen(await request<unknown>(`api/nodes/${encodeURIComponent(id)}/logs/${encodeURIComponent(sourceId)}/reopen`, { signal }), id, sourceId);
    },
    changePassword: (currentPassword, newPassword) => post("api/account/change-password", { currentPassword, newPassword }),
    setupSecondary: (loginPassword, secondaryPassword) => post("api/account/setup-secondary", { loginPassword, secondaryPassword }),
    logout: () => post("api/auth/logout"),
  };
}
