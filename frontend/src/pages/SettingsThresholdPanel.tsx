import { LoaderCircle, Save } from "lucide-react";
import type { PlatformSettingsView } from "../api/client";

export function SettingsThresholdPanel({ value, saving, onChange, onSave }: {
  value: PlatformSettingsView["thresholds"] | null; saving: boolean;
  onChange: (value: PlatformSettingsView["thresholds"]) => void; onSave: () => void;
}) {
  if (!value) return <section className="settings-panel"><div className="settings-loading"><LoaderCircle className="is-spinning" size={18} />正在读取</div></section>;
  const set = (key: keyof typeof value, next: number) => onChange({ ...value, [key]: next });
  return <section className="settings-panel" aria-label="资源阈值">
    <header><div><h2>资源阈值</h2><span>达到阈值时进入提醒中心</span></div></header>
    <form onSubmit={(event) => { event.preventDefault(); onSave(); }}>
      <div className="threshold-table">
        <div className="threshold-head"><span>资源</span><span>提醒</span><span>警告</span></div>
        <ThresholdRow label="CPU" reminderLabel="CPU 提醒阈值" warningLabel="CPU 警告阈值"
          reminder={value.cpuReminder} warning={value.cpuWarning}
          onReminder={(next) => set("cpuReminder", next)} onWarning={(next) => set("cpuWarning", next)} />
        <ThresholdRow label="内存" reminderLabel="内存提醒阈值" warningLabel="内存警告阈值"
          reminder={value.memoryReminder} warning={value.memoryWarning}
          onReminder={(next) => set("memoryReminder", next)} onWarning={(next) => set("memoryWarning", next)} />
        <ThresholdRow label="磁盘" reminderLabel="磁盘提醒阈值" warningLabel="磁盘警告阈值"
          reminder={value.diskReminder} warning={value.diskWarning}
          onReminder={(next) => set("diskReminder", next)} onWarning={(next) => set("diskWarning", next)} />
      </div>
      <footer><span></span><button className="button button--primary" disabled={saving} type="submit">
        {saving ? <LoaderCircle className="is-spinning" size={15} /> : <Save size={15} />}保存阈值</button></footer>
    </form>
  </section>;
}

function ThresholdRow({ label, reminderLabel, warningLabel, reminder, warning, onReminder, onWarning }: {
  label: string; reminderLabel: string; warningLabel: string; reminder: number; warning: number;
  onReminder: (value: number) => void; onWarning: (value: number) => void;
}) {
  return <div className="threshold-row"><strong>{label}</strong>
    <label><span className="sr-only">{reminderLabel}</span><input aria-label={reminderLabel} type="number" min={1} max={99}
      value={reminder} onChange={(event) => onReminder(Number(event.target.value))} /><em>%</em></label>
    <label><span className="sr-only">{warningLabel}</span><input aria-label={warningLabel} type="number" min={2} max={100}
      value={warning} onChange={(event) => onWarning(Number(event.target.value))} /><em>%</em></label>
  </div>;
}
