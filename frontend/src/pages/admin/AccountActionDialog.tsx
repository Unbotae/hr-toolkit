import { useId, useRef, useState, type FormEvent } from "react";
import { AlertTriangle, Check, X } from "lucide-react";
import { AccessDialog } from "../../components/AccessDialog";
import type { Account, AccountsApi } from "./contracts";

export type AccountAction = "disable" | "enable" | "delete" | "login" | "secondary";
export const actionLabels: Record<AccountAction, string> = {
  disable: "停用", enable: "启用", delete: "删除", login: "重置登录密码", secondary: "重置二级密码",
};
const impacts: Record<AccountAction, string> = {
  disable: "禁止新增任务，终端立即断开；非终端任务等待安全结束后停用。",
  enable: "恢复该账号在现有服务器范围和业务功能内的访问权限。",
  delete: "用户名永久保留，不能重新创建同名账号；历史记录不删除。禁止新增任务，终端立即断开；非终端任务等待安全结束后删除。",
  login: "下次登录须修改初始登录密码，个人二级密码不受影响。",
  secondary: "个人二级密码将失效，由账号本人重新设置；登录密码不受影响。",
};

export function AccountActionDialog({ account, action, api, onSaved, onClose }: {
  account: Account; action: AccountAction; api: AccountsApi; onSaved: () => void; onClose: () => void;
}) {
  const titleId = useId();
  const cancel = useRef<HTMLButtonElement>(null);
  const locked = useRef(false);
  const [busy, setBusy] = useState(false);
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const label = actionLabels[action];
  const reset = action === "login" || action === "secondary";
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (locked.current) return;
    if (action === "login" && !password.trim()) { setError("请填写新的初始登录密码"); return; }
    locked.current = true; setBusy(true); setError(null);
    try {
      switch (action) {
        case "login": await api.resetLoginPassword(account.id, password); break;
        case "secondary": await api.resetSecondaryPassword(account.id); break;
        case "disable": await api.disableAccount(account.id); break;
        case "enable": await api.enableAccount(account.id); break;
        case "delete": await api.deleteAccount(account.id); break;
      }
      setPassword(""); onSaved();
    } catch { setError("操作失败，请刷新账号状态后重试"); }
    finally { locked.current = false; setBusy(false); }
  }
  return <AccessDialog open labelledBy={titleId} initialFocus={cancel} onClose={() => { if (!locked.current) onClose(); }} className="accounts-dialog">
    <form onSubmit={submit} aria-busy={busy}>
      <h2 id={titleId}>{reset ? label : `${label}账号`}：{account.username}</h2>
      <p className="accounts-impact"><AlertTriangle size={18} aria-hidden="true" />{impacts[action]}</p>
      {action === "login" && <label className="accounts-password">新初始登录密码<input required type="password" autoComplete="new-password"
        disabled={busy} value={password} onChange={event => setPassword(event.target.value)} /></label>}
      {error && <p className="accounts-error" role="alert">{error}</p>}
      <div className="accounts-form-actions">
        <button ref={cancel} type="button" className="accounts-button" disabled={busy} onClick={onClose}><X size={16} />取消</button>
        <button type="submit" className={`accounts-button ${action === "delete" || action === "disable" ? "accounts-button--danger" : "accounts-button--primary"}`} disabled={busy}>
          <Check size={16} />{reset ? "确认重置" : `确认${label}`}
        </button>
      </div>
    </form>
  </AccessDialog>;
}
