import { AlertCircle, Check, Download, Eye, FileArchive, FileInput, LoaderCircle, PanelsTopLeft, Plug, RotateCcw, RotateCw, UploadCloud, X } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, type InitializationProject, type PackageKind, type PackageUpgradeView } from "../api/client";
import { packageVersion } from "./package-upgrade-helpers";
import "./package-upgrade.css";

const tabs: Array<{ kind: PackageKind; label: string; accept: string; icon: typeof FileArchive }> = [
  { kind: "FRONTEND", label: "前端包升级", accept: ".zip", icon: PanelsTopLeft },
  { kind: "WAR", label: "后端 WAR 升级", accept: ".war", icon: FileArchive },
  { kind: "INTERFACE", label: "接口 JAR 升级", accept: ".jar", icon: Plug },
  { kind: "INJECT", label: "WAR 配置注入", accept: ".war", icon: FileInput },
];
type MiddlewareDiscovery = { status: "LOADING" | "UNKNOWN" }
  | { status: "READY"; type: NonNullable<InitializationProject["middlewareType"]> }
  | { status: "ERROR"; message: string };

function save(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob); const anchor = document.createElement("a");
  anchor.href = url; anchor.download = name; anchor.click(); URL.revokeObjectURL(url);
}
function size(value: number) { if (value < 1024 ** 2) return `${(value / 1024).toFixed(1)} KB`;
  return value < 1024 ** 3 ? `${(value / 1024 ** 2).toFixed(1)} MB` : `${(value / 1024 ** 3).toFixed(2)} GB`; }

export function PackageUpgradePage({ csrfToken, unlocked = false, unlockToken = "", windowId = "", onRequireUnlock = () => undefined }: {
  csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
}) {
  const [view, setView] = useState<PackageUpgradeView | null>(null); const [requestedKind, setKind] = useState<PackageKind>("FRONTEND");
  const [middleware, setMiddleware] = useState<MiddlewareDiscovery>({ status: "LOADING" });
  const middlewareGeneration = useRef(0);
  const middlewareKind = middleware.status === "READY" ? middleware.type === "TOMCAT" ? "WAR" : "INJECT" : null;
  const kind = (requestedKind === "WAR" || requestedKind === "INJECT") && requestedKind !== middlewareKind ? "FRONTEND" : requestedKind;
  const [loading, setLoading] = useState(true); const [busy, setBusy] = useState(false); const [clearRedis, setClearRedis] = useState(true);
  const [uploadProgress, setUploadProgress] = useState<number | null>(null); const [error, setError] = useState<string | null>(null);
  const [detail, setDetail] = useState<PackageUpgradeView["records"][number] | null>(null);
  const [detailLog, setDetailLog] = useState(""); const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);
  const input = useRef<HTMLInputElement>(null);
  const load = useCallback(async (quiet = false) => { if (!quiet) setLoading(true); try { setView(await api.packageUpgrade()); setError(null); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "程序包状态读取失败"); } finally { if (!quiet) setLoading(false); } }, []);
  useEffect(() => { void load(); }, [load]);
  const discoverMiddleware = useCallback(async () => {
    const generation = ++middlewareGeneration.current;
    setMiddleware({ status: "LOADING" });
    try {
      const result = await api.initializationDraft();
      if (generation !== middlewareGeneration.current) return;
      const type = result.project?.middlewareType;
      setMiddleware(type === "TOMCAT" || type === "TONGWEB" || type === "BES" || type === "OTHER"
        ? { status: "READY", type } : { status: "UNKNOWN" });
    } catch (reason) {
      if (generation === middlewareGeneration.current) setMiddleware({ status: "ERROR", message: reason instanceof Error ? reason.message : "配置读取失败" });
    }
  }, []);
  useEffect(() => { void discoverMiddleware(); return () => { middlewareGeneration.current++; }; }, [discoverMiddleware]);
  const visibleTabs = tabs.filter((tab) => tab.kind === "FRONTEND" || tab.kind === "INTERFACE"
    || tab.kind === middlewareKind);
  useEffect(() => {
    if (requestedKind !== kind) setKind(kind);
  }, [requestedKind, kind]);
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
    <header className="page-heading"><div><h1>程序包升级</h1></div><button className="icon-command" aria-label="刷新程序包状态" onClick={() => { void load(); void discoverMiddleware(); }}>
      <RotateCcw size={15} className={loading ? "is-spinning" : undefined} /></button></header>
    {error && <div className="package-message" role="alert"><AlertCircle size={14}/>{error}</div>}
    {middleware.status === "ERROR" && <div className="package-message" role="alert"><AlertCircle size={14}/>中间件识别失败：{middleware.message}</div>}
    {(middleware.status === "LOADING" || middleware.status === "UNKNOWN") && <div className="package-discovery-status" role="status">
      {middleware.status === "LOADING" ? <LoaderCircle size={14} className="is-spinning"/> : <AlertCircle size={14}/>}
      {middleware.status === "LOADING" ? "正在识别中间件" : "中间件类型未识别"}</div>}
    <section className="package-workbench">
      <nav className="package-tabs" role="tablist" aria-label="程序包类型" onKeyDown={(event) => {
        const current = visibleTabs.findIndex((tab) => tab.kind === kind);
        const next = event.key === "ArrowRight" ? (current + 1) % visibleTabs.length
          : event.key === "ArrowLeft" ? (current - 1 + visibleTabs.length) % visibleTabs.length
            : event.key === "Home" ? 0 : event.key === "End" ? visibleTabs.length - 1 : -1;
        if (next < 0) return;
        event.preventDefault();
        const nextKind = visibleTabs[next].kind;
        setKind(nextKind);
        event.currentTarget.querySelector<HTMLButtonElement>(`#package-tab-${nextKind}`)?.focus();
      }}>{visibleTabs.map((tab) => { const item = view?.packages[tab.kind]; const version = packageVersion(item?.currentVersion, item?.versionSource); const Icon = tab.icon; return <button key={tab.kind}
        type="button" role="tab" id={`package-tab-${tab.kind}`} aria-controls={`package-panel-${tab.kind}`} aria-selected={kind === tab.kind} tabIndex={kind === tab.kind ? 0 : -1}
        className={kind === tab.kind ? "is-active" : ""} onClick={() => setKind(tab.kind)} title={version.detail}>
        <Icon size={16} aria-hidden="true"/><span className="package-tab-copy"><strong>{tab.label}</strong><small>当前 <span>{version.label}</span></small></span></button>; })}</nav>
      {loading && !view ? <div className="package-loading"><LoaderCircle className="is-spinning" size={18}/>正在读取</div> : state && <div className="package-body" role="tabpanel" id={`package-panel-${kind}`} aria-labelledby={`package-tab-${kind}`}>
        <section className="package-operation">
          <header><div><span className="package-symbol"><FileArchive size={19}/></span><div><h2>{state.label}</h2><p>{state.currentPath || "尚未配置当前包路径"}</p></div></div>
            <span className={state.available ? "is-ready" : "is-disabled"}>{state.available ? "可用" : "当前不可用"}</span></header>
          <div className="package-current"><div><span>当前版本</span><strong title={packageVersion(state.currentVersion, state.versionSource).detail}>{packageVersion(state.currentVersion, state.versionSource).label}</strong></div><div><span>版本依据</span><strong>{state.versionSource}</strong></div></div>
          <details className="package-version-detail"><summary>版本详情</summary><dl><div><dt>版本时间与来源</dt><dd>{packageVersion(state.currentVersion, state.versionSource).detail}</dd></div>
            <div><dt>当前路径</dt><dd>{state.currentPath || "-"}</dd></div>
            {state.uploadedName && <><div><dt>待升级版本</dt><dd>{packageVersion(state.uploadedVersion, "上传包文件时间").detail}</dd></div>
              <div><dt>上传时间</dt><dd>{state.uploadedAt ? new Date(state.uploadedAt).toLocaleString() : "-"}</dd></div></>}</dl></details>
          <div className="package-upload-zone">
            <input ref={input} type="file" accept={tabs.find((tab)=>tab.kind===kind)?.accept} onChange={(event)=>{ const file=event.target.files?.[0]; if(file) void upload(file); }} />
            <button type="button" disabled={!state.available || busy || job?.status === "RUNNING"} onClick={() => input.current?.click()}><UploadCloud size={16}/>{busy && uploadProgress !== null ? `上传 ${uploadProgress}%` : "选择程序包"}</button>
            <div><strong>{state.uploadedName || "未选择程序包"}</strong><span title={state.uploadedName ? packageVersion(state.uploadedVersion, "上传包文件时间").detail : undefined}>{state.uploadedName ? `已检查 · ${packageVersion(state.uploadedVersion, "上传包文件时间").label}` : `支持 ${tabs.find((tab)=>tab.kind===kind)?.accept}`}</span></div>
          </div>
          {kind === "WAR" && <label className="package-check"><input type="checkbox" checked={clearRedis} onChange={(e)=>setClearRedis(e.target.checked)}/><span>部署后清理当前应用 Redis 逻辑库</span></label>}
          <button className="package-primary" disabled={!state.available || !state.uploadedValid || busy || job?.status === "RUNNING"} onClick={() => void run()}>
            {job?.status === "RUNNING" ? <LoaderCircle size={15} className="is-spinning"/> : <RotateCw size={15}/>} {kind === "INJECT" ? "注入配置文件" : "开始升级"}</button>
        </section>
        <section className="package-progress"><header><h2>执行进度</h2><span className={job ? `is-${job.status.toLowerCase()}` : ""}>{job?.message || "暂无任务"}</span></header>
          <div className="package-stages">{job?.stages.length ? job.stages.map((stage)=><article key={stage.key} className={`is-${stage.status.toLowerCase()}`}><i>{stage.status === "RUNNING" ? <LoaderCircle size={14} className="is-spinning"/> : stage.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}</i><div><strong>{stage.label}</strong><span>{stage.message}</span></div></article>) : <div className="package-empty">任务开始后显示执行步骤</div>}</div>
          {job?.log && <pre>{job.log}</pre>}</section>
        <section className="package-history"><header><h2>{kind === "INJECT" ? "注入记录" : "版本记录"}</h2><span>保留最近可用版本</span></header>
          <div>{records.length ? records.map((record)=><article key={record.id}><div className={`package-result is-${record.status.toLowerCase()}`}>{record.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}</div><div><strong title={packageVersion(record.version, "记录版本时间").detail}>{record.version ? packageVersion(record.version, "记录版本时间").label : "未知版本"}</strong><span>{new Date(record.startedAt).toLocaleString()} · {record.sizeBytes ? size(record.sizeBytes) : "-"}</span><small>{record.message}</small></div><div className="package-actions">
              <button type="button" aria-label={`查看 ${record.version ? packageVersion(record.version).label : "未知版本"} 详情`} title="查看详情" onClick={() => void openDetail(record)}><Eye size={14}/></button>
              <button type="button" aria-label={`下载 ${record.version ? packageVersion(record.version).label : "未知版本"} 操作日志`} title="下载操作日志" onClick={() => void downloadLog(record.id)}><Download size={14}/></button>
              {kind !== "INJECT" && record.status === "SUCCEEDED" && record.packagePath && <button title="回滚到该版本" disabled={busy} onClick={() => void rollback(record.id, record.kind)}><RotateCcw size={14}/></button>}
            </div></article>) : <div className="package-empty">暂无操作记录</div>}</div>
          {kind === "INJECT" && <footer><button disabled={!state.currentPath} onClick={() => void downloadInjectedWar()}><Download size={14}/>下载注入后的 WAR</button></footer>}
        </section>
      </div>}
    </section>
    {detail && <div className="package-detail-backdrop" role="presentation" onMouseDown={(event) => { if (event.target === event.currentTarget) setDetail(null); }}>
      <aside className="package-detail" role="dialog" aria-modal="true" aria-label="升级记录详情">
        <header><div><strong>升级记录详情</strong><span>{detail.version ? packageVersion(detail.version, "记录版本时间").label : "未知版本"}</span></div>
          <button type="button" aria-label="关闭升级记录详情" onClick={() => setDetail(null)}><X size={16}/></button></header>
        <div className="package-detail-body">
          <dl><div><dt>操作</dt><dd>{detail.operation}</dd></div><div><dt>结果</dt><dd>{detail.status}</dd></div>
            <div className="is-wide"><dt>版本时间与来源</dt><dd>{packageVersion(detail.version, "记录版本时间").detail}</dd></div>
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
