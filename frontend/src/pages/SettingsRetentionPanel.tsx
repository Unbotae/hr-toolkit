import { LoaderCircle, Save } from "lucide-react";
import type { PlatformSettingsView } from "../api/client";

export function SettingsRetentionPanel({ value, saving, onChange, onSave }: {
  value: PlatformSettingsView["retention"] | null; saving: boolean;
  onChange: (value: PlatformSettingsView["retention"]) => void; onSave: () => void;
}) {
  if (!value) return <section className="settings-panel"><div className="settings-loading"><LoaderCircle className="is-spinning" size={18} />正在读取</div></section>;
  return <section className="settings-panel" aria-label="记录保留">
    <header><div><h2>记录保留</h2><span>到期记录由工作台自动清理</span></div></header>
    <form onSubmit={(event) => { event.preventDefault(); onSave(); }}><div className="settings-grid retention-grid">
      <label><span>执行记录保留天数</span><input aria-label="执行记录保留天数" type="number" min={1} max={3650}
        value={value.executionRecordDays} onChange={(event) => onChange({ ...value, executionRecordDays: Number(event.target.value) })} /></label>
      <label><span>提醒记录保留天数</span><input aria-label="提醒记录保留天数" type="number" min={1} max={3650}
        value={value.notificationDays} onChange={(event) => onChange({ ...value, notificationDays: Number(event.target.value) })} /></label>
    </div><footer><span></span><button className="button button--primary" disabled={saving} type="submit">
      {saving ? <LoaderCircle className="is-spinning" size={15} /> : <Save size={15} />}保存设置</button></footer></form>
  </section>;
}
