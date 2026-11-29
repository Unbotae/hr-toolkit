import { FormEvent, useRef, useState } from "react";
import { api } from "../api/client";

export function CenterSetupForm({ onCompleted }: { onCompleted: () => void }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef(false);

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (pending.current) return;
    setError("");
    const fields = new FormData(event.currentTarget);
    const code = String(fields.get("code")).trim();
    const username = String(fields.get("username")).trim();
    const password = String(fields.get("password"));
    if (password !== fields.get("confirmation")) {
      setError("两次输入的密码不一致");
      return;
    }
    pending.current = true;
    setBusy(true);
    try {
      await api.setupCenter(code, username, password);
      onCompleted();
    } catch (failure) {
      if (failure instanceof Error && "code" in failure && failure.code === "CENTER_ALREADY_CONFIGURED") {
        onCompleted();
      } else {
        setError(failure instanceof Error ? failure.message : "设置未完成，请重试");
      }
    } finally {
      pending.current = false;
      setBusy(false);
    }
  };

  return <>
    <h1 id="login-title">设置主控管理员</h1>
    <form className="center-setup" onSubmit={submit} aria-busy={busy}>
      <div className="login-field">
        <label htmlFor="center-setup-code">首次设置码</label>
        <input id="center-setup-code" name="code" type="password" autoComplete="off" maxLength={64}
          placeholder="粘贴主控启动时显示的设置码" required disabled={busy} />
      </div>
      <div className="login-field">
        <label htmlFor="center-setup-user">用户名</label>
        <input id="center-setup-user" name="username" autoComplete="username" maxLength={64} required disabled={busy} />
      </div>
      <div className="login-field">
        <label htmlFor="center-setup-password">密码</label>
        <input id="center-setup-password" name="password" type="password" autoComplete="new-password" minLength={8}
          maxLength={128} placeholder="8 至 128 个字符" required disabled={busy} />
      </div>
      <div className="login-field">
        <label htmlFor="center-setup-confirmation">确认密码</label>
        <input id="center-setup-confirmation" name="confirmation" type="password" autoComplete="new-password"
          maxLength={128} required disabled={busy} />
      </div>
      {error && <p className="login-field-error" role="alert">{error}</p>}
      <button className="login-primary" type="submit" disabled={busy}>{busy ? "正在保存" : "保存并前往登录"}</button>
    </form>
  </>;
}
