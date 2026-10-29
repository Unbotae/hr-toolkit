import { LockKeyhole, X } from "lucide-react";
import { useRef } from "react";
import { AccessDialog } from "./AccessDialog";

export function UnlockRequiredDialog({ open, target, onClose, onUnlock }: { open: boolean; target: string; onClose: () => void; onUnlock: () => void }) {
  const confirm = useRef<HTMLButtonElement>(null);
  return <AccessDialog open={open} labelledBy="unlock-required-title" className="unlock-required" initialFocus={confirm} onClose={onClose}>
      <div className="unlock-required__body">
        <span className="unlock-dialog__icon"><LockKeyhole size={21} /></span>
        <div><h2 id="unlock-required-title">请先解锁二级功能</h2><p>{target}</p></div>
        <button className="icon-button" type="button" aria-label="关闭提示" title="关闭" onClick={onClose}><X size={18} /></button>
      </div>
      <div className="unlock-required__actions">
        <button className="button button--secondary" type="button" onClick={onClose}>取消</button>
        <button ref={confirm} className="button button--primary" type="button" onClick={onUnlock}>立即解锁</button>
      </div>
  </AccessDialog>;
}
