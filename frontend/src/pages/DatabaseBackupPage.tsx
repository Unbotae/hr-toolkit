import { downloadHint } from "../components/DownloadButton";
import { AlertCircle, Archive, CalendarClock, Check, Database, Download, Eye, FileClock, LoaderCircle, RotateCcw, Table2, Trash2, UploadCloud, X } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, type DatabaseBackupView, type ScheduledBackupHistory } from "../api/client";
import { nodeScope } from "../api/workspace-scope";
import "./database-backup.css";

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
  anchor.href = url; anchor.download = name; anchor.click(); URL.revokeObjectURL(url); }
function readBlobText(blob: Blob) { if (typeof blob.text === "function") return blob.text(); return new Promise<string>((resolve, reject) => {
  const reader = new FileReader(); reader.onload = () => resolve(String(reader.result ?? "")); reader.onerror = () => reject(reader.error); reader.readAsText(blob, "UTF-8");
}); }
function savedSchedule(settings: DatabaseBackupView["settings"]) {
  return { enabled: settings.scheduleEnabled, cycle: settings.cycle || "DAILY", weekday: settings.weekday || 1,
    hour: settings.hour, retentionCopies: settings.retentionCopies || 7, retentionDays: settings.retentionDays || 30,
    fileVersion: settings.fileVersion || "" };
}

export function DatabaseBackupPage({ csrfToken, unlocked = false, unlockToken = "", windowId = "", onRequireUnlock = () => undefined,
  nodeScoped = false }: {
  csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void; nodeScoped?: boolean;
}) {
  const [view, setView] = useState<DatabaseBackupView | null>(null);
  const [tab, setTab] = useState<Tab>(nodeScoped ? "records" : "schema");
  const historyOnly = nodeScoped && !view?.available;
  const canReadSchedule = Boolean(nodeScoped && view?.settings.verified);
  const [loading, setLoading] = useState(true); const [busy, setBusy] = useState(false); const [error, setError] = useState<string | null>(null);
  const [fileVersion, setFileVersion] = useState(""); const [table, setTable] = useState(""); const [manualReady, setManualReady] = useState(false);
  const [detail, setDetail] = useState<DatabaseBackupView["records"][number] | null>(null);
  const [detailLog, setDetailLog] = useState(""); const [detailLogError, setDetailLogError] = useState<string | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const activeDetail = useRef<AbortController | null>(null);
  const [downloading, setDownloading] = useState("");
  const [transfer, setTransfer] = useState<BackupTransfer | null>(null);
  const activeDownload = useRef<AbortController | null>(null);
  const [manual, setManual] = useState({ databaseHost: "", databasePort: 5236, databaseUsername: "", databasePassword: "",
    schema: "", fileName: "", localDirectory: "", remoteDirectory: "", fileVersion: "" });
  const [schedule, setSchedule] = useState({ enabled: false, cycle: "DAILY", weekday: 1, hour: 0, retentionCopies: 7, retentionDays: 30, fileVersion: "" });
  const scheduleDirty = useRef(false);
  const [scheduleView, setScheduleView] = useState<DatabaseBackupView | null>(null);
  const [scheduledHistory, setScheduledHistory] = useState<ScheduledBackupHistory | null>(null);
  const [scheduledHistoryError, setScheduledHistoryError] = useState("");
  const publicationKey = "hr-backup-schedule-publication:" + nodeScope();
  const [pendingPublication, setPendingPublication] = useState<string | null>(() =>
    nodeScoped ? sessionStorage.getItem(publicationKey) : null);
  const [scheduleLoading, setScheduleLoading] = useState(false);
  const [scheduleError, setScheduleError] = useState<string | null>(null);
  const scheduleReadTarget = useRef<string | undefined>(undefined);
  const scheduleGeneration = useRef(0);
  const pendingScheduleRead = useRef(false);
  const stateGeneration = useRef(0);
  const historyGeneration = useRef(0);
  const mutationPending = useRef(false);
  const trackPublication = useCallback((id: string | null) => {
    if (id) sessionStorage.setItem(publicationKey, id);
    else sessionStorage.removeItem(publicationKey);
    setPendingPublication(id);
  }, [publicationKey]);
  const load = useCallback(async (quiet = false) => {
    if (mutationPending.current) return;
    const generation = ++stateGeneration.current;
    const historyRequest = quiet ? historyGeneration.current : ++historyGeneration.current;
    if (!quiet) setLoading(true);
    setError(null);
    try {
      const result = nodeScoped
        ? await (quiet ? api.databaseBackup(windowId, unlockToken, true) : api.databaseBackup(windowId, unlockToken))
        : await api.databaseBackup();
      if (generation === stateGeneration.current) {
        setView(result);
        if (!nodeScoped && !scheduleDirty.current) setSchedule(savedSchedule(result.settings));
      }
      if (quiet || !nodeScoped || historyRequest !== historyGeneration.current || mutationPending.current) return;
      if (result.settings.verified) {
        setScheduledHistoryError("");
        try {
          const history = await api.scheduledBackupHistory(windowId, unlockToken);
          if (historyRequest === historyGeneration.current) setScheduledHistory(history);
        } catch (reason) {
          if (historyRequest === historyGeneration.current) {
            setScheduledHistory(null);
            setScheduledHistoryError(reason instanceof Error ? reason.message : "自动备份记录读取失败");
          }
        }
      } else if (!result.settings.verified) {
        setScheduledHistory(null);
        setScheduledHistoryError("");
      }
    } catch (reason) {
      if (generation === stateGeneration.current) setError(reason instanceof Error ? reason.message : "备份状态读取失败");
    } finally {
      if (generation === stateGeneration.current) setLoading(false);
    }
  }, [nodeScoped, windowId, unlockToken]);
  const loadSchedule = useCallback(async () => {
    if (mutationPending.current) {
      pendingScheduleRead.current = true;
      return;
    }
    const generation = ++scheduleGeneration.current;
    setScheduleLoading(true);
    setScheduleError(null);
    try {
      const result = await api.databaseBackupSchedule(windowId, unlockToken);
      if (generation !== scheduleGeneration.current) return;
      setScheduleView(result);
      const confirmed = savedSchedule(result.settings);
      if (scheduleReadTarget.current && scheduleReadTarget.current !== result.settings.scheduleTargetId) {
        trackPublication(null);
        scheduleDirty.current = false;
      }
      scheduleReadTarget.current = result.settings.scheduleTargetId;
      const pending = sessionStorage.getItem(publicationKey);
      if (pending && result.settings.scheduleConsistent && result.settings.schedulePublicationId === pending) {
        trackPublication(null);
        scheduleDirty.current = false;
      }
      if (result.settings.scheduleStopPending
          && (result.settings.scheduleBindingChanged || !result.available || result.running)) {
        scheduleDirty.current = false;
      }
      setSchedule(draft => !scheduleDirty.current || JSON.stringify(draft) === JSON.stringify(confirmed) ? confirmed : draft);
    } catch (reason) {
      if (generation !== scheduleGeneration.current) return;
      setScheduleView(null);
      setScheduleError(reason instanceof Error ? reason.message : "自动备份计划读取失败");
    } finally {
      if (generation === scheduleGeneration.current) setScheduleLoading(false);
    }
  }, [windowId, unlockToken, publicationKey, trackPublication]);
  useEffect(() => { void load(); return () => { stateGeneration.current++; historyGeneration.current++; }; }, [load]);
  useEffect(() => {
    if (!nodeScoped || tab !== "schedule") return;
    void loadSchedule();
    return () => { scheduleGeneration.current++; pendingScheduleRead.current = false; };
  }, [nodeScoped, tab, loadSchedule]);
  useEffect(() => () => {
    activeDownload.current?.abort();
    activeDetail.current?.abort();
  }, []);
  useEffect(() => { if (!view || manualReady) return; setManual({ databaseHost: view.databaseHost, databasePort: view.databasePort || 5236,
    databaseUsername: view.databaseUsername, databasePassword: "", schema: view.schema, fileName: "",
    localDirectory: view.settings.localDirectory, remoteDirectory: view.settings.remoteDirectory, fileVersion: "" }); setManualReady(true); }, [view, manualReady]);
  const requiresReview = nodeScoped && Boolean(view?.running)
    && (!view?.activeJob || view.activeJob.status === "INTERRUPTED");
  useEffect(() => {
    if (requiresReview || !view?.running) return;
    const timer = window.setInterval(() => void load(true), 1200);
    return () => window.clearInterval(timer);
  }, [requiresReview, view?.running, load]);
  const operate = async (action: () => Promise<DatabaseBackupView>) => {
    if (!unlocked) { onRequireUnlock(); return; }
    if (mutationPending.current) return;
    mutationPending.current = true;
    stateGeneration.current++;
    setLoading(false); setBusy(true); setError(null);
    try { setView(await action()); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "操作失败"); }
    finally {
      mutationPending.current = false;
      setBusy(false);
      if (pendingScheduleRead.current) {
        pendingScheduleRead.current = false;
        void loadSchedule();
      }
    }
  };
  const activeBusy = busy || Boolean(view?.running);
  const planSettings = (nodeScoped ? scheduleView : view)?.settings;
  const scheduleUnavailable = nodeScoped && (scheduleLoading || !scheduleView);
  const planUnconfirmed = scheduleUnavailable || Boolean(pendingPublication);
  const planInconsistent = planSettings?.scheduleConsistent === false;
  const scheduleDisabled = busy || scheduleUnavailable;
  const scheduleStopOnly = nodeScoped && (!view?.available || Boolean(view.running) || Boolean(planSettings?.scheduleBindingChanged));
  const confirmingStop = Boolean(planSettings?.scheduleStopPending && !schedule.enabled);
  const canSaveSchedule = scheduleStopOnly
    ? Boolean((planSettings?.scheduleEnabled && !schedule.enabled) || confirmingStop) : Boolean(view?.available);
  const unsavedSchedule = Boolean(planSettings && JSON.stringify(schedule) !== JSON.stringify(savedSchedule(planSettings)));
  useEffect(() => {
    if (nodeScoped && planSettings && !unsavedSchedule) scheduleDirty.current = false;
  }, [nodeScoped, planSettings, unsavedSchedule]);
  const editSchedule = (changes: Partial<typeof schedule>) => {
    const next = { ...schedule, ...changes };
    scheduleDirty.current = !planSettings || JSON.stringify(next) !== JSON.stringify(savedSchedule(planSettings));
    setSchedule(next);
  };
  const saveSchedule = () => operate(async () => {
    const publicationId = nodeScoped
      ? Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, "0")).join("")
      : null;
    const input = publicationId ? { ...schedule, publicationId, previousPublicationId: planSettings?.schedulePublicationId ?? null,
      targetId: planSettings?.scheduleTargetId } : schedule;
    if (publicationId) trackPublication(publicationId);
    let result: DatabaseBackupView;
    try {
      result = await api.saveDatabaseBackupSchedule(input, csrfToken, windowId, unlockToken);
      if (publicationId && (result.settings.schedulePublicationId !== publicationId || !result.settings.scheduleConsistent)) {
        throw new Error("保存结果未确认，请刷新后核对数据库服务器上的计划");
      }
    } catch (reason) {
      if (nodeScoped) setScheduleView(null);
      throw reason;
    }
    if (nodeScoped) { trackPublication(null); setScheduleView(result); }
    scheduleDirty.current = false;
    setSchedule(savedSchedule(result.settings));
    return result;
  });
  const openDetail = async (record: DatabaseBackupView["records"][number]) => {
    activeDetail.current?.abort();
    const controller = new AbortController();
    activeDetail.current = controller;
    setDetail(record); setDetailLog(""); setDetailLogError(null); setDetailLoading(true);
    try {
      const blob = record.databaseServer
        ? await api.downloadScheduledBackupFile(record.id, true, csrfToken, windowId, unlockToken, controller.signal)
        : await api.downloadDatabaseBackupLog(record.id, csrfToken, windowId, unlockToken, controller.signal);
      const log = await readBlobText(blob);
      if (!controller.signal.aborted) setDetailLog(log);
    }
    catch (reason) {
      if (!controller.signal.aborted) setDetailLogError(reason instanceof Error ? reason.message : "备份日志读取失败");
    } finally {
      if (!controller.signal.aborted) setDetailLoading(false);
    }
  };
  const closeDetail = () => {
    activeDetail.current?.abort();
    setDetail(null);
  };
  const downloadRecord = async (
    loader: (signal: AbortSignal, onProgress: (received: number, total?: number) => void) => Promise<Blob>,
    name: string, sizeHint?: number, record?: DatabaseBackupView["records"][number],
  ) => {
    if (activeDownload.current) return;
    const controller = new AbortController();
    activeDownload.current = controller;
    setDownloading(name);
    const recordId = record?.id ?? name;
    const native = Boolean(nodeScoped && nodeScope() && record);
    const since = performance.now();
    setTransfer(native ? {phase:"preparing", name, recordId, since} : { phase: "connecting", name, recordId });
    let started = since;
    try {
      const onProgress = (received: number, contentLength?: number) => {
        if (controller.signal.aborted) return;
        const size = contentLength ?? sizeHint;
        const total = size && size > 0 && received <= size ? size : undefined;
        const elapsed = performance.now() - started;
        const remaining = total && received > 0 && received < total && elapsed >= 1000
          ? Math.ceil((total - received) * elapsed / received / 1000) : undefined;
        setTransfer({ phase: "receiving", name, recordId, received, total, remaining });
      };
      if (native && record) {
        const {signal} = controller;
        const {id} = await api.prepareBackupDownload(record.id, Boolean(record.databaseServer), name, csrfToken, windowId, unlockToken, signal);
        if (!/^[a-f0-9]{32}$/.test(id)) throw new Error("无法获取下载任务，请刷新后重试");
        let browserStarted = false;
        for (;;) {
          if (signal.aborted) return;
          const status = await api.backupDownloadStatus(id, signal);
          if (signal.aborted) return;
          if (status.phase === "FAILED") throw new Error(status.message || "备份文件下载失败，请重试");
          if (status.phase === "COMPLETE") break;
          if (status.phase === "READY" && !browserStarted) {
            if (record.databaseServer && record.sizeBytes && record.sizeBytes !== status.total) throw new Error("备份文件大小不一致，请刷新记录后重试");
            browserStarted = true;
            started = performance.now();
            const fileUrl = new URL("api/center/backup-downloads/" + id + "/file", document.baseURI).href;
            setTransfer({phase: "preparing", name, recordId, since: started, fileUrl});
            const link = document.createElement("a");
            link.href = fileUrl;
            link.download = name;
            document.body.appendChild(link);
            try { link.click(); } finally { link.remove(); }
          } else if (status.phase === "TRANSFERRING") {
            onProgress(status.sent, status.total);
          }
          await new Promise(resolve => window.setTimeout(resolve, status.phase === "TRANSFERRING" ? 900 : 600));
        }
      } else {
        const blob = await loader(controller.signal, onProgress);
        if (controller.signal.aborted) return;
        download(blob, name);
      }
      setTransfer({ phase: "handed-off", name, recordId });
    } catch (reason) {
      if (!controller.signal.aborted) setTransfer({ phase: "failed", name, recordId,
        message: reason instanceof Error && !(reason instanceof TypeError) ? reason.message : "下载中断，请重试" });
    } finally {
      activeDownload.current = null;
      if (!controller.signal.aborted) setDownloading("");
    }
  };
  const records = scheduledHistory?.records.length
    ? [...(view?.records ?? []), ...scheduledHistory.records.map(record => ({ ...record, databaseServer: true }))]
      .sort((a, b) => Date.parse(b.startedAt) - Date.parse(a.startedAt))
    : view?.records ?? [];
  const existingBackups = records.filter((record) => record.fileAvailable === true);
  const automaticOverview = view && <section className="backup-overview" aria-label="备份概况"><BackupSummary view={{ ...view, records }} automatic
    planKnown={!planUnconfirmed && !planInconsistent} planSettings={planSettings} />
    {view.running && <RunningJobPanel job={view.activeJob} />}
    <header><h2>现有备份</h2><span>当前备份总数 {existingBackups.length} 份</span></header>
    <RecordRows records={existingBackups} filesOnly downloading={downloading} onDetail={openDetail} onAction={operate} onDownload={downloadRecord} csrfToken={csrfToken} windowId={windowId} unlockToken={unlockToken}/>
  </section>;
  return <div className="database-backup-page">
    <header className="page-heading"><div><h1>数据库备份</h1></div><button className="icon-command" aria-label="刷新数据库备份状态" onClick={() => {
      void load().then(() => { if (nodeScoped && tab === "schedule") void loadSchedule(); });
    }}>
      <RotateCcw size={15} className={loading || (tab === "schedule" && scheduleLoading) ? "is-spinning" : undefined} /></button></header>
    {error && <div className="backup-message is-error" role="alert"><AlertCircle size={14} />{error}</div>}
    {tab === "schedule" && scheduleError && <div className="backup-message is-error" role="alert"><AlertCircle size={14} />{scheduleError}</div>}
    {(tab === "records" || tab === "schedule") && scheduledHistoryError && <div className="backup-message is-error" role="alert"><AlertCircle size={14} />{scheduledHistoryError}</div>}
    {(tab === "records" || tab === "schedule") && scheduledHistory?.activeMarker && <div className="backup-message"><AlertCircle size={14} />数据库服务器上的自动备份正在执行或等待核查</div>}
    {(tab === "records" || tab === "schedule") && scheduledHistory?.limited && <div className="backup-message">显示数据库服务器上最近 1000 条自动备份记录</div>}
    {tab === "schedule" && planSettings?.scheduleStopPending && <div className="backup-message">
      <AlertCircle size={14} />请保存停用状态，确认原计划停止后再更换备份环境。
    </div>}
    {tab === "schedule" && planSettings?.scheduleBindingChanged && !planSettings.scheduleStopPending && <div className="backup-message">
      <AlertCircle size={14} />{planSettings.scheduleEnabled
        ? `自动备份仍使用原数据库 ${planSettings.scheduleDatabase}。请先停用原计划，再验证当前数据库的备份环境。`
        : `原数据库 ${planSettings.scheduleDatabase} 的计划已停用。请验证当前数据库的备份环境。`}
    </div>}
    {transfer && <BackupTransferStatus transfer={transfer} />}
    {view?.unavailableReason && <div className="backup-message"><AlertCircle size={14} />{view.unavailableReason}</div>}
    {requiresReview && !historyOnly && <div className="backup-message"><AlertCircle size={14} />已有数据库备份任务待核查，请先核对远端进程、日志和备份文件</div>}
    <section className="backup-workbench">
      <div className="backup-tabs" role="tablist">{tabs.filter((item) =>
        !historyOnly || item.id === "records" || (item.id === "schedule" && canReadSchedule)).map((item) => { const Icon = item.icon; return <button type="button" role="tab" aria-selected={tab === item.id}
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
                {activeBusy && !requiresReview ? <LoaderCircle size={15} className="is-spinning" /> : <UploadCloud size={15} />}{requiresReview ? "待核查" : activeBusy ? "正在备份" : "开始备份"}</button></div></section>
          <JobPanel job={view.activeJob} />
        </div>}
        {tab === "schedule" && <div className="backup-operation-grid"><section className="schedule-panel"><header><div className="schedule-heading"><h2>自动模式备份</h2>
          <span className={`schedule-saved-state ${planSettings?.scheduleEnabled && !planUnconfirmed && !planInconsistent ? "is-enabled" : "is-stopped"}`}>
            {planUnconfirmed || planInconsistent ? <AlertCircle size={14}/> : planSettings?.scheduleEnabled ? <Check size={14}/> : <X size={14}/>}
            {scheduleLoading ? "读取中" : planUnconfirmed ? "未确认" : planInconsistent ? "待核查" : planSettings?.scheduleEnabled ? "已启用" : "已停止"}</span></div>
          <label className="schedule-switch-control" title="修改后需保存计划"><input role="switch" aria-label="自动备份计划" type="checkbox" checked={schedule.enabled} disabled={scheduleDisabled || (scheduleStopOnly && !planSettings?.scheduleEnabled)} onChange={(e) => editSchedule({ enabled: e.target.checked })} /><span aria-hidden="true" />启用</label></header>
          <fieldset className="schedule-grid" disabled={scheduleDisabled || scheduleStopOnly}><label><span>周期</span><select value={schedule.cycle} onChange={(e) => editSchedule({ cycle: e.target.value })}><option value="DAILY">每天</option><option value="THREE_DAYS">每三天</option><option value="WEEKLY">每周</option></select></label>
            {schedule.cycle === "WEEKLY" && <label><span>星期</span><select value={schedule.weekday} onChange={(e) => editSchedule({ weekday: Number(e.target.value) })}>{["一","二","三","四","五","六","日"].map((v,i)=><option value={i+1} key={v}>星期{v}</option>)}</select></label>}
            <label><span>执行时间</span><select value={schedule.hour} onChange={(e) => editSchedule({ hour: Number(e.target.value) })}>{Array.from({length:24},(_,i)=><option value={i} key={i}>{String(i).padStart(2,"0")}:00</option>)}</select></label>
            <label><span>保留份数</span><input type="number" min={1} max={365} value={schedule.retentionCopies} onChange={(e)=>editSchedule({retentionCopies:Number(e.target.value)})}/></label>
            <label><span>保留天数</span><input type="number" min={1} max={3650} value={schedule.retentionDays} onChange={(e)=>editSchedule({retentionDays:Number(e.target.value)})}/></label>
            <label><span>FILE_VERSION</span><input value={schedule.fileVersion} onChange={(e)=>editSchedule({fileVersion:e.target.value})} placeholder="可留空"/></label></fieldset>
          <footer><span className={unsavedSchedule ? "schedule-unsaved" : "schedule-synced"} role="status">{scheduleLoading ? "正在读取数据库服务器上的计划" : planUnconfirmed ? "请刷新后核对计划" : unsavedSchedule ? "有未保存修改" : planInconsistent ? "计划与定时任务状态不一致" : "计划已保存"}</span>
            <button className="backup-primary" disabled={!canSaveSchedule || scheduleDisabled || (!unsavedSchedule && !planInconsistent && !confirmingStop)} onClick={() => void saveSchedule()}>{busy ? "正在保存" : "保存计划"}</button></footer></section>
          {automaticOverview}</div>}
        {tab === "table" && <div className="table-backup-layout"><section><header><h2>单表备份</h2><span>执行前先校验表是否存在</span></header><div className="backup-form">
          <label><span>表名</span><input value={table} onChange={(e)=>setTable(e.target.value)} placeholder={`${view.schema || "SCHEMA"}.A01`} /></label>
          <label><span>FILE_VERSION</span><input value={fileVersion} onChange={(e)=>setFileVersion(e.target.value)} placeholder="可留空" /></label>
          <button className="backup-primary" disabled={!view.available || activeBusy || !table.trim()} onClick={() => void operate(() => api.startTableBackup(table, fileVersion, csrfToken, windowId, unlockToken))}>备份该表</button></div></section>
          <section className="table-history"><header><h2>最近单表备份</h2></header><RecordRows records={view.records.filter((record)=>record.kind.includes("TABLE"))} compact historyOnly={nodeScoped && activeBusy} downloading={downloading} onDetail={openDetail} onAction={operate} onDownload={downloadRecord} csrfToken={csrfToken} windowId={windowId} unlockToken={unlockToken}/></section></div>}
        {tab === "records" && <section className="backup-records"><header><h2>备份记录</h2><span>{records.length} 条</span></header><RecordRows records={records} historyOnly={historyOnly || nodeScoped && activeBusy} downloading={downloading} onDetail={openDetail} onAction={operate} onDownload={downloadRecord} csrfToken={csrfToken} windowId={windowId} unlockToken={unlockToken}/></section>}
      </div>}
    </section>
    {detail && <div className="backup-detail-backdrop" onMouseDown={(event) => { if (event.target === event.currentTarget) closeDetail(); }}>
      <aside className="backup-detail" role="dialog" aria-modal="true" aria-label="备份详情">
        <header><div><strong>备份详情</strong><span>{detail.fileName}</span></div><button aria-label="关闭备份详情" onClick={closeDetail}><X size={17}/></button></header>
        <div className="backup-detail__body">
          <dl><Detail label="执行结果" value={detail.message}/><Detail label="开始时间" value={new Date(detail.startedAt).toLocaleString()}/>
            <Detail label="完成时间" value={detail.finishedAt ? new Date(detail.finishedAt).toLocaleString() : "-"}/><Detail label="文件大小" value={bytes(detail.sizeBytes)}/>
            {detail.databaseServer ? <Detail label="执行编号" value={detail.id} wide mono/>
              : <><Detail label="DMP 文件" value={detail.filePath} wide mono/><Detail label="日志文件" value={detail.logPath} wide mono/></>}</dl>
          {!detail.databaseServer && <section><h2>执行命令</h2><pre>{detail.command || "-"}</pre></section>}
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

function BackupSummary({ view, automatic = false, planKnown = true, planSettings = view.settings }: {
  view: DatabaseBackupView; automatic?: boolean; planKnown?: boolean; planSettings?: DatabaseBackupView["settings"];
}) {
  const last = [...view.records].filter((record) => record.finishedAt && (!automatic || record.kind === "SCHEMA_AUTO"))
    .sort((a, b) => Date.parse(b.finishedAt!) - Date.parse(a.finishedAt!))[0];
  return <dl className="backup-result-summary"><div><dt>{automatic ? "上次自动备份" : "上次结果"}</dt><dd className={last ? `is-${last.status.toLowerCase()}` : ""}>{last ? <>
    {last.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}<span>{last.message}<small>{new Date(last.finishedAt!).toLocaleString()}</small></span></>
    : !planKnown ? "待确认" : automatic && planSettings.lastRunAt ? new Date(planSettings.lastRunAt).toLocaleString()
    : automatic ? "暂无自动备份结果" : "暂无备份结果"}</dd></div>
    <div><dt>下次执行</dt><dd>{!planKnown ? "待确认" : planSettings.scheduleEnabled && planSettings.nextRunAt
      ? formatScheduledRun(planSettings.nextRunAt, planSettings.scheduleTimezone) : "未安排"}</dd></div></dl>;
}

function formatScheduledRun(value: string, timezone?: string | null) {
  const date = new Date(value);
  if (!timezone) return date.toLocaleString();
  try {
    return date.toLocaleString(undefined, { timeZone: timezone, hourCycle: "h23" }) + " · " + timezone;
  } catch (reason) {
    if (!(reason instanceof RangeError)) throw reason;
    return date.toLocaleString(undefined, { timeZone: "UTC", hourCycle: "h23" }) + " · UTC";
  }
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

function RecordRows({ records, compact = false, filesOnly = false, historyOnly = false, downloading, onDetail, onAction, onDownload, csrfToken, windowId, unlockToken }: {
  records: DatabaseBackupView["records"]; compact?: boolean; filesOnly?: boolean; historyOnly?: boolean; downloading: string;
  onDetail: (record: DatabaseBackupView["records"][number]) => Promise<void>;
  onAction: (action: () => Promise<DatabaseBackupView>) => Promise<void>;
  onDownload: (loader: (signal: AbortSignal, onProgress: (received: number, total?: number) => void) => Promise<Blob>, name: string, sizeHint?: number, record?: DatabaseBackupView["records"][number]) => Promise<void>; csrfToken:string;windowId:string;unlockToken:string }) {
  if (!records.length) return <div className="backup-empty">{filesOnly ? "暂无可用备份文件" : "暂无备份记录"}</div>;
  const handleDownload = (record: DatabaseBackupView["records"][number], log: boolean) =>
    onDownload(async (signal, onProgress) => {
      if (!record.databaseServer) {
        return log ? api.downloadDatabaseBackupLog(record.id, csrfToken, windowId, unlockToken, signal)
          : api.downloadDatabaseBackup(record.id, csrfToken, windowId, unlockToken, signal, onProgress);
      }
      const file = await api.downloadScheduledBackupFile(record.id, log, csrfToken, windowId, unlockToken, signal, log ? undefined : onProgress);
      if (!log && file.size !== record.sizeBytes) throw new Error("备份文件大小不一致，请刷新记录后重试");
      return file;
    }, log ? `${record.databaseServer ? record.fileName.replace(/\.dmp$/i, "") : record.fileName}.log` : record.fileName, log ? undefined : record.sizeBytes, log ? undefined : record);
  return <div className={`backup-record-list${compact ? " is-compact" : ""}`}>{records.map((record) => <article key={record.id}><div className={`record-status is-${record.status.toLowerCase()}`}>{record.status === "SUCCEEDED" ? <Check size={14}/> : <AlertCircle size={14}/>}</div>
    <div className="record-main"><strong title={record.fileName}>{record.fileName}</strong><span>{new Date(record.startedAt).toLocaleString()} · {bytes(record.sizeBytes)}{record.databaseServer && " · 自动备份"}</span><small className={downloading === record.fileName ? "backup-row-progress" : undefined}>{downloading === record.fileName ? "正在处理下载，请勿重复点击" : record.status === "SUCCEEDED" && record.fileAvailable === false ? "备份文件不可用" : `${record.status === "SUCCEEDED" ? "成功" : record.status === "FAILED" ? "失败" : record.status} · ${record.message}`}</small></div>
    <div className="record-actions"><button title="查看详情" aria-label={`查看 ${record.fileName} 详情`} onClick={() => void onDetail(record)}><Eye size={14}/></button>{record.status === "SUCCEEDED" && <button disabled={!!downloading || record.fileAvailable === false} title={record.fileAvailable === false ? "备份文件不可用" : "下载 DMP"} aria-label={`下载 ${record.fileName}`} onClick={() => void handleDownload(record, false)}>{downloading === record.fileName ? <LoaderCircle size={15} className="is-spinning"/> : <Download size={14}/>}</button>}
      <button disabled={!!downloading} title="下载日志" aria-label={`下载 ${record.fileName} 日志`} onClick={() => void handleDownload(record, true)}><FileClock size={14}/></button>
      {!historyOnly && !filesOnly && record.kind === "TABLE_MANUAL" && record.status === "SUCCEEDED" && <button disabled={record.fileAvailable === false} title={record.fileAvailable === false ? "备份文件不可用" : "还原该表"} aria-label={`还原 ${record.fileName}`} onClick={() => void onAction(()=>api.restoreTableBackup(record.id,csrfToken,windowId,unlockToken))}><RotateCcw size={14}/></button>}
      {!record.databaseServer && !historyOnly && !filesOnly && <button disabled={record.fileAvailable === false} title={record.fileAvailable === false ? "备份文件不可用" : "删除文件"} aria-label={`删除 ${record.fileName}`} onClick={() => void onAction(()=>api.deleteDatabaseBackup(record.id,csrfToken,windowId,unlockToken))}><Trash2 size={14}/></button>}</div></article>)}</div>;
}
