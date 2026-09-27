import { Info, X } from "lucide-react";

type ToastRegionProps = {
  message: string | null;
  onClose: () => void;
};

export function ToastRegion({ message, onClose }: ToastRegionProps) {
  if (!message) return null;
  return (
    <div className="toast-region" role="status" aria-live="polite">
      <div className="toast"><Info size={17} /><span>{message}</span><button type="button" aria-label="关闭提示" onClick={onClose}><X size={15} /></button></div>
    </div>
  );
}
