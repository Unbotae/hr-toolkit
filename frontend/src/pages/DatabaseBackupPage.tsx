import { DownloadButton, downloadHint } from "../components/DownloadButton";
import { AlertCircle, Archive, CalendarClock, Check, Database, Download, Eye, FileClock, LoaderCircle, RotateCcw, Table2, Trash2, UploadCloud, X } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, type DatabaseBackupView, type DownloadOptions } from "../api/client";
import "./database-backup.css";
import {browserScope, serviceUrl} from "../features/center/scope";

type Tab = "schema" | "schedule" | "table" | "records";
type BackupTransfer = { name: string; recordId: string } & (
  | { phase: "preparing"; since: number; fileUrl?: string }
  | { phase: "connecting" }
  | { phase: "receiving"; received: number; total?: number; remaining?: number }
  | { phase: "handed-off" }
  | { phase: "failed"; message: string }
);

function remainingTime(seconds: number) {
  if (seconds < 60) return seconds + " 秒";
  if (seconds < 3600) return Math.ceil(seconds / 60) + " 分钟";
  return (seconds / 3600).toFixed(1) + " 小时";
}

function BackupTransferStatus({ transfer }: { transfer: BackupTransfer }) {
  const preparing = transfer.phase === "preparing" ? transfer : undefined;
  const since = preparing?.since;
  const [elapsed, setElapsed] = useState(0);
  useEffect(() => {
    if (since === undefined) return;
    setElapsed(0);
    const timer = window.setInterval(() => setElapsed(Math.floor((performance.now() - since) / 1000)), 1000);
    return () => window.clearInterval(timer);
  }, [since]);
  const receiving = transfer.phase === "receiving" ? transfer : undefined;
  const percent = receiving?.total ? Math.min(99, Math.floor(receiving.received * 100 / receiving.total)) : undefined;
  const title = preparing ? (preparing.fileUrl ? "文件已就绪，请等待浏览器开始下载" : "服务器正在准备备份文件") :
    transfer.phase === "connecting" ? "正在连接下载服务" :
    transfer.phase === "receiving" ? "正在接收备份文件" :
    transfer.phase === "handed-off" ? "已交给浏览器保存" : "备份下载失败";
  return <div className="backup-transfer" aria-label="备份下载状态">
    <div className="backup-transfer-heading">
      <strong role="status">{(preparing || receiving || transfer.phase === "connecting") && <LoaderCircle size={15} className="is-spinning download-spin" aria-hidden="true"/>}{title}</strong>
      <span title={transfer.name}>{transfer.name}</span>
      {percent !== undefined && <b>{percent}%</b>}
    </div>
    {(transfer.phase === "connecting" || (preparing && !preparing.fileUrl)) && <small>{downloadHint}</small>}
    {preparing && <small>已等待 {elapsed} 秒{preparing.fileUrl && elapsed >= 3 && <> · 若未启动，请<a href={preparing.fileUrl} download={transfer.name}>点击下载</a></>}</small>}
    {receiving && <progress aria-label="备份下载进度" max={100} value={percent} />}
    {receiving && <small>
      已接收 {bytes(receiving.received)}{receiving.total ? " / " + bytes(receiving.total) : ""}
      {receiving.remaining !== undefined && " · 预计 " + remainingTime(receiving.remaining) + "后完成传输"}
    </small>}
    {transfer.phase === "failed" && <small role="alert">{transfer.message}</small>}
  </div>;
}
const tabs: Array<{ id: Tab; label: string; icon: typeof Database }> = [
  { id: "schema", label: "模式备份", icon: Database }, { id: "schedule", label: "自动备份", icon: CalendarClock },
  { id: "table", label: "单表备份", icon: Table2 }, { id: "records", label: "备份记录", icon: FileClock },
];
function bytes(value: number) { if (value < 1024) return `${value} B`; if (value < 1024 ** 2) return `${(value / 1024).toFixed(1)} KB`;
  if (value < 1024 ** 3) return `${(value / 1024 ** 2).toFixed(1)} MB`; return `${(value / 1024 ** 3).toFixed(2)} GB`; }
function download(blob: Blob, name: string) { const url = URL.createObjectURL(blob); const anchor = document.createElement("a");
  anchor.href = url; anchor.download = name; anchor.click(); window.setTimeout(() => URL.revokeObjectURL(url), 1000); }
function readBlobText(blob: Blob) { if (typeof blob.text === "function") return blob.text(); return new Promise<string>((resolve, reject) => {
  const reader = new FileReader(); reader.onload = () => resolve(String(reader.result ?? "")); reader.onerror = () => reject(reader.error); reader.readAsText(blob, "UTF-8");
}); }
function savedSchedule(settings: DatabaseBackupView["settings"]) {
  return { enabled: settings.scheduleEnabled, cycle: settings.cycle || "DAILY", weekday: settings.weekday || 1,
    hour: settings.hour, retentionCopies: settings.retentionCopies || 7, retentionDays: settings.retentionDays || 30,
    fileVersion: settings.fileVersion || "" };
}

export function DatabaseBackupPage({ csrfToken, nodeId=browserScope().nodeId, unlocked = false, unlockToken = "", windowId = "", onRequireUnlock = () => undefined }: {
  csrfToken: string; nodeId?: string|null; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
}) {
  const [view, setView] = useState<DatabaseBackupView | null>(null); const [tab, setTab] = useState<Tab>(new URLSearchParams(window.location.search).get("tab")==="schedule"?"schedule":"schema");
  const [loading, setLoading] = useState(true); const [busy, setBusy] = useState(false); const [error, setError] = useState<string | null>(null);
  const [fileVersion, setFileVersion] = useState(""); const [table, setTable] = useState(""); const [manualReady, setManualReady] = useState(false);
  const [detail, setDetail] = useState<DatabaseBackupView["records"][number] | null>(null);
  const [detailLog, setDetailLog] = useState(""); const [detailLogError, setDetailLogError] = useState<string | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [manual, setManual] = useState({ databaseHost: "", databasePort: 5236, databaseUsername: "", databasePassword: "",
    schema: "", fileName: "", localDirectory: "", remoteDirectory: "", fileVersion: "" });
  const [schedule, setSchedule] = useState({ enabled: false, cycle: "DAILY", weekday: 1, hour: 0, retentionCopies: 7, retentionDays: 30, fileVersion: "" });
  const [scheduledIds,setScheduledIds]=useState<Set<string>>(new Set());
  const [historyNote,setHistoryNote]=useState("");
  const [planLoaded,setPlanLoaded]=useState(false);
  const foreignOwner=Boolean(nodeId && view?.ownerNodeId && view.ownerNodeId!==nodeId);
  const planLocked=foreignOwner || Boolean(nodeId && !planLoaded);
  const scheduleDirty = useRef(false);
  const stateGeneration = useRef(0);
  const mutationPending = useRef(false);
  const transferController = useRef<AbortController | null>(null);
  const [transfer, setTransfer] = useState<BackupTransfer | null>(null);
  useEffect(() => {
    setTransfer(null);
    return () => { transferController.current?.abort(); transferController.current = null; };
  }, [nodeId, unlocked]);
  const load = useCallback(async (quiet = false) => {
    if (mutationPending.current) return;
    const generation = ++stateGeneration.current;
    if (!quiet) {setLoading(true);setPlanLoaded(false);}
    setError(null);
    try {
      const readPlan=Boolean(nodeId && tab==="schedule");
      const result = readPlan ? await api.databaseBackupSchedule() : await api.databaseBackup();
      if (generation !== stateGeneration.current) return;
      if (nodeId && (tab==="schedule" || tab==="records")) {
        try {
          const history=await api.automaticBackupHistory();
          if(generation!==stateGeneration.current)return;
          const ids=new Set(history.records.map(r=>r.id)); setScheduledIds(ids);
          result.records=[...history.records,...result.records.filter(r=>!ids.has(r.id))].sort((a,b)=>b.startedAt.localeCompare(a.startedAt));
          setHistoryNote([history.activeMarker?"自动备份正在运行或等待核查":"",history.limited?"仅返回最近 1000 条自动备份记录":""].filter(Boolean).join(" · "));
        } catch(e){if(generation!==stateGeneration.current)return;setScheduledIds(new Set());setHistoryNote(e instanceof Error?"自动备份记录："+e.message:"自动备份记录读取失败");}
      }else{setScheduledIds(new Set());setHistoryNote("");}
      setPlanLoaded(readPlan);
      setView(result);
      if (!scheduleDirty.current) setSchedule(savedSchedule(result.settings));
    } catch (reason) {
      if (generation === stateGeneration.current) setError(reason instanceof Error ? reason.message : "备份状态读取失败");
    } finally {
      if (generation === stateGeneration.current) setLoading(false);
    }
  }, [nodeId,nodeId?tab:""]);
  useEffect(() => { void load(); return () => { stateGeneration.current++; }; }, [load]);
  useEffect(() => { if (!view || manualReady) return; setManual({ databaseHost: view.databaseHost, databasePort: view.databasePort || 5236,
    databaseUsername: view.databaseUsername, databasePassword: "", schema: view.schema, fileName: "",
    localDirectory: view.settings.localDirectory, remoteDirectory: view.settings.remoteDirectory, fileVersion: "" }); setManualReady(true); }, [view, manualReady]);
  useEffect(() => { if (!view?.running) return; const timer = window.setInterval(() => void load(true), 1200); return () => window.clearInterval(timer); }, [view?.running, load]);
  const operate = async (action: () => Promise<DatabaseBackupView>) => {
    if (!unlocked) { onRequireUnlock(); return; }
    if (mutationPending.current) return;
    mutationPending.current = true;
    stateGeneration.current++;
    setLoading(false); setBusy(true); setError(null);
    try { setView(await action()); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "操作失败"); }
    finally { mutationPending.current = false; setBusy(false); }
  };
  const activeBusy = busy || Boolean(view?.running);
  const unsavedSchedule = Boolean(view && JSON.stringify(schedule) !== JSON.stringify(savedSchedule(view.settings)));
  const editSchedule = (changes: Partial<typeof schedule>) => {
    const next = { ...schedule, ...changes };
    scheduleDirty.current = !view || JSON.stringify(next) !== JSON.stringify(savedSchedule(view.settings));
    setSchedule(next);
  };
  const saveSchedule = (keepDisabled = false) => operate(async () => {
    if (planLocked) throw new Error("当前系统不能修改该备份计划");
    const choice = keepDisabled && view ? { ...savedSchedule(view.settings), enabled: false } : schedule;
    const input = nodeId ? {
      ...choice,
      targetId: view?.settings.scheduleTargetId,
      previousPublicationId: view?.settings.schedulePublicationId || null,
      publicationId: crypto.randomUUID().replace(/-/g, ""),
    } : choice;
    const result = await api.saveDatabaseBackupSchedule(input, csrfToken, windowId, unlockToken);
    scheduleDirty.current = false;
    setSchedule(savedSchedule(result.settings));
    window.dispatchEvent(new Event("hr-node-configuration-changed"));
    return result;
  });
  const openDetail = async (record: DatabaseBackupView["records"][number]) => {
    setDetail(record); setDetailLog(""); setDetailLogError(null); setDetailLoading(true);
    try { setDetailLog(await readBlobText(await (scheduledIds.has(record.id)?api.automaticBackupArtifact(record.id,true,csrfToken,windowId,unlockToken):api.downloadDatabaseBackupLog(record.id, csrfToken, windowId, unlockToken)))); }
    catch (reason) { setDetailLogError(reason instanceof Error ? reason.message : "备份日志读取失败"); }
    finally { setDetailLoading(false); }
  };
  const downloadRecord = async (loader: () => Promise<Blob>, name: string) => {
    setError(null);
    try { download(await loader(), name); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "备份文件下载失败"); }
  };
  const downloadDmp = async (record: DatabaseBackupView["records"][number]) => {
    if (transferController.current) return;
    if (!unlocked) { onRequireUnlock(); return; }
    const controller = new AbortController();
    transferController.current = controller;
    const name = record.fileName;
    const recordId = record.id;
    const since = performance.now();
    setTransfer(nodeId ? { phase: "preparing", name, recordId, since } : { phase: "connecting", name, recordId });
    let started = since;
    const options: DownloadOptions = {
      signal: controller.signal,
      onProgress(received, contentLength) {
        if (controller.signal.aborted) return;
        const size = contentLength ?? record.sizeBytes;
        const total = size > 0 && received <= size ? size : undefined;
        const elapsed = performance.now() - started;
        const remaining = total && received > 0 && received < total && elapsed >= 1000
          ? Math.ceil((total - received) * elapsed / received / 1000) : undefined;
        setTransfer({ phase: "receiving", name, recordId, received, total, remaining });
      },
    };
    try {
      if (nodeId) {
        const {signal} = controller;
        const {id} = await api.prepareBackupDownload(record.id, scheduledIds.has(record.id), name, csrfToken, windowId, unlockToken, signal);
        if (!/^[a-f0-9]{32}$/.test(id)) throw new Error("无法获取下载任务，请刷新后重试");
        let browserStarted = false;
        for (;;) {
          if (signal.aborted) return;
          const status = await api.backupDownloadStatus(id, signal);
          if (signal.aborted) return;
          if (status.phase === "FAILED") throw new Error(status.message || "备份文件下载失败，请重试");
          if (status.phase === "COMPLETE") break;
          if (status.phase === "READY" && !browserStarted) {
            browserStarted = true;
            started = performance.now();
            const fileUrl = serviceUrl("api/center/backup-downloads/" + id + "/file");
            setTransfer({phase: "preparing", name, recordId, since: started, fileUrl});
            const link = document.createElement("a");
            link.href = fileUrl;
            link.download = name;
            document.body.appendChild(link);
            try { link.click(); } finally { link.remove(); }
          } else if (status.phase === "TRANSFERRING") {
            options.onProgress?.(status.sent, status.total);
          }
          await new Promise(resolve => window.setTimeout(resolve, status.phase === "TRANSFERRING" ? 900 : 600));
        }
      } else {
        const blob = await (scheduledIds.has(record.id)
          ? api.automaticBackupArtifact(record.id, false, csrfToken, windowId, unlockToken, options)
          : api.downloadDatabaseBackup(record.id, csrfToken, windowId, unlockToken, options));
        if (controller.signal.aborted) return;
        download(blob, name);
      }
      setTransfer({ phase: "handed-off", name, recordId });
    } catch (error) {
      if (!controller.signal.aborted) setTransfer({ phase: "failed", name, recordId,
        message: error instanceof Error ? error.message : "备份文件下载失败" });
    } finally {
      if (transferController.current === controller) transferController.current = null;
    }
  };
  const activeTransfer = transfer?.phase === "preparing" || transfer?.phase === "connecting" || transfer?.phase === "receiving" ? transfer : null;
  const existingBackups = view?.records.filter((record) => record.fileAvailable === true) ?? [];
  const automaticOverview = view && <section className="backup-overview" aria-label="备份概况"><BackupSummary view={view} automatic />
    {historyNote && <p role="status">{historyNote}</p>}
    {view.running && <RunningJobPanel job={view.activeJob} />}
    <header><h2>现有备份</h2><span>当前备份总数 {existingBackups.length} 份</span></header>
    <RecordRows scheduledIds={scheduledIds} records={existingBackups} filesOnly onDetail={openDetail} onAction={operate} onDownload={downloadRecord} onDmpDownload={downloadDmp} activeTransfer={activeTransfer} csrfToken={csrfToken} windowId={windowId} unlockToken={unlockToken}/>
  </section>;
  return <div className="database-backup-page">
    <header className="page-heading"><div><h1>数据库备份</h1></div><button className="icon-command" aria-label="刷新数据库备份状态" onClick={() => void load()}>
      <RotateCcw size={15} className={loading ? "is-spinning" : undefined} /></button></header>
    {error && <div className="backup-message is-error" role="alert"><AlertCircle size={14} />{error}</div>}
    {transfer && <BackupTransferStatus transfer={transfer} />}
    {view?.unavailableReason && <div className="backup-message"><AlertCircle size={14} />{view.unavailableReason}</div>}
    <section className="backup-workbench">
      <div className="backup-tabs" role="tablist">{tabs.map((item) => { const Icon = item.icon; return <button type="button" role="tab" aria-selected={tab === item.id}
        className={tab === item.id ? "is-active" : ""} onClick={() => setTab(item.id)} key={item.id}><Icon size={15} />{item.label}</button>; })}</div>
      {loading && !view ? <div className="backup-loading"><LoaderCircle size={18} className="is-spinning" />正在读取</div> : view && <div className="backup-content">
        {tab === "schema" && <div className="backup-operation-grid">
          <section className="backup-operation"><header><div><span className="backup-icon"><Archive size={18} /></span><div><h2>当前应用模式</h2><strong>{view.schema || "-"}</strong></div></div><span>DM · {view.database}</span></header>
            <div className="backup-form backup-manual-form"><div className="backup-manual-grid">
              <label><span>数据库地址</span><input value={manual.databaseHost} onChange={(e)=>setManual({...manual,databaseHost:e.target.value})}/></label>
              <label><span>端口</span><input type="number" min={1} max={65535} value={manual.databasePort} onChange={(e)=>setManual({...manual,databasePort:Number(e.target.value)})}/></label>
              <label><span>数据库用户</span><input value={manual.databaseUsername} onChange={(e)=>setManual({...manual,databaseUsername:e.target.value})}/></label>
              <label><span>数据库密码</span><input type="password" autoComplete="new-password" value={manual.databasePassword} onChange={(e)=>setManual({...manual,databasePassword:e.target.value})} placeholder="留空使用应用配置"/></label>
              <label><span>备份模式</span><input value={manual.schema} onChange={(e)=>setManual({...manual,schema:e.target.value})}/></label>
              <label><span>DMP 文件名</span><input value={manual.fileName} onChange={(e)=>setManual({...manual,fileName:e.target.value})} placeholder="留空自动命名"/></label>
              <label className="backup-wide"><span>应用服务器数据库备份保存路径</span><input value={manual.localDirectory} onChange={(e)=>setManual({...manual,localDirectory:e.target.value})}/></label>
              <label className="backup-wide"><span>数据库服务器临时目录</span><input value={manual.remoteDirectory} onChange={(e)=>setManual({...manual,remoteDirectory:e.target.value})}/></label>
              <label className="backup-wide"><span>FILE_VERSION</span><input value={manual.fileVersion} onChange={(e)=>setManual({...manual,fileVersion:e.target.value})} placeholder="留空使用当前版本"/></label>
            </div>
              <button aria-label="开始备份" className="backup-primary" disabled={!view.available || activeBusy || !manual.databaseHost.trim() || !manual.databaseUsername.trim() || !manual.schema.trim()} onClick={() => void operate(() => api.startSchemaBackup(manual, csrfToken, windowId, unlockToken))}>
                {activeBusy ? <LoaderCircle size={15} className="is-spinning" /> : <UploadCloud size={15} />}{activeBusy ? "正在备份" : "开始备份"}</button></div></section>
          <JobPanel job={view.activeJob} />
        </div>}
        {tab === "schedule" && <div className="backup-operation-grid"><section className="schedule-panel"><header><div className="schedule-heading"><h2>自动模式备份</h2>
          <span className={`schedule-saved-state ${view.settings.scheduleEnabled ? "is-enabled" : "is-stopped"}`}>
            {view.settings.scheduleEnabled ? <Check size={14}/> : <X size={14}/>}{view.settings.scheduleEnabled ? "已启用" : "已停止"}</span></div>
          <label className="schedule-switch-control" title="修改后需保存计划"><input role="switch" aria-label="自动备份计划" type="checkbox" checked={schedule.enabled} disabled={busy || planLocked} onChange={(e) => editSchedule({ enabled: e.target.checked })} /><span aria-hidden="true" />启用</label></header>
          {view.settings.scheduleStopPending && !foreignOwner && <div role="status"><p>数据库配置已变化，自动备份已停用。核对绑定后可重新启用，也可保持停用。</p><button disabled={busy || planLocked} onClick={()=>void saveSchedule(true)}>保持停用</button></div>}
          {foreignOwner && <p role="status">该计划由 {view.ownerNodeName || view.ownerNodeId} 管理</p>}
          <fieldset className="schedule-grid" disabled={busy || planLocked}><label><span>周期</span><select value={schedule.cycle} onChange={(e) => editSchedule({ cycle: e.target.value })}><option value="DAILY">每天</option><option value="THREE_DAYS">每三天</option><option value="WEEKLY">每周</option></select></label>
            {schedule.cycle === "WEEKLY" && <label><span>星期</span><select value={schedule.weekday} onChange={(e) => editSchedule({ weekday: Number(e.target.value) })}>{["一","二","三","四","五","六","日"].map((v,i)=><option value={i+1} key={v}>星期{v}</option>)}</select></label>}
            <label><span>执行时间</span><select value={schedule.hour} onChange={(e) => editSchedule({ hour: Number(e.target.value) })}>{Array.from({length:24},(_,i)=><option value={i} key={i}>{String(i).padStart(2,"0")}:00</option>)}</select></label>
            <label><span>保留份数</span><input type="number" min={1} max={365} value={schedule.retentionCopies} onChange={(e)=>editSchedule({retentionCopies:Number(e.target.value)})}/></label>
            <label><span>保留天数</span><input type="number" min={1} max={3650} value={schedule.retentionDays} onChange={(e)=>editSchedule({retentionDays:Number(e.target.value)})}/></label>
            <label><span>FILE_VERSION</span><input value={schedule.fileVersion} onChange={(e)=>editSchedule({fileVersion:e.target.value})} placeholder="可留空"/></label></fieldset>
          <footer><span className={unsavedSchedule ? "schedule-unsaved" : "schedule-synced"} role="status">{unsavedSchedule ? "有未保存修改" : "计划已保存"}</span>
            <button className="backup-primary" disabled={!view.available || busy || planLocked || !unsavedSchedule} onClick={() => void saveSchedule()}>{busy ? "正在保存" : "保存计划"}</button></footer></section>
          {automaticOverview}</div>}
        {tab === "table" && <div className="table-backup-layout"><section><header><h2>单表备份</h2><span>执行前先校验表是否存在</span></header><div className="backup-form">
          <label><span>表名</span><input value={table} onChange={(e)=>setTable(e.target.value)} placeholder={`${view.schema || "SCHEMA"}.A01`} /></label>
          <label><span>FILE_VERSION</span><input value={fileVersion} onChange={(e)=>setFileVersion(e.target.value)} placeholder="可留空" /></label>
          <button className="backup-primary" disabled={!view.available || activeBusy || !table.trim()} onClick={() => void operate(() => api.startTableBackup(table, fileVersion, csrfToken, windowId, unlockToken))}>备份该表</button></div></section>
          <section className="table-history"><header><h2>最近单表备份</h2></header><RecordRows scheduledIds={scheduledIds} records={view.records.filter((record)=>record.kind.includes("TABLE"))} compact onDetail={openDetail} onAction={operate} onDownload={downloadRecord} onDmpDownload={downloadDmp} activeTransfer={activeTransfer} csrfToken={csrfToken} windowId={windowId} unlockToken={unlockToken}/></section></div>}
        {tab === "records" && <section className="backup-records"><header><h2>备份记录</h2><span>{view.records.length} 条</span></header><RecordRows scheduledIds={scheduledIds} records={view.records} onDetail={openDetail} onAction={operate} onDownload={downloadRecord} onDmpDownload={downloadDmp} activeTransfer={activeTransfer} csrfToken={csrfToken} windowId={windowId} unlockToken={unlockToken}/></section>}
      </div>}
    </section>
    {detail && <div className="backup-detail-backdrop" onMouseDown={(event) => { if (event.target === event.currentTarget) setDetail(null); }}>
      <aside className="backup-detail" role="dialog" aria-modal="true" aria-label="备份详情">
        <header><div><strong>备份详情</strong><span>{detail.fileName}</span></div><button aria-label="关闭备份详情" onClick={() => setDetail(null)}><X size={17}/></button></header>
        <div className="backup-detail__body">
          <dl><Detail label="执行结果" value={detail.message}/><Detail label="开始时间" value={new Date(detail.startedAt).toLocaleString()}/>
            <Detail label="完成时间" value={detail.finishedAt ? new Date(detail.finishedAt).toLocaleString() : "-"}/><Detail label="文件大小" value={bytes(detail.sizeBytes)}/>
            <Detail label="DMP 文件" value={detail.filePath} wide mono/><Detail label="日志文件" value={detail.logPath} wide mono/></dl>
          <section><h2>执行命令</h2><pre>{detail.command || "-"}</pre></section>
          <section className="backup-detail__log"><h2>执行日志</h2>{detailLogError
            ? <div className="backup-detail__error" role="alert"><AlertCircle size={14} />日志读取失败：{detailLogError}</div>
            : <pre>{detailLoading ? "正在读取..." : detailLog || "日志为空"}</pre>}</section>
        </div>
      </aside>
    </div>}
  </div>;
}

function Detail({ label, value, wide = false, mono = false }: { label: string; value: string; wide?: boolean; mono?: boolean }) {
  return <div className={wide ? "is-wide" : ""}><dt>{label}</dt><dd className={mono ? "is-mono" : ""}>{value || "-"}</dd></div>;
}

function BackupSummary({ view, automatic = false }: { view: DatabaseBackupView; automatic?: boolean }) {
  const last = [...view.records].filter((record) => record.finishedAt && (!automatic || record.kind === "SCHEMA_AUTO"))
    .sort((a, b) => Date.parse(b.finishedAt!) - Date.parse(a.finishedAt!))[0];
  return <dl className="backup-result-summary"><div><dt>{automatic ? "上次自动备份" : "上次结果"}</dt><dd className={last ? `is-${last.status.toLowerCase()}` : ""}>{last ? <>
    {last.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}<span>{last.message}<small>{new Date(last.finishedAt!).toLocaleString()}</small></span></> : automatic ? "暂无自动备份结果" : "暂无备份结果"}</dd></div>
    <div><dt>下次执行</dt><dd>{view.settings.scheduleEnabled && view.settings.nextRunAt ? new Date(view.settings.nextRunAt).toLocaleString() : "未安排"}</dd></div></dl>;
}

function JobPanel({ job }: { job: DatabaseBackupView["activeJob"] }) {
  return <section className="backup-progress" aria-label="备份任务进度"><header><h2>任务进度</h2>
    <span className={job ? `is-${job.status.toLowerCase()}` : ""}>{job?.message ?? "暂无任务"}</span></header>
    <div>{job ? job.stages.map((stage) => <div className={`backup-stage is-${stage.status.toLowerCase()}`} key={stage.key}>
      <span>{stage.status === "RUNNING" ? <LoaderCircle className="is-spinning" size={14}/> : stage.status === "SUCCEEDED" ? <Check size={14}/> : stage.status === "FAILED" ? <X size={14}/> : null}</span>
      <div><strong>{stage.label}</strong><small>{stage.message}</small></div>
    </div>) : <div className="backup-empty">开始备份后在此查看进度</div>}</div>
    {job?.log && <details className="backup-live-log" open><summary><FileClock size={14}/>执行日志</summary><pre>{job.log}</pre></details>}
  </section>;
}

function RunningJobPanel({ job }: { job: DatabaseBackupView["activeJob"] }) {
  if (!job) return <div className="backup-running" role="status"><LoaderCircle size={14} className="is-spinning"/>备份正在运行，等待任务详情</div>;
  const stage = job.stages.find((item) => item.status === "RUNNING");
  return <div className="backup-running"><div role="status"><LoaderCircle size={14} className="is-spinning"/><strong>{job.message}</strong>
    <span>{stage?.label ?? "执行中"} · {job.stages.filter((item) => item.status === "SUCCEEDED").length} / {job.stages.length} 阶段</span></div>
    <details className="backup-live-log"><summary><FileClock size={14}/>执行日志</summary>
      <ol>{job.stages.map((item) => <li key={item.key}>{item.label}：{item.message}</li>)}</ol>
      <pre>{job.log || "等待运行时输出"}</pre></details></div>;
}

function RecordRows({ scheduledIds,records, compact = false, filesOnly = false, onDetail, onAction, onDownload, onDmpDownload, activeTransfer, csrfToken, windowId, unlockToken }: { scheduledIds?:Set<string>;records: DatabaseBackupView["records"]; compact?: boolean; filesOnly?: boolean;
  onDetail: (record: DatabaseBackupView["records"][number]) => Promise<void>;
  onAction: (action: () => Promise<DatabaseBackupView>) => Promise<void>;
  onDmpDownload: (record: DatabaseBackupView["records"][number]) => Promise<void>; activeTransfer: BackupTransfer | null;
  onDownload: (loader: () => Promise<Blob>, name: string) => Promise<void>; csrfToken:string;windowId:string;unlockToken:string }) {
  const downloadInProgress = activeTransfer !== null;
  if (!records.length) return <div className="backup-empty">{filesOnly ? "暂无可用备份文件" : "暂无备份记录"}</div>;
  return <div className={`backup-record-list${compact ? " is-compact" : ""}`}>{records.map((record) => <article key={record.id}><div className={`record-status is-${record.status.toLowerCase()}`}>{record.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}</div>
    <div className="record-main"><strong title={record.fileName}>{record.fileName}</strong><span>{new Date(record.startedAt).toLocaleString()} · {bytes(record.sizeBytes)}</span><small className={activeTransfer?.recordId === record.id ? "backup-row-progress" : undefined}>{activeTransfer?.recordId === record.id ? (activeTransfer.phase === "receiving" ? "下载中，请勿重复点击" : "准备下载中，请稍候") : record.status === "SUCCEEDED" && record.fileAvailable === false ? "备份文件不可用" : `${record.status === "SUCCEEDED" ? "成功" : record.status === "FAILED" ? "失败" : record.status} · ${record.message}`}</small></div>
    <div className="record-actions"><button title="查看详情" aria-label={`查看 ${record.fileName} 详情`} onClick={() => void onDetail(record)}><Eye size={14}/></button>{record.status === "SUCCEEDED" && <button disabled={downloadInProgress || record.fileAvailable === false} title={downloadInProgress ? activeTransfer.phase === "receiving" ? "正在传输备份文件" : downloadHint : record.fileAvailable === false ? "备份文件不可用" : "下载 DMP"} aria-label={`下载 ${record.fileName}`} onClick={() => void onDmpDownload(record)}>{activeTransfer?.recordId === record.id ? <LoaderCircle className="is-spinning download-spin" size={15} aria-hidden="true"/> : <Download size={14}/>}</button>}
      <DownloadButton title="下载日志" aria-label={`下载 ${record.fileName} 日志`} onClick={() => onDownload(()=>scheduledIds?.has(record.id)?api.automaticBackupArtifact(record.id,true,csrfToken,windowId,unlockToken):api.downloadDatabaseBackupLog(record.id,csrfToken,windowId,unlockToken),`${record.fileName}.log`)}><FileClock size={14}/></DownloadButton>
      {!filesOnly && record.kind === "TABLE_MANUAL" && record.status === "SUCCEEDED" && <button disabled={record.fileAvailable === false} title={record.fileAvailable === false ? "备份文件不可用" : "还原该表"} aria-label={`还原 ${record.fileName}`} onClick={() => void onAction(()=>api.restoreTableBackup(record.id,csrfToken,windowId,unlockToken))}><RotateCcw size={14}/></button>}
      {!filesOnly && !scheduledIds?.has(record.id) && <button disabled={record.fileAvailable === false} title={record.fileAvailable === false ? "备份文件不可用" : "删除文件"} aria-label={`删除 ${record.fileName}`} onClick={() => void onAction(()=>api.deleteDatabaseBackup(record.id,csrfToken,windowId,unlockToken))}><Trash2 size={14}/></button>}</div></article>)}</div>;
}
