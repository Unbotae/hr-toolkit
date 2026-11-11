import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { RefreshCw } from "lucide-react";
import type { CenterApi, CenterNode } from "../../api/center";
import { HostEnvironmentPage } from "../../pages/HostEnvironmentPage";
import { nodeState } from "./CenterNodesPage";
import type { AccountFeature } from "../../pages/admin/contracts";
import { NodeLogsPanel } from "./NodeLogsPanel";
import { NodeMetricsPanel } from "./NodeMetricsPanel";
import { NodeServerTabs } from "./NodeServerTabs";

function hostError(reason: unknown): Error {
  const code = (reason as { code?: string })?.code;
  if (code === "NODE_IDENTITY_MISMATCH") return new Error("采集结果与当前服务器不一致，请重新读取");
  if (code === "INVALID_NODE_METADATA") return new Error("节点采集结果格式无效，请检查节点版本后重试");
  return new Error(code === "NODE_PROBE_TIMEOUT" ? "采集超时，请重试" : code === "NODE_PROBE_BUSY" ? "采集繁忙，请稍后重试" : code === "ACCESS_DENIED" ? "服务器授权已变更，请刷新服务器清单" : code === "SESSION_EXPIRED" ? "登录已失效，请重新登录" : "服务器未连接或采集不可用，请稍后重试");
}
function NodeEnvironment({ nodeId, api, features }: { nodeId: string; api: CenterApi; features: readonly AccountFeature[] }) {
  const source = useMemo(() => {
    const read = async () => {
      let result;
      try { result = await api.hostEnvironment(nodeId); } catch (reason) { throw hostError(reason); }
      if (result.nodeId !== nodeId) throw new Error("采集结果与当前服务器不一致，请重新读取");
      return result;
    };
    return { load: read, refresh: read };
  }, [api, nodeId]);
  return <HostEnvironmentPage csrfToken="" source={source} showTabs={false} showJvmArguments={false} navigation={<NodeServerTabs features={features} />} />;
}
export function OperatorWorkspace({ api, selectedNode, onSelectNode, environment = false, view, hasFeatures, features = [], maintenanceView }: {
  api: CenterApi; selectedNode: string; onSelectNode: (nodeId: string) => void; environment?: boolean; view?: "metrics" | "logs"; hasFeatures: boolean;
  features?: readonly AccountFeature[]; maintenanceView?: { title: string; render: (nodeId: string) => ReactNode };
}) {
  const [nodes, setNodes] = useState<CenterNode[] | null>(null), [loading, setLoading] = useState(true), [error, setError] = useState(false);
  const generation = useRef(0);
  const load = useCallback(async () => {
    const current = ++generation.current;
    setLoading(true); setError(false);
    try { const result = await api.operatorNodes(); if (current === generation.current) setNodes(result); }
    catch { if (current === generation.current) setError(true); }
    finally { if (current === generation.current) setLoading(false); }
  }, [api]);
  useEffect(() => { void load(); return () => { ++generation.current; }; }, [load]);
  const selected = nodes?.find(node => node.id === selectedNode) ?? nodes?.[0];
  useEffect(() => { if (nodes && selectedNode !== (selected?.id ?? "")) onSelectNode(selected?.id ?? ""); }, [nodes, selected, selectedNode, onSelectNode]);
  const reading = environment || !!view;
  const serverLabel = maintenanceView ? "应用服务器" : "服务器";
  return <section className="center-operator" aria-label={maintenanceView ? `${maintenanceView.title}工作区` : environment ? "服务器环境工作区" : view === "logs" ? "节点日志工作区" : view === "metrics" ? "节点资源工作区" : "运维工作区"}>
    {!reading && <header className="center-page-header"><h1>{maintenanceView?.title ?? "运维工作区"}</h1></header>}
    <div className="center-operator-target"><label className="center-node-select">{serverLabel}<select aria-label={serverLabel} value={selected?.id ?? ""} disabled={!nodes?.length || loading} onChange={event => onSelectNode(event.target.value)}>
      {!nodes?.length && <option value="">暂无获授权服务器</option>}{nodes?.map(node => <option value={node.id} key={node.id}>{maintenanceView ? node.name : `${node.name} · ${nodeState(node)}`}</option>)}
    </select></label><button className="icon-button" type="button" aria-label="刷新服务器" title="刷新服务器" disabled={loading} onClick={() => void load()}><RefreshCw size={16} /></button></div>
    {loading && <p role="status">正在读取服务器清单</p>}
    {error && <p className="center-error" role="alert">服务器清单读取失败。{nodes && "清单未更新。"}<button className="center-button" onClick={() => void load()}>重试</button></p>}
    {!loading && !error && !nodes?.length && <p className="center-empty">暂无获授权服务器</p>}
    {maintenanceView ? !loading && !error && selected && maintenanceView.render(selected.id)
      : reading ? !loading && !error && selected && (selected.lifecycle === "PAIRED" && selected.online
      ? environment ? <NodeEnvironment key={selected.id} nodeId={selected.id} api={api} features={features} />
        : view === "logs" ? <NodeLogsPanel key={selected.id} nodeId={selected.id} api={api} />
          : <NodeMetricsPanel key={selected.id} nodeId={selected.id} api={api} navigation={<NodeServerTabs features={features} />} />
      : <p className="center-empty" role="status">{selected.name} · {nodeState(selected)}，暂不能读取节点数据。请刷新服务器状态。</p>)
      : <p className="center-empty">{hasFeatures ? "请从左侧选择已开放功能" : "无可用业务功能"}</p>}
  </section>;
}
