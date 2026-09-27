import { FormEvent, useState } from "react";
import { LockKeyhole } from "lucide-react";
import { api, type BootstrapState } from "../api/client";
import "./onboarding.css";

export function LoginPage({ onAuthenticated }: { onAuthenticated: (state: BootstrapState) => void }) {
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setSubmitting(true);
    setError(null);
    try {
      onAuthenticated(await api.login(username, password));
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "登录失败");
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <main className="login-page">
      <section className="login-panel" aria-labelledby="login-title">
        <div className="product-sign"><span>HR</span><strong>HR 运维工作台</strong></div>
        <div className="login-heading">
          <div className="login-icon"><LockKeyhole size={20} /></div>
          <div><h1 id="login-title">登录工作台</h1><p>使用本机工作台账号登录</p></div>
        </div>
        <form onSubmit={submit}>
          <label>用户名<input autoComplete="username" value={username} onChange={(event) => setUsername(event.target.value)} /></label>
          <label>密码<input type="password" autoComplete="current-password" value={password} onChange={(event) => setPassword(event.target.value)} /></label>
          {error && <div className="form-error" role="alert">{error}</div>}
          <button className="primary-action" type="submit" disabled={submitting || !username || !password}>
            {submitting ? "正在登录" : "登录"}
          </button>
        </form>
      </section>
    </main>
  );
}
