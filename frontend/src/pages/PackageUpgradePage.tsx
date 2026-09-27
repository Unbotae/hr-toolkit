import { AlertCircle, Check, Download, Eye, FileArchive, LoaderCircle, RotateCcw, RotateCw, UploadCloud, X } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, type PackageKind, type PackageUpgradeView } from "../api/client";
import "./package-upgrade.css";

const tabs: Array<{ kind: PackageKind; label: string; accept: string }> = [
  { kind: "FRONTEND", label: "前端包升级", accept: ".zip" },
  { kind: "WAR", label: "后端 WAR 升级", accept: ".war" },
  { kind: "INTERFACE", label: "接口 JAR 升级", accept: ".jar" },
  { kind: "INJECT", label: "WAR 配置注入", accept: ".war" },
];

function save(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob); const anchor = document.createElement("a");
  anchor.href = url; anchor.download = name; anchor.click(); URL.revokeObjectURL(url);
}
function size(value: number) { if (value < 1024 ** 2) return `${(value / 1024).toFixed(1)} KB`;
  return value < 1024 ** 3 ? `${(value / 1024 ** 2).toFixed(1)} MB` : `${(value / 1024 ** 3).toFixed(2)} GB`; }

export function PackageUpgradePage({ csrfToken, unlocked = false, unlockToken = "", windowId = "", onRequireUnlock = () => undefined }: {
  csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
}) {
  const [view, setView] = useState<PackageUpgradeView | null>(null); const [kind, setKind] = useState<PackageKind>("FRONTEND");
  const [loading, setLoading] = useState(true); const [busy, setBusy] = useState(false); const [clearRedis, setClearRedis] = useState(true);
  const [uploadProgress, setUploadProgress] = useState<number | null>(null); const [error, setError] = useState<string | null>(null);
  const [detail, setDetail] = useState<PackageUpgradeView["records"][number] | null>(null);
  const [detailLog, setDetailLog] = useState(""); const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);
  const input = useRef<HTMLInputElement>(null);
  const load = useCallback(async (quiet = false) => { if (!quiet) setLoading(true); try { setView(await api.packageUpgrade()); setError(null); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "程序包状态读取失败"); } finally { if (!quiet) setLoading(false); } }, []);
  useEffect(() => { void load(); }, [load]);
  useEffect(() => { if (!view?.activeJob || view.activeJob.status !== "RUNNING") return;
    const timer = window.setInterval(() => void load(true), 1000); return () => window.clearInterval(timer); }, [view?.activeJob?.status, load]);
  const requireUnlock = () => { if (unlocked) return true; onRequireUnlock(); return false; };
  const upload = async (file: File) => { if (!requireUnlock()) return; setBusy(true); setError(null); setUploadProgress(0);
    let id = ""; try { const session = await api.beginPackageUpload(kind, file.name, file.size, csrfToken, windowId, unlockToken); id = session.id;
      const chunkSize = 512 * 1024; let offset = 0;
      while (offset < file.size) { const chunk = file.slice(offset, Math.min(file.size, offset + chunkSize));
        await api.appendPackageUpload(kind, id, offset, chunk, csrfToken, windowId, unlockToken); offset += chunk.size;
        setUploadProgress(Math.round(offset / file.size * 100)); }
      setView(await api.completePackageUpload(kind, id, csrfToken, windowId, unlockToken));
    } catch (reason) { if (id) void api.cancelPackageUpload(kind, id, csrfToken, windowId, unlockToken).catch(() => undefined);
      setError(reason instanceof Error ? reason.message : "程序包上传失败"); } finally { setBusy(false); setUploadProgress(null); if (input.current) input.current.value = ""; } };
  const run = async () => { if (!requireUnlock()) return; setBusy(true); setError(null); try {
    setView(await api.startPackageUpgrade(kind, kind === "WAR" && clearRedis, csrfToken, windowId, unlockToken));
  } catch (reason) { setError(reason instanceof Error ? reason.message : "程序包操作启动失败"); } finally { setBusy(false); } };
  const rollback = async (id: string, recordKind: PackageKind) => { if (!requireUnlock()) return;
    if (!window.confirm("将以该版本覆盖当前版本并重新执行部署流程，是否继续？")) return;
    setBusy(true); try { setView(await api.rollbackPackage(id, recordKind, csrfToken, windowId, unlockToken)); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "版本回滚启动失败"); } finally { setBusy(false); } };
  const openDetail = async (record: PackageUpgradeView["records"][number]) => {
    setDetail(record); setDetailLog(""); setDetailError(null); setDetailLoading(true);
    try { setDetailLog(await (await api.downloadPackageLog(record.id)).text()); }
    catch (reason) { setDetailError(reason instanceof Error ? reason.message : "操作日志读取失败"); }
    finally { setDetailLoading(false); }
  };
  const downloadLog = async (id: string) => {
    setError(null);
    try { save(await api.downloadPackageLog(id), `${kind.toLowerCase()}-${id}.log`); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "操作日志下载失败"); }
  };
  const downloadDetailLog = async (id: string) => {
    setDetailError(null);
    try { save(await api.downloadPackageLog(id), `${detail?.kind.toLowerCase() ?? "package"}-${id}.log`); }
    catch (reason) { setDetailError(reason instanceof Error ? reason.message : "操作日志下载失败"); }
  };
  const downloadInjectedWar = async () => {
    setError(null);
    try { save(await api.downloadInjectedWar(csrfToken, windowId, unlockToken), "longshine.war"); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "注入后 WAR 下载失败"); }
  };
  const state = view?.packages[kind]; const job = view?.activeJob?.kind === kind ? view.activeJob : null;
  const records = view?.records.filter((record) => record.kind === kind) ?? [];
  return <div className="package-page">
    <header className="page-heading"><div><h1>程序包升级</h1></div><button className="icon-command" aria-label="刷新程序包状态" onClick={() => void load()}>
      <RotateCcw size={15} className={loading ? "is-spinning" : undefined} /></button></header>
    {error && <div className="package-message" role="alert"><AlertCircle size={14}/>{error}</div>}
    <section className="package-workbench">
      <nav className="package-tabs" aria-label="程序包类型">{tabs.map((tab) => { const item = view?.packages[tab.kind]; return <button key={tab.kind}
        className={kind === tab.kind ? "is-active" : ""} onClick={() => setKind(tab.kind)}><span>{tab.label}</span><small>当前 {item?.currentVersion ?? "-"}</small></button>; })}</nav>
      {loading && !view ? <div className="package-loading"><LoaderCircle className="is-spinning" size={18}/>正在读取</div> : state && <div className="package-body">
        <section className="package-operation">
          <header><div><span className="package-symbol"><FileArchive size={19}/></span><div><h2>{state.label}</h2><p>{state.currentPath || "尚未配置当前包路径"}</p></div></div>
            <span className={state.available ? "is-ready" : "is-disabled"}>{state.available ? "可用" : "当前不可用"}</span></header>
          <div className="package-current"><div><span>当前版本</span><strong>{state.currentVersion}</strong></div><div><span>版本依据</span><strong>{state.versionSource}</strong></div></div>
          <div className="package-upload-zone">
            <input ref={input} type="file" accept={tabs.find((tab)=>tab.kind===kind)?.accept} onChange={(event)=>{ const file=event.target.files?.[0]; if(file) void upload(file); }} />
            <button type="button" disabled={!state.available || busy || job?.status === "RUNNING"} onClick={() => input.current?.click()}><UploadCloud size={16}/>{busy && uploadProgress !== null ? `上传 ${uploadProgress}%` : "选择程序包"}</button>
            <div><strong>{state.uploadedName || "未选择程序包"}</strong><span>{state.uploadedName ? `已检查 · ${state.uploadedVersion}` : `支持 ${tabs.find((tab)=>tab.kind===kind)?.accept}`}</span></div>
          </div>
          {kind === "WAR" && <label className="package-check"><input type="checkbox" checked={clearRedis} onChange={(e)=>setClearRedis(e.target.checked)}/><span>部署后清理当前应用 Redis 逻辑库</span></label>}
          <button className="package-primary" disabled={!state.available || !state.uploadedValid || busy || job?.status === "RUNNING"} onClick={() => void run()}>
            {job?.status === "RUNNING" ? <LoaderCircle size={15} className="is-spinning"/> : <RotateCw size={15}/>} {kind === "INJECT" ? "注入配置文件" : "开始升级"}</button>
        </section>
        <section className="package-progress"><header><h2>执行进度</h2><span className={job ? `is-${job.status.toLowerCase()}` : ""}>{job?.message || "暂无任务"}</span></header>
          <div className="package-stages">{job?.stages.length ? job.stages.map((stage)=><article key={stage.key} className={`is-${stage.status.toLowerCase()}`}><i>{stage.status === "RUNNING" ? <LoaderCircle size={14} className="is-spinning"/> : stage.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}</i><div><strong>{stage.label}</strong><span>{stage.message}</span></div></article>) : <div className="package-empty">任务开始后显示执行步骤</div>}</div>
          {job?.log && <pre>{job.log}</pre>}</section>
        <section className="package-history"><header><h2>{kind === "INJECT" ? "注入记录" : "版本记录"}</h2><span>保留最近可用版本</span></header>
          <div>{records.length ? records.map((record)=><article key={record.id}><div className={`package-result is-${record.status.toLowerCase()}`}>{record.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}</div><div><strong>{record.version || "未知版本"}</strong><span>{new Date(record.startedAt).toLocaleString()} · {record.sizeBytes ? size(record.sizeBytes) : "-"}</span><small>{record.message}</small></div><div className="package-actions">
              <button type="button" aria-label={`查看 ${record.version || "未知版本"} 详情`} title="查看详情" onClick={() => void openDetail(record)}><Eye size={14}/></button>
              <button type="button" aria-label={`下载 ${record.version || "未知版本"} 操作日志`} title="下载操作日志" onClick={() => void downloadLog(record.id)}><Download size={14}/></button>
              {kind !== "INJECT" && record.status === "SUCCEEDED" && record.packagePath && <button title="回滚到该版本" disabled={busy} onClick={() => void rollback(record.id, record.kind)}><RotateCcw size={14}/></button>}
            </div></article>) : <div className="package-empty">暂无操作记录</div>}</div>
          {kind === "INJECT" && <footer><button disabled={!state.currentPath} onClick={() => void downloadInjectedWar()}><Download size={14}/>下载注入后的 WAR</button></footer>}
        </section>
      </div>}
    </section>
    {detail && <div className="package-detail-backdrop" role="presentation" onMouseDown={(event) => { if (event.target === event.currentTarget) setDetail(null); }}>
      <aside className="package-detail" role="dialog" aria-modal="true" aria-label="升级记录详情">
        <header><div><strong>升级记录详情</strong><span>{detail.version || "未知版本"}</span></div>
          <button type="button" aria-label="关闭升级记录详情" onClick={() => setDetail(null)}><X size={16}/></button></header>
        <div className="package-detail-body">
          <dl><div><dt>操作</dt><dd>{detail.operation}</dd></div><div><dt>结果</dt><dd>{detail.status}</dd></div>
            <div><dt>开始时间</dt><dd>{new Date(detail.startedAt).toLocaleString()}</dd></div><div><dt>完成时间</dt><dd>{detail.finishedAt ? new Date(detail.finishedAt).toLocaleString() : "-"}</dd></div>
            <div><dt>文件大小</dt><dd>{detail.sizeBytes ? size(detail.sizeBytes) : "-"}</dd></div>
            <div className="is-wide"><dt>结果摘要</dt><dd>{detail.message}</dd></div>
            <div className="is-wide"><dt>版本包</dt><dd title={detail.packagePath || ""}>{detail.packagePath || "-"}</dd></div>
            <div className="is-wide"><dt>日志文件</dt><dd title={detail.logPath}>{detail.logPath}</dd></div></dl>
          <section><header><h2>操作日志</h2><button type="button" onClick={() => void downloadDetailLog(detail.id)}><Download size={13}/>下载</button></header>
            {detailLoading ? <div className="package-detail-loading"><LoaderCircle size={15} className="is-spinning"/>正在读取</div>
              : detailError ? <div className="package-detail-error" role="alert">{detailError}</div>
                : <pre>{detailLog || "日志为空"}</pre>}</section>
        </div>
      </aside>
    </div>}
  </div>;
}
