import { useRef, useState, type FormEvent } from "react";
import { Check, LoaderCircle } from "lucide-react";
import type { CenterApi } from "../../api/center";

export function FirstLoginPage({ step, api, onRefresh }: { step: "login" | "secondary"; api: CenterApi; onRefresh: () => Promise<void> }) {
  const [currentPassword, setCurrentPassword] = useState("");
  const [nextPassword, setNextPassword] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const locked = useRef(false);
  const login = step === "login";

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (locked.current) return;
    if (!currentPassword || !nextPassword || nextPassword !== confirmation) { setError("请填写密码，并确保两次新密码一致"); return; }
    if (login && currentPassword === nextPassword) { setError("新登录密码不能与当前登录密码相同"); return; }
    locked.current = true; setBusy(true); setError(null);
    try {
      if (login) await api.changePassword(currentPassword, nextPassword);
      else await api.setupSecondary(currentPassword, nextPassword);
      setCurrentPassword(""); setNextPassword(""); setConfirmation("");
      await onRefresh();
    } catch { setError(login ? "登录密码修改失败，请检查当前密码和新密码要求后重试" : "二级密码设置失败，请检查登录密码和二级密码要求后重试"); }
    finally { locked.current = false; setBusy(false); }
  }
  return <section className="center-first-login" aria-labelledby="center-password-title">
    <h1 id="center-password-title">{login ? "修改初始登录密码" : "设置个人二级密码"}</h1>
    <form onSubmit={submit} aria-busy={busy}>
      <fieldset disabled={busy}>
        <label>{login ? "当前登录密码" : "登录密码"}<input autoFocus type="password" required autoComplete="current-password"
          value={currentPassword} onChange={event => setCurrentPassword(event.target.value)} /></label>
        <label>{login ? "新登录密码" : "二级密码"}<input type="password" required autoComplete="new-password"
          value={nextPassword} onChange={event => setNextPassword(event.target.value)} /></label>
        <label>{login ? "确认新登录密码" : "确认二级密码"}<input type="password" required autoComplete="new-password"
          value={confirmation} onChange={event => setConfirmation(event.target.value)} /></label>
      </fieldset>
      {error && <p className="center-error" role="alert">{error}</p>}
      <button className="center-button center-button--primary" type="submit" disabled={busy}>
        {busy ? <LoaderCircle size={16} className="center-spin" /> : <Check size={16} />}{login ? "修改登录密码" : "设置二级密码"}
      </button>
    </form>
  </section>;
}
