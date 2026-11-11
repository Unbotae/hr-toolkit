import { FormEvent, useEffect, useRef, useState } from "react";
import { CircleAlert, Eye, EyeOff, LoaderCircle } from "lucide-react";
import { login, type BootstrapState } from "../api/client";
import { lazy, Suspense } from "react";

const LoginPasswordRecovery = (import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? null : lazy(() =>
  import("./LoginPasswordRecovery").then(module => ({ default: module.LoginPasswordRecovery })));
import "./login.css";

const logo = new URL("../assets/login/company-logo.png", import.meta.url).href;
const workbench = new URL("../assets/login/workbench-square.png", import.meta.url).href;

export function LoginPage({ onAuthenticated, runtimeRole }: {
  onAuthenticated: (state: BootstrapState) => void; runtimeRole?: BootstrapState["runtimeRole"] | "LEGACY";
}) {
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const pending = useRef(false);
  const [visible, setVisible] = useState(false);
  const [recovering, setRecovering] = useState(false);
  const [error, setError] = useState("");
  const [invalid, setInvalid] = useState<"username" | "password" | null>(null);
  const [notice, setNotice] = useState("");
  const accountRef = useRef<HTMLInputElement>(null);
  const passwordRef = useRef<HTMLInputElement>(null);
  const helpHeadingRef = useRef<HTMLHeadingElement>(null);
  const helpOpened = useRef(false);
  useEffect(() => {
    if (!recovering && helpOpened.current) accountRef.current?.focus();
  }, [recovering]);
  useEffect(() => {
    if (recovering && runtimeRole === "CENTER") helpHeadingRef.current?.focus();
  }, [recovering, runtimeRole]);
  const clearError = () => { setError(""); setInvalid(null); setNotice(""); };

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (pending.current) return;
    clearError();
    if (!username.trim() || !password) {
      const field = !username.trim() ? "username" : "password";
      setInvalid(field); setError(field === "username" ? "请输入用户名" : "请输入密码");
      (field === "username" ? accountRef : passwordRef).current?.focus();
      return;
    }
    pending.current = true; setBusy(true);
    try {
      const state = await login(username.trim(), password);
      setPassword(""); setVisible(false);
      onAuthenticated(state);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "登录失败");
    } finally {
      pending.current = false; setBusy(false);
    }
  };

  return (
    <div className="login-root"><div className="login-layout">
      <header className="login-brand-header"><div className="login-brand"><img src={logo} alt="新人力" /><span>实施工具箱</span></div></header>
      <main className="login-shell">
        <div className="login-visual" aria-hidden="true"><img className="login-workbench" src={workbench} alt="" /></div>
        <section className="login-entry" aria-labelledby="login-title"><div className="login-entry-inner">
          {recovering && runtimeRole === "CENTER" ? <>
            <h1 ref={helpHeadingRef} id="login-title" tabIndex={-1}>密码帮助</h1>
            <p>普通账号忘记登录密码或二级密码，请联系项目经理分别重置。</p>
            <p>Administrator 密码遗失后，需要由维护人员完整清空中控并重新初始化。</p>
            <button className="login-primary" type="button" onClick={() => setRecovering(false)}>返回登录</button>
          </> : recovering && runtimeRole === "LEGACY" && LoginPasswordRecovery ? <Suspense fallback={null}><LoginPasswordRecovery initialAccount={username} onBack={(account, completed) => {
            setUsername(account); setPassword(""); setVisible(false); clearError();
            setNotice(completed ? "密码已重置，请登录" : ""); setRecovering(false);
          }} /></Suspense> : <>
            <h1 id="login-title">登录工作台</h1>
            <form noValidate onSubmit={submit} aria-busy={busy}>
              <div className="login-field">
                <label htmlFor="login-account">用户名</label>
                <input ref={accountRef} id="login-account" name="username" required value={username}
                  onChange={event => { setUsername(event.target.value); clearError(); }} disabled={busy}
                  placeholder="请输入工作台账号" autoComplete="username" autoCapitalize="none" spellCheck={false}
                  aria-invalid={invalid === "username"} aria-describedby={invalid === "username" ? "login-account-error" : undefined} />
                <div className="login-field-error" id="login-account-error" role={invalid === "username" ? "alert" : undefined}>
                  {invalid === "username" && <><CircleAlert size={14} aria-hidden="true" />{error}</>}
                </div>
              </div>
              <div className="login-field">
                <div className="login-label-row"><label htmlFor="login-password">密码</label>
                  <button className="login-forgot" type="button" disabled={busy || (runtimeRole !== "CENTER" && !(runtimeRole === "LEGACY" && LoginPasswordRecovery))} onClick={() => {
                    setPassword(""); setVisible(false); clearError(); helpOpened.current = true; setRecovering(true);
                  }}>忘记密码</button></div>
                <div className="login-password-control">
                  <input ref={passwordRef} id="login-password" name="password" required type={visible ? "text" : "password"}
                    value={password} onChange={event => { setPassword(event.target.value); clearError(); }} disabled={busy}
                    placeholder="请输入密码" autoComplete="current-password" aria-invalid={invalid === "password"}
                    aria-describedby={error && invalid !== "username" ? "login-password-error" : undefined} />
                  <button className="login-eye" type="button" disabled={busy} aria-label={visible ? "隐藏密码" : "显示密码"}
                    title={visible ? "隐藏密码" : "显示密码"} aria-pressed={visible} onClick={() => setVisible(!visible)}>
                    {visible ? <EyeOff size={18} /> : <Eye size={18} />}
                  </button>
                </div>
                <div className="login-field-error" id="login-password-error" role={error && invalid !== "username" ? "alert" : undefined}>
                  {error && invalid !== "username" && <><CircleAlert size={14} aria-hidden="true" />{error}</>}
                </div>
              </div>
              <button className="login-primary" type="submit" disabled={busy}>
                {busy ? <><LoaderCircle className="login-spinner" size={18} aria-hidden="true" />正在验证</> : "登录"}
              </button>
            </form>
            {notice && <p className="login-notice" role="status">{notice}</p>}
          </>}
        </div></section>
      </main>
      <div className="login-footer-space" aria-hidden="true" />
    </div></div>
  );
}
