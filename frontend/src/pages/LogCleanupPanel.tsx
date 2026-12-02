import type {CleanupClient} from "../features/logs/centerLogClient";
import { useEffect, useState } from "react";
import { Clock3, Eye, Save, Trash2, X } from "lucide-react";
import {
  api, type LogCleanupPreview, type LogCleanupRule, type LogCleanupRun, type LogCleanupView,
} from "../api/client";

type Scope = "app" | "tomcat";
type Props = {
  client?:CleanupClient;
  csrfToken: string;
  unlocked: boolean;
  unlockToken: string;
  windowId: string;
  onRequireUnlock: () => void;
};

export function LogCleanupPanel({ client=api,csrfToken, unlocked, unlockToken, windowId, onRequireUnlock }: Props) {
  const [view, setView] = useState<LogCleanupView | null>(null);
  const [rules, setRules] = useState<Record<Scope, LogCleanupRule>>({
    app: { enabled: false, retentionDays: 60, dailyTime: "00:00" },
    tomcat: { enabled: false, retentionDays: 60, dailyTime: "00:00" },
  });
  const [previews, setPreviews] = useState<Partial<Record<Scope, LogCleanupPreview>>>({});
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [confirmScope, setConfirmScope] = useState<Scope | null>(null);

  const applyView = (next: LogCleanupView) => {
    setView(next);
    setRules({ app: next.application, tomcat: next.tomcat });
  };

  useEffect(() => {
    let active = true;
    client.logCleanup().then((next) => { if (active) applyView(next); })
      .catch((reason) => { if (active) setError(message(reason, "日志清理设置读取失败")); });
    return () => { active = false; };
  }, [client]);

  const updateRule = (scope: Scope, patch: Partial<LogCleanupRule>) => {
    setRules((current) => ({ ...current, [scope]: { ...current[scope], ...patch } }));
    setPreviews((current) => ({ ...current, [scope]: undefined }));
    setNotice(null);
  };

  const preview = async (scope: Scope) => {
    setBusy(`${scope}:preview`);
    setError(null);
    try {
      const result = await client.previewLogCleanup(scope, rules[scope].retentionDays, csrfToken);
      setPreviews((current) => ({ ...current, [scope]: result }));
    } catch (reason) { setError(message(reason, "清理范围预览失败")); }
    finally { setBusy(null); }
  };

  const reportFailure=(reason:unknown,fallback:string)=>{
    setError(message(reason,fallback));
    if((reason as {code?:string})?.code==="SECONDARY_UNLOCK_REQUIRED") onRequireUnlock();
  };
  const save = async (scope: Scope) => {
    if (!unlocked || !unlockToken) { onRequireUnlock(); return; }
    setBusy(`${scope}:save`);
    setError(null);
    try {
      applyView(await client.saveLogCleanup(scope, rules[scope], csrfToken, windowId, unlockToken));
      setNotice(`${scope === "app" ? "应用" : "Tomcat"}日志清理设置已保存`);
    } catch (reason) { reportFailure(reason,"清理设置保存失败"); }
    finally { setBusy(null); }
  };

  const requestRun = (scope: Scope) => {
    if (!unlocked || !unlockToken) { onRequireUnlock(); return; }
    setConfirmScope(scope);
    if (!previews[scope]) void preview(scope);
  };

  const run = async () => {
    if (!confirmScope) return;
    const scope = confirmScope;
    setBusy(`${scope}:run`);
    setError(null);
    try {
      const result = await client.runLogCleanup(scope, rules[scope].retentionDays, csrfToken,
        windowId, unlockToken, true);
      const refreshed = await client.logCleanup();
      applyView(refreshed);
      setPreviews((current) => ({ ...current, [scope]: undefined }));
      setNotice(`清理完成：删除 ${result.deletedFiles} 个文件，释放 ${formatBytes(result.releasedBytes)}`);
      setConfirmScope(null);
    } catch (reason) { reportFailure(reason,"日志清理执行失败"); }
    finally { setBusy(null); }
  };

  if (!view) return <div className="cleanup-state">{error ?? "正在读取清理设置"}</div>;

  return <div className="cleanup-panel">
    {(error || notice) && <div className={`cleanup-feedback${error ? " is-error" : ""}`} role={error ? "alert" : "status"}>
      <span>{error ?? notice}</span><button className="icon-button" aria-label="关闭提示" onClick={() => { setError(null); setNotice(null); }}><X size={15} /></button>
    </div>}
    <div className="cleanup-rules">
      <CleanupRuleCard scope="app" title="应用日志" root={view.applicationRoot} rule={rules.app}
        preview={previews.app} nextRun={view.applicationNextRun} busy={busy}
        onChange={(patch) => updateRule("app", patch)} onPreview={() => void preview("app")}
        onSave={() => void save("app")} onRun={() => requestRun("app")} />
      <CleanupRuleCard scope="tomcat" title="Tomcat 日志" root={view.tomcatRoot} rule={rules.tomcat}
        preview={previews.tomcat} nextRun={view.tomcatNextRun} busy={busy}
        onChange={(patch) => updateRule("tomcat", patch)} onPreview={() => void preview("tomcat")}
        onSave={() => void save("tomcat")} onRun={() => requestRun("tomcat")} />
    </div>
    <CleanupRuns runs={view.recentRuns} />
    {confirmScope && <div className="log-dialog-backdrop" role="presentation">
      <div className="log-dialog cleanup-confirm" role="dialog" aria-modal="true" aria-labelledby="cleanup-confirm-title">
        <div className="log-dialog__header"><strong id="cleanup-confirm-title">确认清理{confirmScope === "app" ? "应用" : "Tomcat"}日志</strong><button className="icon-button" aria-label="关闭" onClick={() => setConfirmScope(null)}><X size={17} /></button></div>
        <div className="cleanup-confirm__summary">
          <strong>{previews[confirmScope]?.candidates.length ?? "-"} 个文件</strong>
          <span>{previews[confirmScope] ? formatBytes(previews[confirmScope]!.candidateBytes) : "正在计算范围"}</span>
        </div>
        <div className="cleanup-confirm__path">{previews[confirmScope]?.root ?? rootFor(view, confirmScope)}</div>
        <div className="log-dialog__actions"><button onClick={() => setConfirmScope(null)}>取消</button><button className="is-danger" disabled={busy !== null || !previews[confirmScope]} onClick={() => void run()}>{busy === `${confirmScope}:run` ? "正在清理" : "确认清理"}</button></div>
      </div>
    </div>}
  </div>;
}

function CleanupRuleCard({ scope, title, root, rule, preview, nextRun, busy, onChange, onPreview, onSave, onRun }: {
  scope: Scope; title: string; root: string | null; rule: LogCleanupRule; preview?: LogCleanupPreview;
  nextRun: string | null; busy: string | null; onChange: (patch: Partial<LogCleanupRule>) => void;
  onPreview: () => void; onSave: () => void; onRun: () => void;
}) {
  const available = Boolean(root);
  return <section className={`cleanup-rule${available ? "" : " is-disabled"}`} aria-label={`${title}清理设置`}>
    <header><div><strong>{title}</strong><span className={`cleanup-rule__status${rule.enabled && available ? " is-active" : ""}`}>{!available ? "不可用" : rule.enabled ? "自动清理已开启" : "自动清理未开启"}</span></div>
      <label className="switch-control"><input type="checkbox" checked={rule.enabled} disabled={!available} onChange={(event) => onChange({ enabled: event.target.checked })} /><span />启用</label>
    </header>
    <div className="cleanup-rule__path" title={root ?? "未配置可用目录"}>{root ?? "未配置可用目录"}</div>
    <div className="cleanup-fields">
      <label>保留天数<input aria-label={`${title}保留天数`} type="number" min="1" max="3650" value={rule.retentionDays} disabled={!available} onChange={(event) => onChange({ retentionDays: Number(event.target.value) })} /></label>
      <label>每日执行<input aria-label={`${title}每日执行时间`} type="time" value={rule.dailyTime} disabled={!available} onChange={(event) => onChange({ dailyTime: event.target.value })} /></label>
    </div>
    <div className="cleanup-scope">
      <span>预计清理</span><strong>{preview ? `${preview.candidates.length} 个文件` : "尚未预览"}</strong>
      <small>{preview ? formatBytes(preview.candidateBytes) : nextRun ? `下次 ${formatDateTime(nextRun)}` : ""}</small>
    </div>
    {preview && preview.candidates.length > 0 && <div className="cleanup-candidates">
      {preview.candidates.slice(0, 4).map((file) => <div key={file.path}><span title={file.path}>{file.fileName}</span><small>{file.effectiveDate} · {formatBytes(file.sizeBytes)}</small></div>)}
      {preview.candidates.length > 4 && <div className="cleanup-candidates__more">另有 {preview.candidates.length - 4} 个文件</div>}
    </div>}
    <footer>
      <button disabled={!available || busy !== null} onClick={onPreview}><Eye size={15} />{busy === `${scope}:preview` ? "正在预览" : "预览范围"}</button>
      <button disabled={!available || busy !== null} onClick={onSave}><Save size={15} />{busy === `${scope}:save` ? "正在保存" : "保存设置"}</button>
      <button className="is-danger-quiet" disabled={!available || busy !== null} onClick={onRun}><Trash2 size={15} />立即清理</button>
    </footer>
  </section>;
}

function CleanupRuns({ runs }: { runs: LogCleanupRun[] }) {
  return <section className="cleanup-history" aria-label="清理记录"><header><strong>清理记录</strong><span>最近 {Math.min(runs.length, 100)} 条</span></header>
    {runs.length === 0 ? <div className="cleanup-history__empty">暂无清理记录</div> : <div className="cleanup-history__table">
      <div className="cleanup-history__head"><span>时间</span><span>范围</span><span>触发方式</span><span>结果</span><span>删除</span><span>释放空间</span></div>
      {runs.map((run) => <div className="cleanup-history__row" key={run.id} title={run.error ?? undefined}>
        <span><Clock3 size={13} />{formatDateTime(run.startedAt)}</span><span>{run.scope === "app" ? "应用日志" : "Tomcat 日志"}</span>
        <span>{run.trigger === "SCHEDULED" ? "定时" : "手动"}</span><span className={run.status === "SUCCEEDED" ? "is-success" : "is-failed"}>{run.status === "SUCCEEDED" ? "成功" : "失败"}</span>
        <span>{run.deletedFiles} 个</span><span>{formatBytes(run.releasedBytes)}</span>
      </div>)}
    </div>}
  </section>;
}

function rootFor(view: LogCleanupView, scope: Scope) { return scope === "app" ? view.applicationRoot : view.tomcatRoot; }
function formatDateTime(value: string) { return new Date(value).toLocaleString("zh-CN", { hour12: false }); }
function formatBytes(bytes: number) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 ** 2) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 ** 3) return `${(bytes / 1024 ** 2).toFixed(1)} MB`;
  return `${(bytes / 1024 ** 3).toFixed(1)} GB`;
}
function message(reason: unknown, fallback: string) { return reason instanceof Error ? reason.message : fallback; }
