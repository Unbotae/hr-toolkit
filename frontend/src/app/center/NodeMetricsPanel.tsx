import { useMemo, type ReactNode } from "react";
import type { CenterApi } from "../../api/center";
import type { ResourceMetrics } from "../../api/client";
import { ServerStatusPage } from "../../pages/ServerStatusPage";

function resourceError(reason: unknown): Error {
  const code = (reason as { code?: string })?.code;
  if (code === "NODE_METRICS_VIEW_TOO_LARGE") return new Error("节点资源数据量过大，当前无法读取，请联系管理员检查采集范围");
  if (code === "NODE_IDENTITY_MISMATCH") return new Error("资源结果与当前服务器不一致，请重新读取");
  if (code === "INVALID_NODE_READ") return new Error("资源数据格式无效，请检查节点版本");
  if (code === "ACCESS_DENIED") return new Error("资源读取未获授权，请刷新服务器清单");
  if (code === "SESSION_EXPIRED") return new Error("登录已失效，请重新登录");
  return new Error(code === "NODE_PROBE_TIMEOUT" ? "节点资源读取超时，请重试" : "节点资源暂不可用，请检查节点连接后重试");
}
export function NodeMetricsPanel({ api, nodeId, navigation }: { api: CenterApi; nodeId: string; navigation?: ReactNode }) {
  const source = useMemo(() => ({ load: async (range: ResourceMetrics["range"]) => {
    try {
      const result = await api.metricsView(nodeId, range);
      if (result.nodeId !== nodeId) throw Object.assign(new Error(), { code: "NODE_IDENTITY_MISMATCH" });
      return result;
    } catch (reason) { throw resourceError(reason); }
  } }), [api, nodeId]);
  return <ServerStatusPage csrfToken="" source={source} navigation={navigation} showTabs={false}
    diskContextLabel="默认磁盘" logScopeLabel="已配置日志" pollIntervalMs={5000} />;
}
