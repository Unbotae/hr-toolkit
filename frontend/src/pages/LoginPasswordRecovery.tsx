import { FormEvent, useEffect, useRef, useState } from "react";
import { CircleAlert, Eye, EyeOff, LoaderCircle } from "lucide-react";
import { api } from "../api/client";
import "./login-recovery.css";

export function LoginPasswordRecovery({ initialAccount, onBack }: {
  initialAccount: string;
  onBack: (account: string, completed?: boolean) => void;
}) {
  const [step, setStep] = useState<0 | 1 | 2>(0);
  const [account, setAccount] = useState(initialAccount);
  const [question, setQuestion] = useState("");
  const [answer, setAnswer] = useState("");
  const [password, setPassword] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [visible, setVisible] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const resetToken = useRef("");
  const pending = useRef(false);
  const generation = useRef(0);
  const active = useRef(true);
  const firstInput = useRef<HTMLInputElement>(null);

  useEffect(() => {
    active.current = true;
    return () => { active.current = false; generation.current += 1; resetToken.current = ""; };
  }, []);
  useEffect(() => { firstInput.current?.focus(); }, [step]);

  const clearSecrets = () => {
    resetToken.current = ""; setAnswer(""); setPassword(""); setConfirmation(""); setVisible(false);
  };
  const restart = () => {
    generation.current += 1; pending.current = false; setBusy(false);
    clearSecrets(); setQuestion(""); setError(""); setStep(0);
  };
  const back = () => { restart(); onBack(account); };

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (pending.current) return;
    setError("");
    if (step === 0 && !account.trim()) { setError("请输入用户名"); firstInput.current?.focus(); return; }
    if (step === 1 && !answer.trim()) { setError("请输入安全问题答案"); firstInput.current?.focus(); return; }
    if (step === 2) {
      if (!resetToken.current) { restart(); return; }
      if (password.length < 8) { setError("新密码至少 8 位"); firstInput.current?.focus(); return; }
      if (password !== confirmation) { setError("两次输入的密码不一致"); return; }
    }
    const requestGeneration = generation.current;
    const current = () => active.current && generation.current === requestGeneration;
    pending.current = true; setBusy(true);
    try {
      if (step === 0) {
        const result = await api.loginRecoveryQuestion(account.trim());
        if (!current()) return;
        if (!result.question?.trim()) throw new Error("该账号未设置安全问题");
        setAccount(account.trim()); setQuestion(result.question); setStep(1);
      } else if (step === 1) {
        const result = await api.verifyLoginRecovery(account, answer);
        if (!current()) return;
        if (!result.resetToken) throw new Error("未取得重置凭证，请重新验证");
        resetToken.current = result.resetToken; setAnswer(""); setVisible(false); setStep(2);
      } else {
        await api.resetLoginPassword(account, resetToken.current, password, confirmation);
        if (!current()) return;
        clearSecrets(); onBack(account, true);
      }
    } catch (reason) {
      if (!current()) return;
      setAnswer(""); setPassword(""); setConfirmation(""); setVisible(false);
      setError(reason instanceof Error ? reason.message : "请求失败，请重试");
    } finally {
      if (current()) { pending.current = false; setBusy(false); }
    }
  };

  const passwordInput = (id: string, label: string, value: string, update: (value: string) => void, first = false) => (
    <div className={`login-field${first ? "" : " login-confirm-field"}`}>
      <label htmlFor={id}>{label}</label>
      <div className="login-password-control">
        <input ref={first ? firstInput : undefined} id={id} type={visible ? "text" : "password"} required minLength={8}
          autoComplete="new-password" disabled={busy} value={value} placeholder={first ? "请输入新密码" : "再次输入新密码"}
          onChange={event => { update(event.target.value); setError(""); }} aria-describedby="login-recovery-error" />
        {first && <button type="button" className="login-eye" disabled={busy} aria-label={visible ? "隐藏新密码" : "显示新密码"}
          title={visible ? "隐藏新密码" : "显示新密码"} aria-pressed={visible} onClick={() => setVisible(!visible)}>
          {visible ? <EyeOff size={18} /> : <Eye size={18} />}
        </button>}
      </div>
    </div>
  );

  return <div className="login-recovery">
    <h1 id="login-title">{["找回工作台密码", "验证安全问题", "设置新密码"][step]}</h1>
    <form noValidate onSubmit={submit} aria-busy={busy}>
      {step === 0 && <div className="login-field">
        <label htmlFor="login-recovery-account">用户名</label>
        <input ref={firstInput} id="login-recovery-account" required value={account} disabled={busy}
          onChange={event => { clearSecrets(); setAccount(event.target.value); setError(""); setQuestion(""); }}
          placeholder="请输入工作台账号" autoComplete="username" autoCapitalize="none" spellCheck={false} aria-describedby="login-recovery-error" />
        <p className="login-recovery-help">使用初始化时设置的安全问题找回密码。</p>
      </div>}
      {step === 1 && <>
        <div className="login-question"><span>安全问题</span><p>{question}</p></div>
        <div className="login-field"><label htmlFor="login-security-answer">安全问题答案</label>
          <input ref={firstInput} id="login-security-answer" type="password" required value={answer} disabled={busy}
            onChange={event => { setAnswer(event.target.value); setError(""); }} placeholder="请输入答案" autoComplete="off"
            aria-describedby="login-recovery-error" />
        </div>
      </>}
      {step === 2 && <>
        {passwordInput("login-new-password", "新密码", password, setPassword, true)}
        {passwordInput("login-confirm-password", "确认新密码", confirmation, setConfirmation)}
      </>}
      <div className="login-recovery-error" id="login-recovery-error" role={error ? "alert" : undefined}>
        {error && <><CircleAlert size={14} aria-hidden="true" />{error}</>}
      </div>
      <button className="login-primary" type="submit" disabled={busy}>
        {busy && <LoaderCircle className="login-spinner" size={18} aria-hidden="true" />}
        {busy ? ["正在获取", "正在验证", "正在重置"][step] : ["下一步", "验证答案", "重置密码"][step]}
      </button>
    </form>
    <div className="login-recovery-navigation">
      {step > 0 && <button className="login-back" type="button" disabled={busy && step === 2} onClick={restart}>更换账号</button>}
      <button className="login-back" type="button" disabled={busy && step === 2} onClick={back}>返回登录</button>
    </div>
  </div>;
}
