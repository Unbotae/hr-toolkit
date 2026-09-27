import { KeyRound, X } from "lucide-react";
import { FormEvent, useEffect, useRef, useState } from "react";

type PasswordResetDialogProps = {
  open: boolean;
  question: string | null;
  loadError: string | null;
  onRetry: () => void;
  onClose: () => void;
  onReset: (answer: string, newPassword: string, confirmation: string) => Promise<void>;
};

export function PasswordResetDialog(props: PasswordResetDialogProps) {
  const answerRef = useRef<HTMLInputElement>(null);
  const [answer, setAnswer] = useState("");
  const [newPassword, setNewPassword] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (!props.open) return;
    setAnswer("");
    setNewPassword("");
    setConfirmation("");
    setError(null);
    setSubmitting(false);
  }, [props.open]);

  useEffect(() => {
    if (props.open && props.question) window.setTimeout(() => answerRef.current?.focus(), 0);
  }, [props.open, props.question]);

  if (!props.open) return null;

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (!answer.trim() || !newPassword || !confirmation || submitting) return;
    if (newPassword !== confirmation) {
      setError("两次输入的二级密码不一致");
      return;
    }
    setError(null);
    setSubmitting(true);
    try {
      await props.onReset(answer, newPassword, confirmation);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "二级密码重置失败");
      setSubmitting(false);
    }
  };

  return (
    <div className="overlay overlay--center">
      <section className="unlock-dialog" role="dialog" aria-modal="true" aria-labelledby="reset-password-title">
        <div className="unlock-dialog__header">
          <span className="unlock-dialog__icon"><KeyRound size={20} /></span>
          <div><h2 id="reset-password-title">重置二级密码</h2><span>通过初始化时设置的安全问题验证</span></div>
          <button className="icon-button" type="button" aria-label="关闭重置窗口" title="关闭" onClick={props.onClose} disabled={submitting}><X size={18} /></button>
        </div>
        {props.loadError ? (
          <div className="password-reset__load-state" role="alert">
            <span>{props.loadError}</span>
            <button className="button button--secondary" type="button" onClick={props.onRetry}>重新读取</button>
          </div>
        ) : !props.question ? (
          <div className="password-reset__load-state" role="status">正在读取安全问题</div>
        ) : (
          <form onSubmit={submit}>
            <div className="password-reset__question"><span>安全问题</span><strong>{props.question}</strong></div>
            <label htmlFor="security-answer">安全问题答案</label>
            <input ref={answerRef} id="security-answer" value={answer} onChange={(event) => { setAnswer(event.target.value); setError(null); }} disabled={submitting} autoComplete="off" />
            <label htmlFor="new-secondary-password">新二级密码</label>
            <input id="new-secondary-password" type="password" value={newPassword} onChange={(event) => { setNewPassword(event.target.value); setError(null); }} disabled={submitting} autoComplete="new-password" />
            <label htmlFor="confirm-secondary-password">确认二级密码</label>
            <input id="confirm-secondary-password" type="password" value={confirmation} onChange={(event) => { setConfirmation(event.target.value); setError(null); }} disabled={submitting} autoComplete="new-password" />
            {error ? <p className="unlock-dialog__error" role="alert">{error}</p> : null}
            <div className="unlock-dialog__actions password-reset__actions">
              <span />
              <button className="button button--secondary" type="button" onClick={props.onClose} disabled={submitting}>取消</button>
              <button className="button button--primary" type="submit" disabled={!answer.trim() || !newPassword || !confirmation || submitting}>
                {submitting ? "正在重置" : "确认重置"}
              </button>
            </div>
          </form>
        )}
      </section>
    </div>
  );
}
