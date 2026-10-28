import { LockKeyhole } from "lucide-react";
import { useEffect, useRef } from "react";

export function UnlockRequiredDialog({ onClose, onUnlock }: { onClose: () => void; onUnlock: () => void }) {
  const confirm = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    const previous = document.activeElement as HTMLElement | null;
    confirm.current?.focus();
    return () => previous?.focus();
  }, []);
  return <div className="overlay overlay--center" onMouseDown={e => { if (e.target === e.currentTarget) onClose(); }}>
    <section className="unlock-dialog unlock-required" role="dialog" aria-modal="true" aria-labelledby="unlock-required-title"
      onKeyDown={e => {
        if (e.key === "Escape") { e.stopPropagation(); onClose(); }
        if (e.key === "Tab") {
          const buttons = e.currentTarget.querySelectorAll<HTMLButtonElement>("button");
          if (!e.shiftKey && document.activeElement === buttons[buttons.length - 1]) { e.preventDefault(); buttons[0]?.focus(); }
          if (e.shiftKey && document.activeElement === buttons[0]) { e.preventDefault(); buttons[buttons.length - 1]?.focus(); }
        }
      }}>
      <span className="unlock-dialog__icon"><LockKeyhole size={20} /></span>
      <h2 id="unlock-required-title">请先解锁二级功能</h2>
      <div className="unlock-required__actions">
        <button className="button button--secondary" type="button" onClick={onClose}>取消</button>
        <button ref={confirm} className="button button--primary" type="button" onClick={onUnlock}>立即解锁</button>
      </div>
    </section>
  </div>;
}
