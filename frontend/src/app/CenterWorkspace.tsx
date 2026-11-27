import { FormEvent, useEffect, useState } from "react";
import { CheckCircle2, Clock3, RefreshCw } from "lucide-react";
import { api, type CenterNode } from "../api/client";
import { nodeWorkspaceUrl } from "../api/workspace-scope";
import "./app-shell.css";
import "./center-workspace.css";

const logo = new URL("../assets/login/company-logo.png", import.meta.url).href;

export function CenterWorkspace({ csrfToken, username, onLoggedOut }: {
  csrfToken: string;
  username: string;
  onLoggedOut: () => void;
}) {
  const [nodes, setNodes] = useState<CenterNode[] | null>(null);
  const [reload, setReload] = useState(0);
  const [loading, setLoading] = useState(true);
  const [active, setActive] = useState<string | null>(null);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [name, setName] = useState("");
  const [address, setAddress] = useState("");
  const [code, setCode] = useState("");
  const busy = loading || active !== null;

  useEffect(() => {
    let current = true;
    setLoading(true);
    api.centerNodes().then((result) => { if (current) setNodes(result); })
      .catch((failure) => { if (current) setError(failure.message || "服务器清单读取失败"); })
      .finally(() => { if (current) setLoading(false); });
    return () => { current = false; };
  }, [reload]);

  const run = async (action: string, operation: () => Promise<void>) => {
    if (active !== null) return;
    setActive(action);
    setError("");
    setNotice("");
    try {
      await operation();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "请求失败，请重试");
    } finally {
      setActive(null);
    }
  };

  const updateNode = (node: CenterNode) => {
    setNodes((current) => {
      const list = current ?? [];
      return list.some((existing) => existing.id === node.id)
        ? list.map((existing) => existing.id === node.id ? node : existing)
        : [...list, node];
    });
    setNotice(node.registered ? `已确认 ${node.name} 的登记` : "登记待确认。连接恢复后可在清单中重新确认。");
  };

  const register = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (busy) return;
    void run("register", async () => {
      const node = await api.registerCenterNode({ name: name.trim(), address: address.trim(), code: code.trim() }, csrfToken);
      setName("");
      setAddress("");
      setCode("");
      updateNode(node);
    });
  };

  return (
    <div className="center-workspace">
      <header className="center-header">
        <div className="center-brand"><img src={logo} alt="新人力" /><span>实施工具箱</span></div>
        <div className="center-user">
          <span>{username}</span>
          <button className="button button--secondary" type="button" disabled={active !== null}
            onClick={() => void run("logout", async () => { await api.logout(csrfToken); onLoggedOut(); })}>退出登录</button>
        </div>
      </header>
      <main className="center-main">
        <div className="center-title">
          <h1>服务器清单</h1>
          <button className="button button--secondary" type="button" disabled={busy}
            onClick={() => { setError(""); setReload((value) => value + 1); }}>
            <RefreshCw size={14} aria-hidden="true" />刷新清单
          </button>
        </div>
        {error && <p className="center-feedback center-feedback--error" role="alert">{error}</p>}
        {notice && <p className="center-feedback" role="status">{notice}</p>}
        <div className="center-list" aria-busy={loading}>
          {nodes && nodes.length > 0 ? (
            <table>
              <thead><tr><th scope="col">服务器名称</th><th scope="col">节点地址</th>
                <th scope="col">登记状态</th><th scope="col">操作</th></tr></thead>
              <tbody>{nodes.map((node) => <tr key={node.id}>
                <th scope="row">{node.name}</th><td className="center-address">{node.address}</td>
                <td><span className="center-state">{node.registered
                  ? <><CheckCircle2 className="center-state__ready" size={16} aria-hidden="true" />已登记</>
                  : <><Clock3 className="center-state__pending" size={16} aria-hidden="true" />待确认</>}</span></td>
                <td>{node.registered ? <a className="button button--secondary" href={nodeWorkspaceUrl(node.id)}
                  aria-label={`打开工作台 ${node.name}`}>打开工作台</a> : <button className="button button--secondary" type="button" disabled={busy}
                  aria-label={`重新确认 ${node.name}`}
                  onClick={() => void run(node.id, async () => updateNode(await api.recoverCenterNode(node.id, csrfToken)))}>
                  {active === node.id ? "确认中" : "重新确认"}
                </button>}</td>
              </tr>)}</tbody>
            </table>
          ) : <p className="center-empty">{loading ? "正在读取服务器清单" : nodes ? "暂无已保存的服务器" : "服务器清单暂不可用"}</p>}
        </div>
        <section className="center-enrollment" aria-labelledby="center-enrollment-heading">
          <h2 id="center-enrollment-heading">登记服务器</h2>
          <form onSubmit={register} aria-busy={active === "register"}>
            <label>服务器名称<input required value={name} maxLength={80} disabled={busy}
              onChange={(event) => setName(event.target.value)} /></label>
            <label>节点地址<input required value={address} disabled={busy} type="url" autoComplete="off"
              placeholder="https://服务器地址:端口" onChange={(event) => setAddress(event.target.value)} /></label>
            <label>登记码<input required value={code} disabled={busy} type="password" autoComplete="off"
              onChange={(event) => setCode(event.target.value)} /></label>
            <button className="button button--primary" type="submit" disabled={busy}>
              {active === "register" ? "正在登记" : "登记服务器"}
            </button>
          </form>
        </section>
      </main>
    </div>
  );
}
