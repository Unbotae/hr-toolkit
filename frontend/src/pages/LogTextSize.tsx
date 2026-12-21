import { useState, type CSSProperties } from "react";
import { Minus, Plus } from "lucide-react";

const storageKey = "hr-toolkit.logs.fontSize";
const min = 10, max = 22, defaultSize = 12;

function savedSize() {
  try {
    const value = Number(localStorage.getItem(storageKey));
    if (Number.isInteger(value) && value >= min && value <= max) return value;
  } catch { /* Allow resizing when browser storage is disabled. */ }
  return defaultSize;
}

export function useLogTextSize() {
  const [size, setSize] = useState(savedSize);
  function change(next: number) {
    setSize(next);
    try { localStorage.setItem(storageKey, String(next)); } catch { /* Session only. */ }
  }
  const style = { "--log-font-size": size + "px" } as CSSProperties;
  const controls = (
    <div className="log-text-size" role="group" aria-label="日志字号">
      <span>字号</span>
      <button type="button" title="缩小日志字号" aria-label="缩小日志字号"
        disabled={size <= min} onClick={() => change(size - 1)}><Minus size={14} /></button>
      <button type="button" title="恢复默认字号" aria-label="恢复默认字号"
        onClick={() => change(defaultSize)}><span aria-live="polite">{size}px</span></button>
      <button type="button" title="放大日志字号" aria-label="放大日志字号"
        disabled={size >= max} onClick={() => change(size + 1)}><Plus size={14} /></button>
    </div>
  );
  return { size, style, controls };
}
