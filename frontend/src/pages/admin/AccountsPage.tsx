import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { Ban, CheckCircle2, Clock3, KeyRound, LockKeyhole, RefreshCw, Shield, Trash2, UserPlus } from "lucide-react";
import { AccountForm } from "./AccountForm";
import { AccountActionDialog, actionLabels, type AccountAction } from "./AccountActionDialog";
import { ACCOUNT_FEATURES, type Account, type AccountNode, type AccountsPageProps, type AccountState } from "./contracts";
import "./accounts.css";

export type { Account, AccountFeature, AccountGrants, AccountNode, AccountsApi, AccountsPageProps, AccountState, CreateAccountInput } from "./contracts";
export { ACCOUNT_FEATURES } from "./contracts";

const stateLabels: Record<AccountState, string> = {
  ACTIVE: "已启用", DISABLED: "已停用", PENDING_DISABLE: "等待停用", PENDING_DELETE: "等待删除", DELETED: "已删除",
};
type Editor = { type: "create" } | { type: "grants"; account: Account };

export function AccountsPage({ api, availableFeatures }: AccountsPageProps) {
  const [accounts, setAccounts] = useState<Account[] | null>(null);
  const [nodes, setNodes] = useState<AccountNode[]>([]);
  const [loading, setLoading] = useState(true);
  const [nodesReady, setNodesReady] = useState(false);
  const [error, setError] = useState(false);
  const [nodeError, setNodeError] = useState(false);
  const [editor, setEditor] = useState<Editor | null>(null);
  const [action, setAction] = useState<{ account: Account; type: AccountAction } | null>(null);
  const generation = useRef(0);
  const currentApi = useRef(api);
  currentApi.current = api;
  const newButton = useRef<HTMLButtonElement>(null);
  const editorOpener = useRef<HTMLButtonElement | null>(null);

  const load = useCallback(async () => {
    if (currentApi.current !== api) return;
    const current = ++generation.current;
    setLoading(true); setError(false); setNodeError(false); setNodesReady(false);
    await Promise.all([
      Promise.resolve().then(() => api.listAccounts()).then(value => { if (current === generation.current) setAccounts(value); })
        .catch(() => { if (current === generation.current) setError(true); }),
      Promise.resolve().then(() => api.listNodes()).then(value => {
        if (current === generation.current) { setNodes(value); setNodesReady(true); }
      }).catch(() => { if (current === generation.current) setNodeError(true); }),
    ]);
    if (current === generation.current) setLoading(false);
  }, [api]);
  useEffect(() => {
    setEditor(null); setAction(null); setAccounts(null); setNodes([]);
    editorOpener.current = null;
    void load();
    return () => { ++generation.current; };
  }, [load]);
  useLayoutEffect(() => {
    if (!editor && !loading && editorOpener.current) {
      const opener = editorOpener.current;
      editorOpener.current = null;
      (opener.isConnected ? opener : newButton.current)?.focus();
    }
  }, [editor, loading]);

  function closeEditor() { setEditor(null); }
  function saved() {
    if (currentApi.current !== api) return;
    setEditor(null); setAction(null); void load();
  }

  return <section className="accounts-page" aria-labelledby="accounts-page-title">
    <div ref={element => element?.toggleAttribute("inert", !!action)}>
    <header className="accounts-header"><h1 id="accounts-page-title">账号</h1>
      <div className="accounts-header-actions">
        <button className="accounts-icon" type="button" aria-label="刷新账号" title="刷新账号" disabled={loading || !!editor || !!action}
          onClick={() => void load()}><RefreshCw size={16} /></button>
        {!editor && <button ref={newButton} className="accounts-button accounts-button--primary" type="button"
          onClick={event => { editorOpener.current = event.currentTarget; setEditor({ type: "create" }); }}><UserPlus size={16} />新建账号</button>}
      </div>
    </header>
    {loading && <p className="accounts-state" role="status"><RefreshCw size={16} />正在读取账号</p>}
    {error && <div className="accounts-error" role="alert">账号读取失败，请重试。{accounts && "清单未更新，操作暂不可用。"}<button className="accounts-button" type="button" disabled={loading} onClick={() => void load()}>重试</button></div>}
    {nodeError && <div className="accounts-error" role="alert">服务器清单读取失败，暂不能保存授权。<button className="accounts-button" type="button" disabled={loading} onClick={() => void load()}>重试服务器清单</button></div>}
    {editor && <AccountForm key={editor.type === "grants" ? editor.account.id : "new"} api={api} nodes={nodes} nodesReady={nodesReady} availableFeatures={availableFeatures}
      account={editor.type === "grants" ? editor.account : undefined} onSaved={saved} onCancel={closeEditor} />}
    {accounts && accounts.length > 0 && <div className="accounts-table-wrap" tabIndex={0} aria-label="账号清单">
      <table className="accounts-table"><thead><tr>
        <th scope="col">用户名</th><th scope="col">显示名称</th><th scope="col">状态</th><th scope="col">服务器范围</th><th scope="col">业务功能</th><th scope="col">操作</th>
      </tr></thead><tbody>{accounts.map(account => {
        const operator = account.role === "OPERATOR";
        const mutable = operator && (account.state === "ACTIVE" || account.state === "DISABLED");
        const pending = account.state === "PENDING_DISABLE" || account.state === "PENDING_DELETE";
        const nodeNames = account.nodeIds.map(id => nodes.find(node => node.id === id)?.name ?? id);
        const features = account.features.map(id => ACCOUNT_FEATURES.find(feature => feature.id === id)?.label ?? id);
        const actions: AccountAction[] = mutable ? ["login", "secondary", account.state === "ACTIVE" ? "disable" : "enable", "delete"]
          : operator && account.state === "PENDING_DISABLE" ? ["delete"] : [];
        return <tr key={account.id}>
          <th scope="row" title={account.username}>{account.username}</th>
          <td title={account.displayName}>{account.displayName || "—"}</td>
          <td><span className={`accounts-status accounts-status--${account.state.toLowerCase()}`}>
            {pending ? <Clock3 size={14} /> : account.state === "ACTIVE" ? <CheckCircle2 size={14} /> : <Ban size={14} />}
            {stateLabels[account.state]}</span>
            {account.loginResetRequired && <small>待修改登录密码</small>}
            {account.secondaryResetRequired && <small>待设置二级密码</small>}
          </td>
          <td title={nodeNames.join("、")}>{operator ? nodeNames.join("、") || "无授权节点" : "—"}</td>
          <td title={features.join("、")}>{operator ? features.join("、") || "未授予业务功能" : "管理后台"}</td>
          <td><div className="accounts-row-actions">
            {mutable && <button type="button" className="accounts-icon" title={`授权 ${account.username}`} aria-label={`授权 ${account.username}`}
              disabled={!!editor || loading || error || !!action} onClick={event => { editorOpener.current = event.currentTarget; setEditor({ type: "grants", account }); }}><Shield size={16} /></button>}
            {actions.map(type => <button type="button" key={type} className={`accounts-icon${type === "delete" ? " accounts-icon--danger" : ""}`}
              title={`${actionLabels[type]} ${account.username}`} aria-label={`${actionLabels[type]} ${account.username}`} disabled={!!editor || loading || error || !!action}
              onClick={() => setAction({ account, type })}>
              {type === "login" ? <KeyRound size={16} /> : type === "secondary" ? <LockKeyhole size={16} />
                : type === "delete" ? <Trash2 size={16} /> : type === "enable" ? <CheckCircle2 size={16} /> : <Ban size={16} />}
            </button>)}
          </div></td>
        </tr>;
      })}</tbody></table>
    </div>}
    {!loading && !error && accounts?.length === 0 && <p className="accounts-state">暂无运维账号</p>}
    </div>
    {action && <AccountActionDialog key={`${action.account.id}:${action.type}`} api={api} account={action.account} action={action.type} onSaved={saved} onClose={() => setAction(null)} />}
  </section>;
}
