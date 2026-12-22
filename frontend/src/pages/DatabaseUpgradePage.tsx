import { DownloadButton } from "../components/DownloadButton";
import { AlertCircle, AlertTriangle, Check, Database, Download, FileUp, LoaderCircle, Play, RotateCcw, SearchCheck, Trash2, X } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, type DatabaseUpgradeUpload, type DatabaseUpgradeView } from "../api/client";
import "./database-upgrade.css";

const CHUNK_BYTES = 512 * 1024;
const stages = [{ key: "FILE", label: "升级文件" }, { key: "DATABASE", label: "数据库连接" },
  { key: "PARSE", label: "脚本解析" }, { key: "EXECUTE", label: "脚本执行" },
  { key: "SUMMARY", label: "结果汇总" }];

function bytes(value: number) {
  if (value < 1024) return `${value} B`;
  if (value < 1024 ** 2) return `${(value / 1024).toFixed(1)} KB`;
  return `${(value / 1024 ** 2).toFixed(1)} MB`;
}
function download(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob); const anchor = document.createElement("a");
  anchor.href = url; anchor.download = name; anchor.click(); URL.revokeObjectURL(url);
}

export function DatabaseUpgradePage({ csrfToken, unlocked = false, unlockToken = "", windowId = "",
  onRequireUnlock = () => undefined, nodeScoped = false }: {
  csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
  nodeScoped?: boolean;
}) {
  const [data, setData] = useState<DatabaseUpgradeView | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [begin, setBegin] = useState(""); const [end, setEnd] = useState("");
  const [upload, setUpload] = useState<DatabaseUpgradeUpload | null>(null);
  const [confirmExecute, setConfirmExecute] = useState(false);
  const [executeError, setExecuteError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const uploadId = useRef<string | null>(null);
  const uploadController = useRef<AbortController | null>(null);
  const intentStorageKey = "hr-toolkit:database-upgrade:" + window.location.pathname + ":" + windowId;

  const showStatus = useCallback((status: DatabaseUpgradeView) => {
    if (nodeScoped && status.job && window.sessionStorage.getItem(intentStorageKey)?.startsWith(status.job.id + "|")) {
      window.sessionStorage.removeItem(intentStorageKey);
    }
    setData(status);
  }, [intentStorageKey, nodeScoped]);

  const load = useCallback(async (quiet = false) => {
    if (!quiet) setLoading(true); setError(null);
    try { showStatus(await api.databaseUpgrade(csrfToken, windowId, unlockToken)); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "数据库升级状态读取失败"); }
    finally { if (!quiet) setLoading(false); }
  }, [csrfToken, windowId, unlockToken, showStatus]);
  useEffect(() => { void load(); }, [load]);
  useEffect(() => {
    if (!nodeScoped) return;
    const abandonUpload = () => {
      uploadController.current?.abort();
      const id = uploadId.current;
      uploadId.current = null;
      if (id) void api.cancelDatabaseUpgradeUpload(id, csrfToken, windowId, unlockToken).catch(() => undefined);
    };
    window.addEventListener("pagehide", abandonUpload);
    return () => {
      window.removeEventListener("pagehide", abandonUpload);
      abandonUpload();
    };
  }, [csrfToken, nodeScoped, unlockToken, windowId]);
  useEffect(() => {
    if (data?.job?.status !== "RUNNING") return;
    const timer = window.setInterval(() => void load(true), 1000); return () => window.clearInterval(timer);
  }, [data?.job?.status, load]);

  const requireRisk = (operation: () => void) => { if (!unlocked) onRequireUnlock(); else operation(); };
  const chooseFile = async (file: File) => {
    if (!unlocked) { onRequireUnlock(); return; }
    if (uploadController.current) return;
    const controller = nodeScoped ? new AbortController() : null;
    uploadController.current = controller;
    const signal = controller?.signal;
    setError(null);
    try {
      const started = await api.beginDatabaseUpgradeUpload(file.name, file.size, csrfToken, windowId, unlockToken, signal);
      if (signal?.aborted) {
        await api.cancelDatabaseUpgradeUpload(started.id, csrfToken, windowId, unlockToken);
        return;
      }
      uploadId.current = started.id; setUpload(started);
      let offset = 0;
      while (offset < file.size) {
        const chunk = file.slice(offset, Math.min(offset + CHUNK_BYTES, file.size));
        const state = await api.appendDatabaseUpgradeUpload(started.id, offset, chunk, csrfToken, windowId, unlockToken, signal);
        offset += chunk.size; setUpload(state);
      }
      setData(await api.completeDatabaseUpgradeUpload(started.id, csrfToken, windowId, unlockToken, signal));
      setUpload(null); uploadId.current = null;
    } catch (reason) {
      const failedUploadId = uploadId.current;
      if (failedUploadId) {
        try { await api.cancelDatabaseUpgradeUpload(failedUploadId, csrfToken, windowId, unlockToken); }
        catch { /* The original upload error is more useful; backend cleanup also runs on process close. */ }
      }
      uploadId.current = null;
      if (!signal?.aborted) { setError(reason instanceof Error ? reason.message : "升级文件上传失败"); setUpload(null); }
    } finally {
      if (uploadController.current === controller) uploadController.current = null;
    }
  };
  const start = async (mode: "PREFLIGHT" | "EXECUTE") => {
    setSubmitting(true); setError(null); if (mode === "EXECUTE") setExecuteError(null);
    try {
      let view: DatabaseUpgradeView;
      if (nodeScoped) {
        const previous = window.sessionStorage.getItem(intentStorageKey);
        const binding = data?.database.bindingRevision;
        if (!binding) throw new Error("请刷新并核对当前数据库连接");
        const parameters = [mode, begin, end, binding].join("|");
        if (previous && !previous.endsWith("|" + parameters)) {
          throw new Error("上一次升级请求仍待确认，请先刷新查看任务状态");
        }
        const intentId = previous?.split("|", 1)[0] ?? window.crypto.randomUUID();
        window.sessionStorage.setItem(intentStorageKey, intentId + "|" + parameters);
        const current = previous ? await api.databaseUpgrade(csrfToken, windowId, unlockToken) : null;
        view = current?.job?.id === intentId ? current
          : await api.startDatabaseUpgrade(mode, begin, end, csrfToken, windowId, unlockToken, intentId, binding);
        window.sessionStorage.removeItem(intentStorageKey);
      } else view = await api.startDatabaseUpgrade(mode, begin, end, csrfToken, windowId, unlockToken);
      showStatus(view);
      setConfirmExecute(false); }
    catch (reason) { const message = reason instanceof Error ? reason.message : "数据库升级启动失败";
      if (nodeScoped && typeof reason === "object" && reason !== null && "status" in reason
          && reason.status === 400) window.sessionStorage.removeItem(intentStorageKey);
      setError(message); if (mode === "EXECUTE") setExecuteError(message); }
    finally { setSubmitting(false); }
  };
  const remove = async () => requireRisk(() => void (async () => {
    try { setData(await api.removeDatabaseUpgradeFile(csrfToken, windowId, unlockToken)); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "升级文件移除失败"); }
  })());
  const downloadArtifact = async (kind: "full" | "failures", id: string) => {
    setError(null);
    try {
      const blob = kind === "full" ? await api.downloadDatabaseUpgradeLog(id, csrfToken, windowId, unlockToken)
        : await api.downloadDatabaseUpgradeFailures(id, csrfToken, windowId, unlockToken);
      download(blob, kind === "full" ? `DBUpgrade-${id}.log` : `DBUpdateLog-${id}.txt`);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "升级结果下载失败"); }
  };

  const job = data?.job; const busy = job?.status === "RUNNING" || Boolean(upload);
  const usable = Boolean(data?.file.valid && data.database.verified && !busy);
  const progress = job?.total ? Math.min(100, Math.round(job.currentIndex / job.total * 100)) : 0;
  const scriptWarning = Boolean(job?.finishedAt && job.status === "FAILED" && job.errorCategory === "SCRIPT" && job.failedCount > 0);
  const resultClass = scriptWarning || job?.status === "INTERRUPTED" ? "warning" : job?.status.toLowerCase();
  const resultMessage = scriptWarning ? `执行结束 · ${job!.failedCount} 条失败` : job?.message;

  return <div className="db-upgrade-page">
    <header className="page-heading db-upgrade-heading"><div><h1>数据库升级</h1></div>
      <button type="button" className="icon-command" aria-label="刷新数据库升级状态" onClick={() => void load()} disabled={loading}>
        <RotateCcw size={15} className={loading ? "is-spinning" : undefined} /></button></header>
    {error && <div className="db-upgrade-error" role="alert"><AlertCircle size={15} />{error}</div>}
    {loading && !data ? <div className="db-upgrade-loading"><LoaderCircle size={18} className="is-spinning" />正在读取</div> : data && <>
      <section className="db-upgrade-setup">
        <div className="db-file-pane">
          <header><strong>升级文件</strong><div>
            {data.file.present && <button type="button" aria-label="移除升级文件" onClick={() => void remove()} disabled={busy}><Trash2 size={14} /></button>}
            <label className="db-file-select"><FileUp size={14} />选择文件<input aria-label="选择升级文件" type="file" accept=".db" disabled={busy}
              onChange={(event) => { const file = event.currentTarget.files?.[0]; if (file) void chooseFile(file); event.currentTarget.value = ""; }} /></label>
          </div></header>
          {upload ? <div className="db-uploading"><span><LoaderCircle size={15} className="is-spinning" />正在上传</span>
            <div><i style={{ width: `${upload.totalBytes ? upload.uploadedBytes / upload.totalBytes * 100 : 0}%` }} /></div>
            <small>{bytes(upload.uploadedBytes)} / {bytes(upload.totalBytes)}</small></div>
            : data.file.present ? <div className="db-file-detail">
              <div className={`db-file-state ${data.file.valid ? "is-valid" : "is-invalid"}`}>
                {data.file.valid ? <Check size={15} /> : <X size={15} />}<b>{data.file.name}</b><span>{data.file.valid ? "检测通过" : "文件无效"}</span></div>
              <dl><div><dt>文件大小</dt><dd>{bytes(data.file.sizeBytes)}</dd></div><div><dt>脚本数量</dt><dd>{data.file.scriptCount} 条脚本</dd></div></dl>
              {data.file.error && <p>{data.file.error}</p>}
            </div> : <div className="db-file-empty"><FileUp size={22} /><strong>选择 UpdTabSql.db</strong></div>}
        </div>
        <div className="db-parameter-pane">
          <header><strong>执行参数</strong><span className={data.database.verified ? "is-verified" : "is-unverified"}>
            {data.database.verified ? "连接已验证" : "连接未验证"}</span></header>
          <div className="db-target"><Database size={17} /><div>{data.database.verified ? <>
            <span>{data.database.type.toUpperCase()} · {data.database.database}</span>
            <strong>{data.database.username}@{data.database.host}:{data.database.port}</strong></> : <>
            <span>当前目标</span><strong>尚未绑定并验证数据库</strong></>}</div></div>
          <div className="db-date-fields"><label>开始日期<input type="date" value={begin} onChange={(e) => setBegin(e.target.value)} /></label>
            <label>结束日期（含当天）<input type="date" value={end} onChange={(e) => setEnd(e.target.value)} /></label></div>
          <div className="db-run-actions"><button type="button" onClick={() => requireRisk(() => void start("PREFLIGHT"))} disabled={!usable || submitting}>
            <SearchCheck size={15} />脚本预检</button><button type="button" className="is-danger" onClick={() => requireRisk(() => setConfirmExecute(true))}
              disabled={!usable || submitting}><Play size={14} />执行升级</button></div>
        </div>
      </section>
      <section className="db-job-pane">
        <header><strong>执行状态</strong>{job && <span role="status" className={`db-job-status is-${resultClass}`}>
          {resultClass === "warning" ? <AlertTriangle size={15} /> : job.status === "FAILED" ? <AlertCircle size={15} /> : null}{resultMessage}</span>}</header>
        {!job ? <div className="db-job-empty">暂无执行任务</div> : <div className="db-job-content">
          <div className="db-stage-list">{stages.map((item) => { const state = job.stages.find((value) => value.key === item.key);
            const status = state?.status ?? "WAITING";
            const warningStage = scriptWarning && status === "FAILED" && (item.key === "EXECUTE" || item.key === "SUMMARY");
            const stageMessage = warningStage ? item.key === "EXECUTE"
              ? job.mode === "PREFLIGHT" ? "脚本预检结束" : "脚本执行结束"
              : `${job.failedCount} 条脚本未通过` : state?.message ?? "等待执行";
            return <div className={`db-stage is-${warningStage ? "warning" : status.toLowerCase()}`} key={item.key}>
              <span>{warningStage ? <AlertTriangle size={14} /> : status === "RUNNING" ? <LoaderCircle size={14} className="is-spinning" /> : status === "SUCCEEDED" ? <Check size={14} /> : status === "FAILED" ? <X size={14} /> : null}</span>
              <div><b>{item.label}</b><small>{stageMessage}</small></div></div>; })}</div>
          <div className="db-job-main"><div className="db-progress-summary"><div><span>执行进度</span><strong>{job.currentIndex} / {job.total || job.candidateScripts}</strong></div>
            <div className="db-progress-track"><i style={{ width: `${progress}%` }} /></div>
            <div className={`db-counters${scriptWarning ? " has-errors" : ""}`} aria-label="脚本结果统计"><span>成功 <b>{job.okCount}</b></span><span>跳过 <b>{job.skippedCount}</b></span><span>失败 <b>{job.failedCount}</b></span></div>
            </div>
            <pre>{job.log || "等待运行时输出"}</pre><footer><span>{job.currentScript || job.strategy}</span><div>
              {job.fullLogAvailable && <DownloadButton type="button" onClick={() => downloadArtifact("full", job.id)}><Download size={13} />完整日志</DownloadButton>}
              {job.failureLogAvailable && <DownloadButton type="button" onClick={() => downloadArtifact("failures", job.id)}><Download size={13} />失败清单</DownloadButton>}
            </div></footer></div></div>}
      </section>
    </>}
    {confirmExecute && <div className="operation-dialog-backdrop"><div className="operation-dialog" role="dialog" aria-modal="true" aria-label="确认执行数据库升级">
      <h2>执行数据库升级</h2><p>将对当前已验证数据库执行升级脚本。执行开始后请保持任务运行。</p>
      {executeError && <div className="db-dialog-error" role="alert">{executeError}</div>}<div>
        <button type="button" onClick={() => { setConfirmExecute(false); setExecuteError(null); }} disabled={submitting}>取消</button>
        <button type="button" className="primary" onClick={() => void start("EXECUTE")} disabled={submitting}>{submitting ? "正在启动" : "确认执行"}</button></div></div></div>}
  </div>;
}
