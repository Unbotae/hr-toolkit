import { LockKeyhole, X } from "lucide-react";
import { FormEvent, useEffect, useRef, useState } from "react";
import { AccessDialog } from "./AccessDialog";

type UnlockDialogProps = {
  open: boolean;
  nodeScoped?: boolean;
  onClose: () => void;
  onUnlock: (password: string) => Promise<void>;
  onForgotPassword: () => void;
};

export function UnlockDialog({ open, nodeScoped = false, onClose, onUnlock, onForgotPassword }: UnlockDialogProps) {
  const title = nodeScoped ? "启用运维包" : "解锁运维操作";
  const inputRef = useRef<HTMLInputElement>(null);
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const generation = useRef(0);

  useEffect(() => {
    generation.current += 1;
    if (!open) return;
    setPassword("");
    setError(null);
    setSubmitting(false);
  }, [open]);

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (!password.trim() || submitting) return;
    setError(null);
    setSubmitting(true);
    const requestGeneration = generation.current;
    try {
      await onUnlock(password);
    } catch (reason) {
      if (requestGeneration !== generation.current) return;
      setError(reason instanceof Error ? reason.message : "解锁失败");
      setSubmitting(false);
      window.setTimeout(() => { if (requestGeneration === generation.current) inputRef.current?.focus(); }, 0);
    }
  };

  return (
    <AccessDialog open={open} labelledBy="unlock-title" initialFocus={inputRef} onClose={onClose}>
        <div className="unlock-dialog__header">
          <span className="unlock-dialog__icon"><LockKeyhole size={20} /></span>
          <div><h2 id="unlock-title">{title}</h2><span>仅在当前浏览器窗口生效</span></div>
          <button className="icon-button" type="button" aria-label="关闭解锁窗口" title="关闭" onClick={onClose}><X size={18} /></button>
        </div>
        <form onSubmit={submit}>
          <p className="unlock-dialog__warning">{nodeScoped
            ? "验证二级密码后会启动本节点的临时运维进程，开放升级、备份等页面。当前窗口 30 分钟没有运维操作后将自动锁定。"
            : "解锁后，你将可以执行会影响服务器运行状态的操作，包括服务启停、数据库更新、配置修改、缓存清理等。部分操作可能导致服务中断、数据变更或配置立即生效。请确认操作目标和影响范围无误后继续。"}</p>
          <label htmlFor="secondary-password">二级密码</label>
          <input
            ref={inputRef}
            id="secondary-password"
            type="password"
            value={password}
            onChange={(event) => { setPassword(event.target.value); setError(null); }}
            autoComplete="current-password"
            disabled={submitting}
            aria-invalid={error ? "true" : undefined}
            aria-describedby={error ? "secondary-password-error" : undefined}
          />
          {error ? <p className="unlock-dialog__error" id="secondary-password-error" role="alert">{error}</p> : null}
          <div className="unlock-dialog__actions">
            <button className="text-button" type="button" disabled={submitting} onClick={onForgotPassword}>忘记密码</button>
            <span />
            <button className="button button--secondary" type="button" onClick={onClose} disabled={submitting}>取消</button>
            <button className="button button--primary" type="submit" disabled={!password.trim() || submitting}>
              {submitting ? "正在校验" : title}
            </button>
          </div>
        </form>
    </AccessDialog>
  );
}
