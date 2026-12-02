import { AlertTriangle, CheckCircle2, LoaderCircle, RefreshCw, ShieldCheck } from "lucide-react";
import type { ConfigurationDriftView } from "../api/client";

const labels: Record<ConfigurationDriftView["status"], string> = {
  UNCHECKED: "未检查", MATCHED: "配置一致", CHANGED: "检测到变化", UNAVAILABLE: "无法检查",
};

export function SettingsCorePanel({ view, loading, saving, onCheck, onRevalidate, byComponent=false }: {
  view: ConfigurationDriftView | null; loading: boolean; saving: boolean;
  onCheck: () => void; onRevalidate: (component?:ConfigurationDriftView["components"][number]["key"]) => void; byComponent?:boolean;
}) {
  const healthy = view?.status === "MATCHED";
  return <section className="settings-panel" aria-label="核心配置">
    <header><div><h2>核心配置</h2><span className="settings-path">{view?.applicationConfigPath || "未配置 application.yml"}</span></div>
      <span className={`settings-state ${healthy ? "is-ok" : view?.status === "CHANGED" ? "is-warn" : ""}`}>
        {healthy ? <CheckCircle2 size={14} /> : view?.status === "CHANGED" ? <AlertTriangle size={14} /> : null}
        {view ? labels[view.status] : "正在读取"}</span></header>
    {loading && !view ? <div className="settings-loading"><LoaderCircle className="is-spinning" size={18} />正在读取</div> :
      <div className="config-drift-list">{view?.components.map((component) => {
        const matched = component.status === "MATCHED" || component.status === "NOT_APPLICABLE";
        return <article className={`config-drift-row ${matched ? "is-matched" : "is-changed"}`} key={component.key}>
          <div className="config-drift-name"><span>{component.label}</span><strong>{component.message}</strong></div>
          <div className="config-drift-values"><div><span>已保存</span><code>{component.savedSummary || "-"}</code></div>
            <div><span>当前文件</span><code>{component.currentSummary || "-"}</code></div></div>
          {byComponent && !matched && <button type="button" className="button" disabled={saving} onClick={()=>onRevalidate(component.key)}>重新验证{component.label}</button>}
        </article>;
      })}</div>}
    <footer className="settings-panel-actions"><span>{view?.checkedAt ? `检查于 ${new Date(view.checkedAt).toLocaleString()}` : ""}</span><div>
      <button className="button" type="button" disabled={saving} onClick={onCheck}><RefreshCw size={15} />重新检查</button>
      <button className="button button--primary" type="button" disabled={saving || view?.status === "MATCHED"}
        onClick={()=>onRevalidate()}>{saving ? <LoaderCircle className="is-spinning" size={15} /> : <ShieldCheck size={15} />}重新验证</button>
    </div></footer>
  </section>;
}
