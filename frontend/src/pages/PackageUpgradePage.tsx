import { DownloadButton } from "../components/DownloadButton";
import { AlertCircle, Check, Download, FileDown, Eye, FileArchive, FileInput, LoaderCircle, PanelsTopLeft, Plug, RotateCcw, RotateCw, UploadCloud, X } from "lucide-react";
import { useSearchParams } from "react-router-dom";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, type InitializationProject, type PackageKind, type PackageUpgradeView } from "../api/client";
import PackageCatalina from "../features/packages/PackageCatalina";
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
const operationLabels: Record<string, string> = { UPGRADE:"升级", DEPLOY:"部署", ROLLBACK:"回退", RETRY:"重试", RESTART:"重启验证", INJECT:"注入" };
const statusLabels: Record<string, string> = { SUCCEEDED:"成功", FAILED:"失败", RUNNING:"执行中", INTERRUPTED:"已中断" };
function recordResult(row: PackageUpgradeView["records"][number]) {
  if (row.operation === "BASELINE") return "升级前留档";
  const action = row.kind === "INJECT" ? "注入" : operationLabels[row.operation] || row.operation;
  return action + (statusLabels[row.status] || row.status);
}
function size(value: number) { if (value < 1024 ** 2) return `${(value / 1024).toFixed(1)} KB`;
  return value < 1024 ** 3 ? `${(value / 1024 ** 2).toFixed(1)} MB` : `${(value / 1024 ** 3).toFixed(2)} GB`; }

function newUploadId() {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, (value) => value.toString(16).padStart(2, "0")).join("");
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join("-");
}

type UploadTask = {
  id: string; kind: PackageKind; controller: AbortController; reason: string;
  cancel: () => Promise<unknown>;
};

export function PackageUpgradePage({ csrfToken, nodeName, nodeHost, unlocked = false, unlockToken = "", windowId = "", onRequireUnlock = () => undefined }: {
  csrfToken: string; nodeName?: string; nodeHost?: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
}) {
  const [view, setView] = useState<PackageUpgradeView | null>(null);
  const [params, setParams] = useSearchParams();
  const tabKey = "hr-package-kind:" + window.location.pathname;
  const savedKind = params.get("kind") ?? window.sessionStorage.getItem(tabKey);
  const requestedKind = tabs.find(tab => tab.kind === savedKind)?.kind ?? "FRONTEND";
  const setKind = (next: PackageKind) => {
    const updated = new URLSearchParams(params);
    updated.set("kind", next);
    setParams(updated, { replace: true });
  };
  const [middleware, setMiddleware] = useState<MiddlewareDiscovery>({ status: "LOADING" });
  const middlewareGeneration = useRef(0);
  const middlewareKind = middleware.status === "READY" ? middleware.type === "TOMCAT" ? "WAR" : "INJECT" : null;
  const needsMiddleware = requestedKind === "WAR" || requestedKind === "INJECT";
  const waitingForKind = needsMiddleware && middleware.status === "LOADING";
  const kind = needsMiddleware && requestedKind !== middlewareKind ? "FRONTEND" : requestedKind;
  const [loading, setLoading] = useState(true); const [busy, setBusy] = useState(false);
  const [uploadProgress, setUploadProgress] = useState<number | null>(null); const [error, setError] = useState<string | null>(null);
  const [detail, setDetail] = useState<PackageUpgradeView["records"][number] | null>(null);
  const [detailLog, setDetailLog] = useState(""); const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);

  const actionIds = useRef(new Map<string,string>());
  const operationId = (key:string) => {
    const existing = actionIds.current.get(key);
    if (existing) return existing;
    const id = newUploadId(); actionIds.current.set(key,id); return id;
  };
  const input = useRef<HTMLInputElement>(null);
  const uploadTask = useRef<UploadTask | null>(null);
  const mounted = useRef(true);
  const viewGeneration = useRef(0);
  const [cancelBusy, setCancelBusy] = useState(false);
  const [uploadNotice, setUploadNotice] = useState("");
  const load = useCallback(async (quiet = false) => {
    const generation = ++viewGeneration.current;
    if (!quiet) setLoading(true);
    try {
      const result = await api.packageUpgrade();
      if (mounted.current && generation === viewGeneration.current) {
        setView(result);
        if (!quiet) setError(null);
      }
    } catch (reason) {
      if (mounted.current && generation === viewGeneration.current)
        setError(reason instanceof Error ? reason.message : "程序包状态读取失败");
    } finally { if (mounted.current && !quiet) setLoading(false); }
  }, []);
  useEffect(() => {
    mounted.current = true;
    const interrupt = () => {
      const task = uploadTask.current;
      if (!task) return;
      task.reason = "上传已中断，请重新上传程序包";
      task.controller.abort();
      void task.cancel().catch(() => undefined);
    };
    window.addEventListener("pagehide", interrupt);
    window.addEventListener("offline", interrupt);
    return () => {
      mounted.current = false;
      viewGeneration.current++;
      interrupt();
      window.removeEventListener("pagehide", interrupt);
      window.removeEventListener("offline", interrupt);
    };
  }, [csrfToken, windowId, unlockToken]);
  useEffect(() => { if (unlocked) void load(); else { setLoading(false);setView(null); } }, [load,unlocked,unlockToken]);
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
    if (!needsMiddleware || middleware.status === "READY") {
      window.sessionStorage.setItem(tabKey, kind);
    }
  }, [needsMiddleware, middleware.status, tabKey, kind]);
  useEffect(() => { if (!view?.activeJob || view.activeJob.status !== "RUNNING") return;
    const timer = window.setInterval(() => void load(true), 1000); return () => window.clearInterval(timer); }, [view?.activeJob?.status, load]);
  const requireUnlock = () => { if (unlocked) return true; onRequireUnlock(); return false; };
  useEffect(() => {
    if (!view?.activeUpload || busy || cancelBusy) return;
    const timer = window.setInterval(() => void load(true), 3000);
    return () => window.clearInterval(timer);
  }, [view?.activeUpload?.id, busy, cancelBusy, load]);

  const upload = async (file: File) => {
    if (!requireUnlock() || uploadTask.current) return;
    viewGeneration.current++;
    setBusy(true); setError(null); setUploadNotice(""); setUploadProgress(0);
    const task: UploadTask = {
      id: newUploadId(), kind, controller: new AbortController(), reason: "上传已取消，请重新上传程序包",
      cancel: () => api.cancelPackageUpload(task.kind, task.id, csrfToken, windowId, unlockToken),
    };
    uploadTask.current = task;
    const ensureActive = () => {
      if (task.controller.signal.aborted) throw new Error(task.reason);
    };
    try {
      const session = await api.beginPackageUpload(task.kind, file.name, file.size, csrfToken, windowId, unlockToken,
        { signal: task.controller.signal, uploadId: task.id });
      task.id = session.id;
      ensureActive();
      const chunkSize = 512 * 1024;
      let offset = 0;
      while (offset < file.size) {
        ensureActive();
        const chunk = file.slice(offset, Math.min(file.size, offset + chunkSize));
        await api.appendPackageUpload(task.kind, task.id, offset, chunk, csrfToken, windowId, unlockToken, task.controller.signal);
        ensureActive();
        offset += chunk.size;
        if (mounted.current) setUploadProgress(Math.round(offset / file.size * 100));
      }
      await api.completePackageUpload(task.kind, task.id, csrfToken, windowId, unlockToken, task.controller.signal);
      ensureActive();
      const result = await api.acknowledgePackageUpload(task.kind, task.id, csrfToken, windowId, unlockToken, task.controller.signal);
      ensureActive();
      if (mounted.current) { viewGeneration.current++; setView(result); }
    } catch (reason) {
      task.controller.abort();
      let cleanupError = "";
      try { await task.cancel(); }
      catch {
        cleanupError = "取消暂未完成，连接恢复后可取消旧上传；连续两分钟未收到分片后后台会自动清理。";
      }
      if (mounted.current) {
        try {
          const result = await api.packageUpgrade();
          if (mounted.current) { viewGeneration.current++; setView(result); }
        } catch { /* Preserve the upload failure when the connection remains unavailable. */ }
        if (mounted.current) {
          const message = reason instanceof Error && reason.name !== "AbortError" ? reason.message : task.reason;
          setError(message + (message.includes("重新上传") ? "" : "。请重新上传程序包") + (cleanupError ? "。" + cleanupError : ""));
        }
      }
    } finally {
      if (uploadTask.current === task) uploadTask.current = null;
      if (mounted.current) {
        setBusy(false); setUploadProgress(null);
        if (input.current) input.current.value = "";
      }
    }
  };

  const cancelUpload = async () => {
    if (!requireUnlock()) return;
    const task = uploadTask.current;
    if (task) {
      task.controller.abort();
      return;
    }
    const pending = view?.activeUpload;
    if (!pending || cancelBusy) return;
    viewGeneration.current++;
    setCancelBusy(true); setError(null); setUploadNotice("");
    try {
      await api.cancelPackageUpload(pending.kind, pending.id, csrfToken, windowId, unlockToken);
      const result = await api.packageUpgrade();
      if (mounted.current) { viewGeneration.current++; setView(result); setUploadNotice("旧上传已取消，请重新选择程序包"); }
    } catch (reason) {
      if (mounted.current) setError(reason instanceof Error ? reason.message : "取消失败，请重试");
    } finally { if (mounted.current) setCancelBusy(false); }
  };
  const run = async () => { if (!requireUnlock()) return; setBusy(true); setError(null); try {
    const revision=view?.packages[kind].uploadedRevision;
    const key="start/"+kind+"/"+revision;
    setView(await api.startPackageUpgrade(kind, kind === "WAR", csrfToken, windowId, unlockToken, operationId(key), revision));
    actionIds.current.delete(key);
  } catch (reason) { setError(reason instanceof Error ? reason.message : "程序包操作启动失败"); } finally { setBusy(false); } };
  const rollback = async (id: string, recordKind: PackageKind) => { if (!requireUnlock()) return;
    if (!window.confirm("将以该版本覆盖当前版本并重新执行部署流程，是否继续？")) return;
    setBusy(true); try { setView(await api.rollbackPackage(id, recordKind, csrfToken, windowId, unlockToken,operationId("rollback/"+id))); actionIds.current.delete("rollback/"+id); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "版本回滚启动失败"); } finally { setBusy(false); } };
  const recover = async (id:string, action:string) => {
    if(!requireUnlock() || !window.confirm(action === "ROLLBACK" ? "将以本次升级前的版本执行回退，是否继续？" : "在本台执行此恢复操作？")) return;
    const key=action+"/"+id;
    setBusy(true);setError(null);
    try {setView(await api.recoverPackage(kind,id,action,csrfToken,windowId,unlockToken,operationId(key)));actionIds.current.delete(key);}
    catch(reason){setError(reason instanceof Error ? reason.message : "恢复操作未完成");}
    finally{setBusy(false);}
  };
  const openDetail = async (record: PackageUpgradeView["records"][number]) => {
    setDetail(record); setDetailLog(""); setDetailError(null); setDetailLoading(true);
    try { setDetailLog(await (await api.downloadPackageLog(record.id,windowId,unlockToken)).text()); }
    catch (reason) { setDetailError(reason instanceof Error ? reason.message : "操作日志读取失败"); }
    finally { setDetailLoading(false); }
  };
  const downloadLog = async (id: string) => {
    setError(null);
    try { save(await api.downloadPackageLog(id,windowId,unlockToken), `${kind.toLowerCase()}-${id}.log`); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "操作日志下载失败"); }
  };
  const downloadVersion = async (row: PackageUpgradeView["records"][number]) => {
    if (!requireUnlock()) return;
    try {
      const blob = await api.downloadPackageVersion(row.id, row.kind, csrfToken, windowId, unlockToken);
      const name = row.packageName && !row.packageName.endsWith(".bak") ? row.packageName
        : row.kind === "FRONTEND" ? "webapp.zip" : row.targetPath?.split(/[\\/]/).pop() || "package";
      save(blob, name);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "版本包下载失败"); }
  };
  const downloadDetailLog = async (id: string) => {
    setDetailError(null);
    try { save(await api.downloadPackageLog(id,windowId,unlockToken), `${detail?.kind.toLowerCase() ?? "package"}-${id}.log`); }
    catch (reason) { setDetailError(reason instanceof Error ? reason.message : "操作日志下载失败"); }
  };
  const downloadInjectedWar = async () => {
    setError(null);
    try { save(await api.downloadInjectedWar(csrfToken, windowId, unlockToken), "longshine.war"); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "注入后 WAR 下载失败"); }
  };
  const state = view?.packages[kind]; const job = view?.activeJob?.kind === kind ? view.activeJob : null;
  const records = view?.records.filter((record) => record.kind === kind) ?? [];
  function installedRecord(tab: PackageKind) {
    const state = view?.packages[tab];
    const relevant = view?.records.find(row => row.kind === tab && (!row.targetPath || row.targetPath === state?.currentPath)
      && (row.status === "SUCCEEDED" || ["FAILED", "INTERRUPTED"].includes(row.status) && (row.warReplaced || row.operation === "RESTART")));
    return relevant?.status === "SUCCEEDED" ? relevant : undefined;
  }
  function upgradeDate(tab: PackageKind, current = false) {
    const rows = view?.records.filter(row => row.kind === tab && row.operation !== "BASELINE"
      && (!row.targetPath || row.targetPath === view.packages[tab].currentPath)) ?? [];
    const installed = installedRecord(tab);
    if (current && !installed) return "暂无已验证版本";
    const found = rows.find(row => !["ROLLBACK", "INJECT"].includes(row.operation) && row.status !== "RUNNING"
      && (!current || row.status === "SUCCEEDED" && row.sha256 === installed?.sha256));
    if (!found) return "暂无记录";
    const date = new Date(found.finishedAt || found.startedAt);
    const md = [date.getMonth() + 1, date.getDate()].map(n => String(n).padStart(2, "0")).join("/");
    return current ? date.getFullYear() + "/" + md : md;
  }
  const installed = installedRecord(kind);
  const latest = records.find(record=>record.operation!=="BASELINE");
  return <div className="package-page">
    <header className="page-heading"><div><h1>程序包升级</h1></div><button className="icon-command" aria-label="刷新程序包状态" onClick={() => { void load(); void discoverMiddleware(); }}>
      <RotateCcw size={15} className={loading ? "is-spinning" : undefined} /></button></header>
    {!unlocked && <button type="button" onClick={onRequireUnlock}>启用运维以操作程序包</button>}
    {error && <div className="package-message" role="alert"><AlertCircle size={14}/>{error}</div>}
    {uploadNotice && <div className="package-upload-notice" role="status">{uploadNotice}</div>}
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
        <Icon size={16} aria-hidden="true"/><span className="package-tab-copy"><strong>{tab.label}</strong><small>{tab.kind === "INJECT" ? version.label : "上次升级：" + upgradeDate(tab.kind)}</small></span></button>; })}</nav>
      {(waitingForKind || (loading && !view)) ? <div className="package-loading"><LoaderCircle className="is-spinning" size={18}/>正在读取</div> : state && <div className="package-body" role="tabpanel" id={`package-panel-${kind}`} aria-labelledby={`package-tab-${kind}`}>
        <section className="package-operation">
          <header><div><span className="package-symbol"><FileArchive size={19}/></span><div><h2>{state.label}</h2><p>{state.currentPath || "尚未配置当前包路径"}</p></div></div>
            <span className={state.available ? "is-ready" : "is-disabled"}>{state.available ? "可用" : "当前不可用"}</span></header>
          <div className="package-current"><div><span>当前版本</span><strong title={packageVersion(state.currentVersion, state.versionSource).detail}>{kind === "INJECT" ? packageVersion(state.currentVersion, state.versionSource).label : upgradeDate(kind, true)}</strong></div></div>
          <details className="package-version-detail"><summary>版本详情</summary><dl><div><dt>版本时间与来源</dt><dd>{packageVersion(state.currentVersion, state.versionSource).detail}</dd></div>
            <div><dt>当前路径</dt><dd>{state.currentPath || "-"}</dd></div>
            {state.uploadedName && <><div><dt>待升级版本</dt><dd>{packageVersion(state.uploadedVersion, "上传包文件时间").detail}</dd></div>
              <div><dt>上传时间</dt><dd>{state.uploadedAt ? new Date(state.uploadedAt).toLocaleString() : "-"}</dd></div></>}</dl></details>
          {!state.available && kind === "FRONTEND" && state.currentPath && state.currentPath.split(/[\\/]/).filter(Boolean).pop() !== "webapp" && <p className="package-warning">前端部署目录末级必须为 webapp，请核对节点绑定</p>}
          <div className="package-upload-zone">
            <input ref={input} type="file" accept={tabs.find((tab)=>tab.kind===kind)?.accept} onChange={(event)=>{ const file=event.target.files?.[0]; if(file) void upload(file); }} />
            <button type="button" disabled={!state.available || busy || cancelBusy || Boolean(view?.activeUpload) || job?.status === "RUNNING"} onClick={() => input.current?.click()}><UploadCloud size={16}/>{busy && uploadProgress !== null ? `上传 ${uploadProgress}%` : "选择程序包"}</button>
            <div><strong>{state.uploadedName || "未选择程序包"}</strong><span title={state.uploadedName ? packageVersion(state.uploadedVersion, "上传包文件时间").detail : undefined}>{state.uploadedName ? `已检查 · ${packageVersion(state.uploadedVersion, "上传包文件时间").label}` : kind === "FRONTEND" ? "webapp.zip" : `支持 ${tabs.find((tab)=>tab.kind===kind)?.accept}`}</span></div>
          </div>
          {(uploadProgress !== null || view?.activeUpload) && <div className="package-upload-status" role="status">
            <p>{uploadProgress !== null ? "正在上传，离开页面会取消本次上传。"
              : view?.activeUpload?.state === "CLEANUP_FAILED" ? view.activeUpload.message
              : `存在未完成上传 ${view?.activeUpload?.name ?? ""}，可取消后重新选包。`}</p>
            <button type="button" disabled={cancelBusy} onClick={() => void cancelUpload()}>
              {cancelBusy ? "正在取消" : uploadProgress !== null ? "取消上传" : "取消旧上传"}
            </button>
          </div>}
          {kind === "WAR" && <p className="package-check">部署后清理当前应用绑定的 Redis 逻辑库</p>}
          <button className="package-primary" disabled={!state.available || !state.uploadedValid || busy || cancelBusy || Boolean(view?.activeUpload) || job?.status === "RUNNING"} onClick={() => void run()}>
            {job?.status === "RUNNING" ? <LoaderCircle size={15} className="is-spinning"/> : <RotateCw size={15}/>} {kind === "INJECT" ? "注入配置文件" : "开始升级"}</button>
        </section>
        <section className="package-progress"><header><h2>执行进度</h2><span className={job ? `is-${job.status.toLowerCase()}` : ""}>{job ? (statusLabels[job.status] || job.message) : "暂无任务"}</span></header>
          <div className="package-stages">{job?.stages.length ? job.stages.map((stage)=><article key={stage.key} className={`is-${stage.status.toLowerCase()}`}><i>{stage.status === "RUNNING" ? <LoaderCircle size={14} className="is-spinning"/> : stage.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}</i><div><strong>{stage.label}</strong>{["WARNING","FAILED","INTERRUPTED"].includes(stage.status) && <span>{stage.message}</span>}</div></article>) : <div className="package-empty">任务开始后显示执行步骤</div>}</div>
          {job && ["FAILED", "INTERRUPTED"].includes(job.status) && !job.stages.some(stage => stage.status === "FAILED") && <p className="package-warning">{job.message}</p>}{latest && latest.kind==="WAR" && ["FAILED","INTERRUPTED"].includes(latest.status) && <PackageCatalina recordId={latest.id}/>}</section>
        <section className="package-history"><header><h2>{kind === "INJECT" ? "注入记录" : "版本记录"}</h2><span>{records.length} 条记录</span></header>
          <div>{records.length ? records.map((record)=><article key={record.id}><div className={`package-result is-${record.status.toLowerCase()}`}>{record.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}</div><div><strong>{record.packageName?.endsWith(".bak") && kind === "FRONTEND" ? "webapp.zip" : record.packageName || "未知程序包"}</strong><span className="package-record-fields"><span>升级时间：{new Date(record.startedAt).toLocaleString()}</span><span>升级系统：{record.applicationName || nodeName || "—"}</span><span>节点连接地址：{nodeHost || "未记录"}</span></span><small>{recordResult(record)}{kind !== "INJECT" && record.id === installed?.id && <b className="package-current-tag">当前使用</b>}</small>{record.warning && <small className="package-warning">{record.warning}</small>}</div><div className="package-actions">
              <button type="button" aria-label={`查看 ${record.version ? packageVersion(record.version).label : "未知版本"} 详情`} title="查看详情" onClick={() => void openDetail(record)}><Eye size={14}/>详情</button>
              <DownloadButton type="button" aria-label={`下载 ${record.version ? packageVersion(record.version).label : "未知版本"} 操作日志`} title="下载操作日志" onClick={() => downloadLog(record.id)}><FileDown size={14}/>下载日志</DownloadButton>
              {record.downloadable && <DownloadButton type="button" onClick={() => downloadVersion(record)}><Download size={14}/>下载程序包</DownloadButton>}
            </div></article>) : <div className="package-empty">暂无操作记录</div>}</div>
          {kind === "INJECT" && <footer><DownloadButton disabled={!state.currentPath} onClick={() => downloadInjectedWar()}><Download size={14}/>下载注入后的 WAR</DownloadButton></footer>}
        </section>
      </div>}
    </section>
    {detail && <div className="package-detail-backdrop" role="presentation" onMouseDown={(event) => { if (event.target === event.currentTarget) setDetail(null); }}>
      <aside className="package-detail" role="dialog" aria-modal="true" aria-label="升级记录详情">
        <header><div><strong>升级记录详情</strong><span>{detail.version ? packageVersion(detail.version, "记录版本时间").label : "未知版本"}</span></div>
          <button type="button" aria-label="关闭升级记录详情" onClick={() => setDetail(null)}><X size={16}/></button></header>
        <div className="package-detail-body">
          <dl><div><dt>来源</dt><dd>{detail.batchId?"中控统一升级 · "+detail.batchId:"本服务器升级"}</dd></div><div><dt>应用</dt><dd>{detail.applicationName||"—"}</dd></div><div><dt>操作</dt><dd>{detail.operation === "BASELINE" ? "升级前留档" : operationLabels[detail.operation] || detail.operation}</dd></div><div><dt>结果</dt><dd>{statusLabels[detail.status] || detail.status}</dd></div>
            <div className="is-wide"><dt>版本时间与来源</dt><dd>{packageVersion(detail.version, "记录版本时间").detail}</dd></div>
            <div><dt>开始时间</dt><dd>{new Date(detail.startedAt).toLocaleString()}</dd></div><div><dt>完成时间</dt><dd>{detail.finishedAt ? new Date(detail.finishedAt).toLocaleString() : "-"}</dd></div>
            <div><dt>文件大小</dt><dd>{detail.sizeBytes ? size(detail.sizeBytes) : "-"}</dd></div>
            {detail.sha256 && <div className="is-wide"><dt>SHA-256</dt><dd>{detail.sha256}</dd></div>}
            <div className="is-wide"><dt>结果摘要</dt><dd>{detail.message}</dd></div>
            <div className="is-wide"><dt>版本包</dt><dd title={detail.packagePath || ""}>{detail.packagePath || "-"}</dd></div>
            <div className="is-wide"><dt>日志文件</dt><dd title={detail.logPath}>{detail.logPath}</dd></div></dl>
          <div className="package-actions">
              {kind !== "INJECT" && ["FAILED","INTERRUPTED"].includes(detail.status) && <>
                {kind==="WAR"&&<button disabled={busy} onClick={()=>void recover(detail.id,"RESTART")}>重启</button>}
                <button disabled={busy||!detail.baselineRecordId} onClick={()=>void recover(detail.id,"ROLLBACK")}>回退</button>
                <button disabled={busy} onClick={()=>void recover(detail.id,"RETRY")}>重试</button></>}
              {kind !== "INJECT" && detail.status === "SUCCEEDED" && detail.packagePath && <button title="回滚到该版本" disabled={busy} onClick={() => void rollback(detail.id, detail.kind)}><RotateCcw size={14}/></button>}
          </div>
          {detail.warning&&<p className="package-warning">{detail.warning}</p>}
          {detail.kind==="WAR"&&["FAILED","INTERRUPTED"].includes(detail.status)&&<PackageCatalina recordId={detail.id}/>}
          <section><header><h2>操作日志</h2><DownloadButton type="button" onClick={() => downloadDetailLog(detail.id)}><FileDown size={13}/>下载</DownloadButton></header>
            {detailLoading ? <div className="package-detail-loading"><LoaderCircle size={15} className="is-spinning"/>正在读取</div>
              : detailError ? <div className="package-detail-error" role="alert">{detailError}</div>
                : <pre>{detailLog || "日志为空"}</pre>}</section>
        </div>
      </aside>
    </div>}
  </div>;
}
