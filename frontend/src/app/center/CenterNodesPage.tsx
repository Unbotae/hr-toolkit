import { useCallback, useEffect, useId, useRef, useState } from "react";
import { Ban, CheckCircle2, Clock3, Download, Plus, RefreshCw } from "lucide-react";
import type { CenterNode, NodeInvitation, NodeManagementApi } from "../../api/center";
import { AccessDialog } from "../../components/AccessDialog";

export type NodeCreationState = { name: string; centerUrl: string; invitation: (NodeInvitation & { name: string }) | null; creating?: boolean; error?: string };
export const emptyNodeCreation = (): NodeCreationState => ({ name: "", centerUrl: "", invitation: null });
export function nodeState(node: CenterNode) {
  return node.lifecycle === "REVOKED" ? "已撤销" : node.lifecycle === "PENDING" ? "待配对" : node.lifecycle === "PAIRED" ? node.online ? "已连接" : "离线" : "状态未知";
}
function machineRoot(value: string) {
  try {
    const url = new URL(value);
    if (url.protocol !== "https:" || !url.hostname || url.username || url.password || url.pathname !== "/" || url.search || url.hash || /[?#]/.test(value)) return null;
    return url.origin;
  } catch { return null; }
}
function RevokeDialog({ node, api, onClose, onRevoked }: { node: CenterNode; api: NodeManagementApi; onClose: () => void; onRevoked: () => void }) {
  const title = useId(), cancel = useRef<HTMLButtonElement>(null), pending = useRef(false);
  const [busy, setBusy] = useState(false), [error, setError] = useState(false);
  async function revoke() {
    if (pending.current) return;
    pending.current = true; setBusy(true); setError(false);
    try { await api.revoke(node.id); onRevoked(); }
    catch { setError(true); }
    finally { pending.current = false; setBusy(false); }
  }
  return <AccessDialog open labelledBy={title} initialFocus={cancel} onClose={() => { if (!pending.current) onClose(); }} className="center-revoke-dialog">
    <h2 id={title}>撤销服务器</h2><p><strong>{node.name}</strong> 将停止连接中控，不能继续续租或执行操作。</p>
    {error && <p className="center-error" role="alert">撤销失败，请重试或刷新服务器状态。</p>}
    <div className="center-form-actions"><button ref={cancel} className="center-button" disabled={busy} onClick={onClose}>取消</button><button className="center-button center-button--danger" disabled={busy} onClick={() => void revoke()}>确认撤销</button></div>
  </AccessDialog>;
}
export function CenterNodesPage({ api, creation, onCreationChange, maintenance = false }: { maintenance?: boolean; api: NodeManagementApi; creation: NodeCreationState; onCreationChange: (value: NodeCreationState) => void }) {
  const [nodes, setNodes] = useState<CenterNode[] | null>(null), [loading, setLoading] = useState(true), [error, setError] = useState(false);
  const [busy, setBusy] = useState(false), [actionError, setActionError] = useState<string | null>(null), [revoke, setRevoke] = useState<CenterNode | null>(null);
  const generation = useRef(0), locked = useRef(false), active = useRef(true);
  const invitation = creation.invitation;
  const load = useCallback(async () => {
    const current = ++generation.current;
    setLoading(true); setError(false);
    try { const result = await api.list(); if (current === generation.current) setNodes(result); }
    catch { if (current === generation.current) setError(true); }
    finally { if (current === generation.current) setLoading(false); }
  }, [api]);
  useEffect(() => { active.current = true; return () => { active.current = false; }; }, []);
  useEffect(() => { void load(); return () => { ++generation.current; }; }, [load, invitation?.nodeId]);
  const inviteNode = nodes?.find(node => node.id === invitation?.nodeId);
  useEffect(() => {
    if (!loading && !error && invitation?.code && inviteNode && inviteNode.lifecycle !== "PENDING") onCreationChange({ ...creation, invitation: { ...invitation, code: "" } });
  }, [loading, error, invitation, inviteNode, creation, onCreationChange]);
  const actionable = !!invitation?.code && new Date(invitation.expiresAt).getTime() > Date.now() && inviteNode?.lifecycle === "PENDING" && !error && !loading;
  const working = busy || !!creation.creating;
  async function create() {
    if (locked.current || creation.creating) return;
    const centerUrl = machineRoot(creation.centerUrl.trim());
    if (!creation.name.trim()) { setActionError("请填写服务器名称"); return; }
    if (!centerUrl) { setActionError("请填写节点可访问的 HTTPS 根地址，不含账号、路径、查询或片段"); return; }
    locked.current = true; onCreationChange({ ...creation, creating: true, error: undefined }); setActionError(null);
    try {
      const result = await api.invite(creation.name.trim());
      onCreationChange({ ...creation, centerUrl, invitation: { ...result, name: creation.name.trim() }, creating: false, error: undefined });
    } catch { onCreationChange({ ...creation, creating: false, error: "配对邀请创建失败，请重试" }); }
    finally { locked.current = false; }
  }
  async function download() {
    if (locked.current || !actionable || !invitation) return;
    const centerUrl = machineRoot(creation.centerUrl.trim());
    if (!centerUrl) { setActionError("请填写节点可访问的 HTTPS 根地址，不含账号、路径、查询或片段"); return; }
    locked.current = true; setBusy(true); setActionError(null);
    try {
      const result = await api.enrollment(invitation.nodeId, centerUrl, invitation.code);
      if (!active.current) return;
      const url = URL.createObjectURL(new Blob([JSON.stringify(maintenance ? { ...result, edition: "maintenance" } : result, null, 2)], { type: "application/json" }));
      const anchor = document.createElement("a");
      anchor.href = url; anchor.download = `node-${invitation.name.replace(/[^\p{L}\p{N}_-]/gu, "_").slice(0, 48) || "connection"}.json`;
      document.body.appendChild(anchor);
      try { anchor.click(); } finally { anchor.remove(); window.setTimeout(() => URL.revokeObjectURL(url), 0); }
    } catch { if (active.current) setActionError("连接配置下载失败，请重试"); }
    finally { locked.current = false; if (active.current) setBusy(false); }
  }
  return <section className="center-nodes" aria-labelledby="center-nodes-title">
    <div ref={element => element?.toggleAttribute("inert", !!revoke)}>
    <header className="center-page-header"><h1 id="center-nodes-title">服务器</h1><button className="icon-button" type="button" aria-label="刷新服务器" title="刷新服务器" disabled={loading || working} onClick={() => void load()}><RefreshCw size={16} /></button></header>
    <form className="center-node-form" onSubmit={event => { event.preventDefault(); void create(); }} noValidate>
      <label>服务器名称<input value={creation.name} maxLength={128} disabled={working} onChange={event => onCreationChange({ ...creation, name: event.target.value })} /></label>
      <label>中控内网HTTPS连接地址<input value={creation.centerUrl} placeholder="https://10.0.0.8:9443" autoComplete="off" disabled={working} onChange={event => onCreationChange({ ...creation, centerUrl: event.target.value })} /></label>
      <button className="center-button center-button--primary" type="submit" disabled={working}><Plus size={16} />{creation.creating ? "正在创建配对邀请" : "创建配对邀请"}</button>
    </form>
    {actionError && <p className="center-error" role="alert">{actionError}</p>}
    {creation.error && <p className="center-error" role="alert">{creation.error}</p>}
    {invitation && <div className="center-invitation"><div><strong>配对邀请：{invitation.name}</strong><span>有效至 <time dateTime={invitation.expiresAt}>{new Date(invitation.expiresAt).toLocaleString("zh-CN", { hour12: false })}</time></span>
      {new Date(invitation.expiresAt).getTime() <= Date.now() ? <span role="status">配对邀请已过期，请重新创建</span> : inviteNode && inviteNode.lifecycle !== "PENDING" ? <span role="status">服务器{nodeState(inviteNode)}，此邀请已不可用</span> : null}
      <details><summary>中控身份与节点标识</summary><dl><dt>中控指纹</dt><dd>{invitation.fingerprint}</dd><dt>节点标识</dt><dd>{invitation.nodeId}</dd></dl></details></div><button className="center-button" type="button" disabled={!actionable || working} onClick={() => void download()}><Download size={16} />下载节点连接配置</button></div>}
    {loading && <p role="status">正在读取服务器清单</p>}
    {error && <p className="center-error" role="alert">服务器清单读取失败。{nodes && "清单未更新。"}<button className="center-button" type="button" disabled={loading} onClick={() => void load()}>重试</button></p>}
    {!loading && !error && nodes?.length === 0 && <p className="center-empty">暂无已登记服务器</p>}
    {!!nodes?.length && <div className="center-table-wrap" tabIndex={0} aria-label="服务器清单"><table><thead><tr><th scope="col">服务器名称</th><th scope="col">连接状态</th><th scope="col">配置</th><th scope="col">最后心跳</th><th scope="col">操作</th></tr></thead><tbody>{nodes.map(node => <tr key={node.id}>
      <th scope="row">{node.name}<details className="center-node-details"><summary>节点标识</summary><span>{node.id}</span></details></th>
      <td><span className={`center-node-status${node.lifecycle === "PAIRED" && node.online ? " center-node-status--online" : ""}`}>{node.lifecycle === "REVOKED" ? <Ban size={14} /> : node.lifecycle === "PAIRED" && node.online ? <CheckCircle2 size={14} /> : <Clock3 size={14} />}{nodeState(node)}</span></td><td>未验证</td><td>{node.lastSeenAt ? <time dateTime={node.lastSeenAt}>{new Date(node.lastSeenAt).toLocaleString("zh-CN", { hour12: false })}</time> : "—"}</td>
      <td><button className="center-button center-button--danger" type="button" aria-label={`撤销${node.name}`} disabled={loading || error || working || node.lifecycle === "REVOKED"} onClick={() => setRevoke(node)}>撤销</button></td>
    </tr>)}</tbody></table></div>}
    </div>
    {revoke && <RevokeDialog node={revoke} api={api} onClose={() => setRevoke(null)} onRevoked={() => { if (active.current) { setRevoke(null); void load(); } }} />}
  </section>;
}
