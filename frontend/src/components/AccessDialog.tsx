import { useEffect, useRef, useState } from "react";
import type { ReactNode, RefObject } from "react";

type AccessDialogProps = {
  open: boolean;
  labelledBy: string;
  className?: string;
  initialFocus: RefObject<HTMLElement>;
  onClose: () => void;
  children: ReactNode;
};

export function AccessDialog({ open, labelledBy, className = "", initialFocus, onClose, children }: AccessDialogProps) {
  const [present, setPresent] = useState(open);
  const panel = useRef<HTMLElement>(null);

  useEffect(() => {
    if (open) { setPresent(true); return; }
    const timer = window.setTimeout(() => setPresent(false), window.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 140);
    return () => window.clearTimeout(timer);
  }, [open]);

  useEffect(() => {
    if (!open) return;
    const previous = document.activeElement as HTMLElement | null;
    initialFocus.current?.focus();
    const focusTimer = window.setTimeout(() => initialFocus.current?.focus(), 0);
    return () => {
      window.clearTimeout(focusTimer);
      // A prompt may hand focus directly to the password dialog instead of the page.
      window.setTimeout(() => {
        const successor = Array.from(document.querySelectorAll<HTMLElement>('[role="dialog"]'))
          .find(element => !element.closest('[aria-hidden="true"]'));
        if (successor) {
          if (!successor.contains(document.activeElement)) successor.querySelector<HTMLElement>('button:not(:disabled), input:not(:disabled)')?.focus();
          return;
        }
        if (previous?.isConnected) previous.focus();
      }, 0);
    };
  }, [open, initialFocus]);

  if (!open && !present) return null;

  return <div className={`overlay overlay--center access-overlay${open ? "" : " access-overlay--closing"}`}
    ref={element => { element?.toggleAttribute("inert", !open); }}
    aria-hidden={open ? undefined : true}
    onMouseDown={event => { if (open && event.target === event.currentTarget) onClose(); }}
    onKeyDown={event => {
      if (!open) return;
      if (event.key === "Escape") { event.stopPropagation(); onClose(); }
      if (event.key === "Tab") {
        const controls = Array.from(panel.current?.querySelectorAll<HTMLElement>('button:not(:disabled), input:not(:disabled), a[href], [tabindex="0"]') ?? []);
        const first = controls[0], last = controls[controls.length - 1];
        if (!first) { event.preventDefault(); panel.current?.focus(); return; }
        if (event.shiftKey && (document.activeElement === first || !panel.current?.contains(document.activeElement))) {
          event.preventDefault(); last.focus();
        } else if (!event.shiftKey && (document.activeElement === last || !panel.current?.contains(document.activeElement))) {
          event.preventDefault(); first.focus();
        }
      }
    }}>
    <section ref={panel} className={`unlock-dialog access-dialog ${className}`} role="dialog" aria-modal="true"
      aria-labelledby={labelledBy} tabIndex={-1}>{children}</section>
  </div>;
}
