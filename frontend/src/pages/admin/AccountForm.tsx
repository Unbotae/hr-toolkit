import { useEffect, useRef, useState, type FormEvent } from "react";
import { Check, UserPlus, X } from "lucide-react";
import { AccountGrantFields, grantsError } from "./AccountGrantFields";
import type { Account, AccountFeature, AccountGrants, AccountNode, AccountsApi } from "./contracts";

export function AccountForm({ account, nodes, api, onSaved, onCancel, nodesReady, availableFeatures }: {
  account?: Account; nodes: AccountNode[]; api: AccountsApi;
  onSaved: () => void; onCancel: () => void; nodesReady: boolean;
  availableFeatures?: readonly AccountFeature[];
}) {
  const [username, setUsername] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [password, setPassword] = useState("");
  const [grants, setGrants] = useState<AccountGrants>({ nodeIds: [...account?.nodeIds ?? []],
    features: [...account?.features ?? []].filter(feature => !availableFeatures || availableFeatures.includes(feature)) });
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const form = useRef<HTMLFormElement>(null);
  useEffect(() => {
    if (account) form.current?.querySelector<HTMLInputElement>("input")?.focus();
  }, [account]);

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (lock.current || !nodesReady) return;
    const invalid = grantsError(grants);
    if (invalid) { setError(invalid); return; }
    if (availableFeatures && grants.features.some(feature => !availableFeatures.includes(feature))) {
      setError("所选功能不在当前运行模式允许的范围内"); return;
    }
    if (!account && (!username.trim() || !displayName.trim() || !password.trim())) {
      setError("请填写用户名、显示名称和初始登录密码"); return;
    }
    lock.current = true; setBusy(true); setError(null);
    try {
      if (account) await api.updateGrants(account.id, grants);
      else await api.createAccount({ username: username.trim(), displayName: displayName.trim(), initialPassword: password, ...grants });
      setPassword("");
      onSaved();
    } catch {
      setError(account ? "保存授权失败，请核对服务器和功能后重试" : "创建失败，请核对用户名是否已使用或保留，并检查密码要求后重试");
    } finally { lock.current = false; setBusy(false); }
  }

  return <form ref={form} className="accounts-form" onSubmit={submit} aria-label={account ? `授权：${account.username}` : "新建账号"} aria-busy={busy}>
    <h2>{account ? `授权：${account.username}` : "新建账号"}</h2>
    <fieldset disabled={busy} className="accounts-form-body">
      {!account && <div className="accounts-identity">
        <label>用户名<input autoFocus required autoComplete="off" value={username} onChange={event => setUsername(event.target.value)} /></label>
        <label>显示名称<input required autoComplete="off" value={displayName} onChange={event => setDisplayName(event.target.value)} /></label>
        <label>初始登录密码<input type="password" required autoComplete="new-password" value={password} onChange={event => setPassword(event.target.value)} /></label>
      </div>}
      <AccountGrantFields nodes={nodes} value={grants} onChange={setGrants} availableFeatures={availableFeatures} />
    </fieldset>
    {error && <p className="accounts-error" role="alert">{error}</p>}
    <div className="accounts-form-actions">
      <button className="accounts-button" type="button" disabled={busy} onClick={onCancel}><X size={16} />取消</button>
      <button className="accounts-button accounts-button--primary" type="submit" disabled={busy || !nodesReady}
        title={!nodesReady ? "请先成功读取服务器清单" : undefined}>
        {account ? <Check size={16} /> : <UserPlus size={16} />}{account ? "保存授权" : "创建账号"}
      </button>
    </div>
  </form>;
}
