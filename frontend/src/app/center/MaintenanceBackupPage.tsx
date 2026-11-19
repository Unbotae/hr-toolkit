import { useEffect, useId, useRef, useState, type FormEvent } from "react";
import { AlertCircle, Check, Clock, LockKeyhole, RefreshCw, X } from "lucide-react";
import {
  backupFilename, backupExportIdentifier, chooseBackupDestination, downloadBackup, maintenanceBackupApi, sameDamengOptions, type BackupDownload, type BackupArtifactAttempt, type BackupExportResult, type BackupHistory, type BackupIntent, type BackupJob,
  type BackupOperation, type BackupPlan, type BackupSubmission, type BackupTarget, type BackupUpdate,
} from "../../api/maintenanceBackup";
import { maintenanceRequestId, maintenanceWindowApi, maintenanceWindowSession, type MaintenanceWindowSession } from "../../api/maintenanceRelations";
import { AccessDialog } from "../../components/AccessDialog";
import { MaintenanceExportForm } from "./MaintenanceExportForm";
import "./maintenance-backup.css";

type Props = { nodeId: string; csrfToken: string; canSchedule: boolean; canReadHistory: boolean; canDelete?: boolean; canDownload?: boolean; canExport?: boolean };
type TargetLists = Partial<Record<BackupOperation, BackupTarget[]>>;
type DownloadDestination = Awaited<ReturnType<typeof chooseBackupDestination>>;
type Work = { input: BackupSubmission; taskId?: string; job?: BackupJob };
type ScopedResult<T> = { settingsRevision: number; value: T };
type BackupSession = { access: MaintenanceWindowSession; byNode: Map<string, Map<string, Work>>;
  exports: Map<string, ScopedResult<BackupExportResult> & { awaiting: boolean }> };
type DeletableAttempt = BackupArtifactAttempt & { artifactState: "AVAILABLE" | "DELETE_PENDING"; artifactToken: string };
let backupSession: BackupSession | undefined;

const codeOf = (error: unknown) => (error as { code?: string })?.code;
const operationLabel = { "artifact-download": "下载备份文件", "plan-read": "读取备份计划", "plan-update": "保存计划", history: "读取备份历史",
  "artifact-delete": "删除备份文件", "export-start": "开始一次性导出", "export-status": "查询导出结果" };
const busyTarget = "此数据库仍有任务运行或等待节点回执，请稍后重试";
const successLabel = { "plan-read": "计划已读取", "plan-update": "计划已保存", history: "历史已读取", "artifact-delete": "备份文件已删除",
  "export-start": "已受理，等待导出结果", "export-status": "已查询导出结果" };
const exportLabel = { ACCEPTED: "已受理，等待导出结果", EXPORTED: "已导出，可在执行历史中查看",
  FAILED: "导出失败，可在执行历史中查看", UNCONFIRMED: "结果未确认，请稍后按原编号查询" };
const live = (job: BackupJob | undefined) => !job || job.status === "QUEUED" || job.status === "DISPATCHED";

function sessionFor(csrfToken: string): BackupSession {
  const access = maintenanceWindowSession(csrfToken);
  if (backupSession?.access !== access) backupSession = { access, byNode: new Map(), exports: new Map() };
  return backupSession;
}

function sessionError(code: string | undefined, access: MaintenanceWindowSession) {
  switch (code) {
    case "AUTH_REQUIRED":
    case "SESSION_EXPIRED":
      access.proof = null;
      return "登录已失效，请重新登录";
    case "CSRF_REJECTED":
      access.proof = null;
      return "安全校验失败，请刷新页面后重试";
    case "MAINTENANCE_WINDOW_CLOSED":
      access.proof = null;
      return "维护窗口已关闭";
    default:
      return undefined;
  }
}

async function requestWithTimeout<T>(signal: AbortSignal, run: (requestSignal: AbortSignal) => Promise<T>): Promise<T> {
  const request = new AbortController();
  const abort = () => request.abort();
  signal.addEventListener("abort", abort, { once: true });
  const timer = window.setTimeout(abort, 15_000);
  try { return await run(request.signal); }
  finally {
    window.clearTimeout(timer);
    signal.removeEventListener("abort", abort);
  }
}

export function MaintenanceBackupPage(props: Props) {
  const canDelete = !!props.canDelete && props.canReadHistory;
  const canExport = !!props.canExport && props.canReadHistory;
  return <BackupTargets key={JSON.stringify([props.nodeId, props.csrfToken, props.canSchedule, props.canReadHistory, canDelete, props.canDownload, canExport])}
    {...props} canDelete={canDelete} canExport={canExport} />;
}

function BackupTargets({ nodeId, csrfToken, canSchedule, canReadHistory, canDelete = false, canDownload = false, canExport = false }: Props) {
  const [session] = useState(() => sessionFor(csrfToken));
  const { access } = session;
  const [workByTarget] = useState(() => {
    const entries = session.byNode.get(nodeId) ?? new Map<string, Work>();
    session.byNode.set(nodeId, entries);
    return entries;
  });
  const [targets, setTargets] = useState<TargetLists | null>(null);
  const [selected, setSelected] = useState("");
  const [targetIssue, setTargetIssue] = useState("");
  const [blocked, setBlocked] = useState("");
  const [refresh, setRefresh] = useState(0);
  const allowed = (operation: BackupOperation) => operation === "history" ? canReadHistory
    : operation === "artifact-delete" ? canDelete : operation.startsWith("export-") ? canExport : canSchedule;

  useEffect(() => {
    const controller = new AbortController();
    const operations: BackupOperation[] = [];
    if (canSchedule) operations.push("plan-read", "plan-update");
    if (canReadHistory) operations.push("history");
    if (canDelete) operations.push("artifact-delete");
    if (canExport) operations.push("export-start", "export-status");
    if (canDownload && canReadHistory) operations.push("artifact-download");
    void Promise.allSettled(operations.map(operation => requestWithTimeout(controller.signal, signal =>
      maintenanceBackupApi.targets(nodeId, operation, signal)))).then(results => {
      if (controller.signal.aborted) return;
      const next: TargetLists = {};
      const failures: string[] = [];
      for (const [index, result] of results.entries()) {
        const operation = operations[index];
        if (result.status === "fulfilled") next[operation] = result.value;
        else {
          const code = codeOf(result.reason);
          const stop = sessionError(code, access);
          if (stop) { setBlocked(stop); return; }
          if (code !== "ACCESS_DENIED") failures.push(operationLabel[operation]);
        }
      }
      setTargets(next);
      if (failures.length) setTargetIssue(`读取数据库目标失败（${failures.join("、")}）`);
    });
    return () => controller.abort();
  }, [nodeId, access, canSchedule, canReadHistory, canDelete, canDownload, canExport, refresh]);

  const savedTargetIds = Array.from(workByTarget).filter(([, work]) => allowed(work.input.operation)).map(([id]) => id);
  const options = Array.from(new Set([
    ...savedTargetIds,
    ...[...(targets?.["plan-read"] ?? []), ...(targets?.history ?? [])].map(target => target.targetId),
  ]));
  const targetId = options.includes(selected) ? selected : options[0] ?? "";
  const targetFor = (operation: BackupOperation) => targets?.[operation]?.find(target => target.targetId === targetId);
  const savedWork = workByTarget.get(targetId);
  function refreshTargets() {
    setTargets(null);
    setTargetIssue("");
    setRefresh(value => value + 1);
  }

  if (blocked) return <p className="center-error" role="alert">{blocked}</p>;
  return <div className="maintenance-backup">
    <div className="maintenance-backup-controls">
      <label className="center-node-select maintenance-backup-target">数据库目标
        <select value={targetId} disabled={!targets || !options.length} onChange={event => setSelected(event.target.value)}>
          {!options.length && <option value="">{targets ? "暂无可用数据库目标" : "正在读取数据库目标"}</option>}
          {options.map(id => <option key={id} value={id}>{id}</option>)}
        </select>
      </label>
      <button type="button" className="icon-button" title="刷新数据库目标" aria-label="刷新数据库目标"
        disabled={!targets} onClick={refreshTargets}><RefreshCw size={16} aria-hidden="true" /></button>
    </div>
    {targetIssue && <p className="center-error" role="alert">{targetIssue}</p>}
    {!targets && <p className="center-empty" role="status">正在读取数据库目标</p>}
    {targets && <BackupTargetWorkspace key={JSON.stringify([targetId, refresh])}
      nodeId={nodeId} targetId={targetId} access={access} workByTarget={workByTarget}
      readTarget={targetFor("plan-read")} updateTarget={targetFor("plan-update")} historyTarget={targetFor("history")}
      canDelete={canDelete} deleteTarget={targetFor("artifact-delete")}
      canDownload={canDownload && canReadHistory} downloadTarget={targetFor("artifact-download")}
      exportTarget={targetFor("export-start")} exportStatusTarget={targetFor("export-status")}
      allowSaved={!savedWork || allowed(savedWork.input.operation)} refreshTargets={refreshTargets} />}
  </div>;
}

function BackupTargetWorkspace({ nodeId, targetId, access, workByTarget, readTarget, updateTarget, historyTarget, canDelete, deleteTarget,
  canDownload, downloadTarget, exportTarget, exportStatusTarget, allowSaved, refreshTargets }: {
  nodeId: string; targetId: string; access: MaintenanceWindowSession; workByTarget: Map<string, Work>;
  readTarget?: BackupTarget; updateTarget?: BackupTarget; historyTarget?: BackupTarget; canDelete: boolean; deleteTarget?: BackupTarget;
  canDownload: boolean; downloadTarget?: BackupTarget;
  exportTarget?: BackupTarget; exportStatusTarget?: BackupTarget;
  allowSaved: boolean; refreshTargets: () => void;
}) {
  const [work, setWork] = useState<Work | null>(() => allowSaved ? workByTarget.get(targetId) ?? null : null);
  const [planResult, setPlanResult] = useState<ScopedResult<BackupPlan> | null>(null);
  const [historyResult, setHistoryResult] = useState<ScopedResult<BackupHistory> | null>(null);
  const exportKey = JSON.stringify([nodeId, targetId]);
  const exports = sessionFor(access.csrfToken).exports;
  const [exportResult, setExportResult] = useState(() => exports.get(exportKey));
  const currentExport = exportResult?.settingsRevision === exportStatusTarget?.settingsRevision ? exportResult?.value : undefined;
  const awaitingExport = !!currentExport && !!exportResult?.awaiting;
  const [queryAttempt, setQueryAttempt] = useState(currentExport?.attemptId ?? "");
  const [deleteCandidate, setDeleteCandidate] = useState<DeletableAttempt | null>(null);
  const [challenge, setChallenge] = useState<BackupSubmission | BackupDownload | null>(null);
  const [downloadStatus, setDownloadStatus] = useState("");
  const selectedDownload = useRef<DownloadDestination>(undefined);
  const [pending, setPending] = useState<"unlock" | "submit" | "lock" | "download" | null>(null);
  const [actionIssue, setActionIssue] = useState("");
  const [pollIssue, setPollIssue] = useState("");
  const [targetStale, setTargetStale] = useState(false);
  const [blocked, setBlocked] = useState("");
  const [recheck, setRecheck] = useState(0);
  const [lockUnconfirmed, setLockUnconfirmed] = useState(false);
  const action = useRef<AbortController | null>(null);
  const passwordInput = useRef<HTMLInputElement>(null);
  const deleteTrigger = useRef<HTMLButtonElement | null>(null);
  const challengeId = useId();
  const passwordId = useId();
  const taskStatusId = useId();
  const plan = planResult?.settingsRevision === readTarget?.settingsRevision ? planResult?.value : undefined;
  const history = historyResult?.settingsRevision === historyTarget?.settingsRevision ? historyResult?.value : undefined;
  const scopeCompatible = !!readTarget && !!updateTarget && readTarget.settingsRevision === updateTarget.settingsRevision;
  const deleteScopeCompatible = !!history && !!deleteTarget && historyResult?.settingsRevision === deleteTarget.settingsRevision;
  const draft = work && !work.taskId ? work.input : null;
  const checking = !!work?.taskId && !pollIssue && (live(work.job) || recheck > 0);
  const verifiedOutcome = work?.job?.verifiedOutcome;
  const unknown = work?.job?.status === "UNKNOWN" && !verifiedOutcome;
  const busy = !allowSaved || targetStale || !!pending || !!challenge || !!draft || (!!work?.taskId && live(work.job)) || unknown || checking;
  const controlsDisabled = busy || !!deleteCandidate;
  const pollInput = checking && !blocked ? work?.input : undefined;
  const taskId = pollInput ? work?.taskId : undefined;

  useEffect(() => () => action.current?.abort(), []);

  useEffect(() => {
    if (!taskId || !pollInput) return;
    const controller = new AbortController();
    const { signal } = controller;
    let timer: number | undefined;
    function rememberExport(value: BackupExportResult, settingsRevision: number) {
      const previous = exports.get(exportKey);
      const awaiting = value.exportState === "ACCEPTED" || (value.exportState === "UNCONFIRMED"
        && previous?.settingsRevision === settingsRevision && previous.value.attemptId === value.attemptId && previous.awaiting);
      const result = { settingsRevision, value, awaiting };
      exports.set(exportKey, result);
      setExportResult(result);
      setQueryAttempt(value.attemptId);
    }
    async function poll(taskId: string, input: BackupSubmission) {
      try {
        const job = await requestWithTimeout(signal, requestSignal => maintenanceBackupApi.job(nodeId, input.operation, taskId, requestSignal));
        if (signal.aborted) return;
        if (job.verifiedOutcome) {
          if (input.operation === "export-start") rememberExport({ attemptId: taskId, exportState: "ACCEPTED" }, input.settingsRevision);
          else if (input.operation === "artifact-delete") setHistoryResult(null);
          else setPlanResult(null);
        } else if (job.data && "exportState" in job.data) {
          if (input.operation === "export-status" && input.export.attemptId !== job.data.attemptId) {
            setPollIssue("导出回执与执行编号不一致");
            setRecheck(0);
            return;
          }
          rememberExport(job.data, input.settingsRevision);
        } else if (job.data && "plan" in job.data) {
          const saved = job.data.plan;
          if (input.operation === "plan-update" && (saved.revision !== input.update.expectedRevision + 1
              || saved.enabled !== input.update.enabled || saved.zone !== input.update.zone || saved.time !== input.update.time
              || (input.update.retentionCopies !== undefined && saved.retentionCopies !== input.update.retentionCopies)
              || (input.update.dmOptions !== undefined && !sameDamengOptions(saved.dmOptions, input.update.dmOptions)))) {
            setPollIssue("保存回执与提交内容不一致");
            setRecheck(0);
            return;
          }
          setPlanResult({ settingsRevision: input.settingsRevision, value: saved });
        } else if (job.data && "attempts" in job.data) {
          setHistoryResult({ settingsRevision: input.settingsRevision, value: job.data });
        } else if (input.operation === "artifact-delete" && job.data && "removed" in job.data) {
          const { attemptId, artifactToken } = input.artifact;
          if (job.data.attemptId !== attemptId) {
            setPollIssue("删除回执与执行编号不一致");
            setRecheck(0);
            return;
          }
          setHistoryResult(current => current?.settingsRevision !== input.settingsRevision ? current : {
            ...current, value: { ...current.value, attempts: current.value.attempts.map(attempt =>
              attempt.attemptId === attemptId && attempt.state === "ARTIFACT_UNVERIFIED" && attempt.artifactToken === artifactToken
                ? { ...attempt, artifactState: "REMOVED", artifactToken: undefined } : attempt) },
          });
        } else if (input.operation === "artifact-delete" && job.reason === "ARTIFACT_UNAVAILABLE") {
          setHistoryResult(null);
        } else if ((job.reason === "SCOPE_MISMATCH" || job.reason === "REVISION_CONFLICT")
            && (input.operation === "plan-read" || input.operation === "plan-update")) {
          setPlanResult(null);
        }
        if (job.reason === "SCOPE_MISMATCH") setTargetStale(true);
        const next = { input, taskId, job };
        if (live(job) || (job.status === "UNKNOWN" && !job.verifiedOutcome)) workByTarget.set(targetId, next);
        else workByTarget.delete(targetId);
        setWork(next);
        if (live(job)) timer = window.setTimeout(() => void poll(taskId, input), 1500);
        else setRecheck(0);
      } catch (error) {
        if (signal.aborted) return;
        const code = codeOf(error);
        setBlocked(sessionError(code, access) ?? "");
        setRecheck(0);
        setPollIssue(code === "TASK_NOT_FOUND" ? "该任务已不可查看" : "任务状态读取失败");
      }
    }
    void poll(taskId, pollInput);
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [nodeId, pollInput, recheck, access, targetId, taskId, workByTarget, exportKey, exports]);

  async function submit(input: BackupSubmission | BackupDownload, password?: string) {
    if (action.current || blocked) return;
    const controller = new AbortController();
    const { signal } = controller;
    action.current = controller;
    setActionIssue("");
    const replaying = input === draft;
    let unlocking = password !== undefined;
    setPending(unlocking ? "unlock" : "submit");
    try {
      if (password !== undefined) {
        const proof = await requestWithTimeout(signal, requestSignal => maintenanceWindowApi.unlock(access.windowId, password, access.csrfToken, requestSignal));
        if (signal.aborted) return;
        access.proof = proof;
      }
      if (!access.proof) return;
      const proof = access.proof;
      unlocking = false;
      setChallenge(null);
      setPending("submit");
      if (input.operation === "artifact-download") {
        setPending("download");
        setDownloadStatus("正在准备下载");
        const deadline = window.setTimeout(() => {
          controller.abort();
          setDownloadStatus("");
          setActionIssue("下载超时，请重新发起");
        }, 100_000);
        try {
          await downloadBackup(nodeId, input, access.csrfToken, proof, signal,
            bytes => { if (!signal.aborted) setDownloadStatus(`正在接收 ${formatSize(bytes)} / ${formatSize(input.artifact.sizeBytes)}`); },
            selectedDownload.current);
          if (!signal.aborted) setDownloadStatus(selectedDownload.current ? "备份文件已保存" : "已交给浏览器保存");
        } finally { window.clearTimeout(deadline); }
        return;
      }
      if (input.operation === "plan-read") setPlanResult(null);
      const draft = { input };
      workByTarget.set(targetId, draft);
      setWork(draft);
      const taskId = await requestWithTimeout(signal, requestSignal => maintenanceBackupApi.submit(nodeId, input, access.csrfToken, proof, requestSignal));
      if (signal.aborted) return;
      if (input.operation === "history") setHistoryResult(null);
      const next = { input, taskId };
      workByTarget.set(targetId, next);
      setPollIssue("");
      setWork(next);
    } catch (error) {
      if (signal.aborted) return;
      const code = codeOf(error);
      const stop = sessionError(code, access);
      if (stop) { setChallenge(null); setBlocked(stop); }
      else if (unlocking) setActionIssue(code === "UNLOCK_DENIED" ? "二级密码校验失败，或解锁权限已变更"
        : code === "UNLOCK_CAPACITY_REACHED" ? "当前解锁窗口数量已达上限" : "解锁请求失败，请重试");
      else if (code === "UNLOCK_DENIED") {
        access.proof = null;
        setActionIssue("解锁已失效，请重新输入二级密码");
        setChallenge(input);
      } else if (input.operation === "artifact-download") {
        setDownloadStatus("");
        setActionIssue(code === "TARGET_BUSY" ? busyTarget
          : error instanceof Error && code ? error.message : "下载未完成，请重新发起");
      } else if (replaying && (code === "ACCESS_DENIED" || code === "TARGET_UNAVAILABLE")) {
        if (input.operation === "history") setHistoryResult(null);
        setActionIssue(code === "ACCESS_DENIED" ? "提交结果未确认，授权恢复后请继续确认" : "提交结果未确认，数据库目标恢复后请继续确认");
      } else if (code === "ACCESS_DENIED" || code === "TARGET_UNAVAILABLE" || code === "TARGET_BUSY"
          || code === "IDEMPOTENCY_CONFLICT" || code === "INVALID_MAINTENANCE_REQUEST") {
        workByTarget.delete(targetId);
        setWork(null);
        if (code === "ACCESS_DENIED" || code === "TARGET_UNAVAILABLE" || code === "IDEMPOTENCY_CONFLICT") {
          if (input.operation === "artifact-delete" || input.operation === "history") setHistoryResult(null);
          else setPlanResult(null);
        }
        if (code === "TARGET_UNAVAILABLE") setTargetStale(true);
        setActionIssue(code === "ACCESS_DENIED" ? "当前操作未获授权"
          : code === "TARGET_UNAVAILABLE" ? "数据库目标已变更，请刷新数据库目标"
          : code === "TARGET_BUSY" ? busyTarget
          : code === "IDEMPOTENCY_CONFLICT" ? "请求标识已用于其他任务，请重新读取当前状态" : "请求参数无效");
      } else setActionIssue("提交结果未确认，请使用原请求确认");
    } finally {
      if (action.current === controller) { action.current = null; setPending(null); }
    }
  }

  async function startDownload(attempt: DeletableAttempt) {
    if (controlsDisabled || action.current || !downloadTarget || !history
        || historyResult?.settingsRevision !== downloadTarget.settingsRevision) return;
    const { attemptId, artifactToken, sizeBytes, databaseType, artifactFormat } = attempt;
    const input: BackupDownload = { ...downloadTarget, operation: "artifact-download",
      requestKey: maintenanceRequestId(), windowId: access.windowId, artifact: { attemptId, artifactToken, sizeBytes, ...(databaseType ? { databaseType } : {}),
        ...(artifactFormat ? { artifactFormat } : {}) } };
    setActionIssue("");
    setDownloadStatus("");
    const selection = new AbortController();
    action.current = selection;
    setPending("download");
    try {
      const destination = await chooseBackupDestination(sizeBytes, backupFilename(attemptId, databaseType, artifactFormat));
      if (selection.signal.aborted) return;
      action.current = null;
      setPending(null);
      selectedDownload.current = destination;
      if (access.proof) void submit(input);
      else setChallenge(input);
    } catch (error) {
      if (!selection.signal.aborted && error instanceof Error && error.name !== "AbortError") setActionIssue(error.message);
    } finally {
      if (action.current === selection && !selection.signal.aborted) {
        action.current = null;
        setPending(null);
      }
    }
  }

  function start(intent?: BackupIntent) {
    if (action.current || blocked || challenge) return;
    let input = draft;
    if (intent) {
      if (busy || (deleteCandidate && intent.operation !== "artifact-delete")) return;
      const target = intent.operation === "history" ? historyTarget : intent.operation === "plan-read" ? readTarget
        : intent.operation === "artifact-delete" ? deleteTarget : intent.operation === "export-start" ? exportTarget
        : intent.operation === "export-status" ? exportStatusTarget : updateTarget;
      if (!target || (intent.operation === "plan-update" && (!scopeCompatible || plan?.revision !== intent.update.expectedRevision))) return;
      if (intent.operation === "artifact-delete" && (!deleteScopeCompatible || !deleteCandidate
          || intent.artifact.attemptId !== deleteCandidate.attemptId || intent.artifact.artifactToken !== deleteCandidate.artifactToken)) return;
      input = { ...target, requestKey: maintenanceRequestId(), windowId: access.windowId, ...intent };
    }
    if (!input) return;
    setActionIssue("");
    if (access.proof) void submit(input);
    else setChallenge(input);
  }

  function confirmDelete() {
    if (!deleteCandidate) return;
    const { attemptId, artifactToken, artifactFormat } = deleteCandidate;
    start({ operation: "artifact-delete", artifact: { attemptId, artifactToken, ...(artifactFormat ? { artifactFormat } : {}) } });
    setDeleteCandidate(null);
  }

  function cancelDelete() {
    setDeleteCandidate(null);
    deleteTrigger.current?.focus();
  }

  async function lock() {
    if (action.current) return;
    const controller = new AbortController();
    action.current = controller;
    access.proof = null;
    setPending("lock");
    setActionIssue("");
    try {
      await requestWithTimeout(controller.signal, signal => maintenanceWindowApi.lock(access.windowId, access.csrfToken, signal));
      if (!controller.signal.aborted) setLockUnconfirmed(false);
    } catch (error) {
      if (!controller.signal.aborted) {
        setBlocked(sessionError(codeOf(error), access) ?? "");
        setLockUnconfirmed(true);
        setActionIssue("本页已锁定，服务端锁定结果未确认");
      }
    } finally {
      if (!controller.signal.aborted) { action.current = null; setPending(null); }
    }
  }

  function unlock(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const field = passwordInput.current;
    if (!field?.value || !challenge) return;
    const password = field.value;
    field.value = "";
    void submit(challenge, password);
  }

  function cancelChallenge() {
    if (action.current) return;
    setChallenge(null);
    setActionIssue("");
  }

  if (blocked) return <p className="center-error" role="alert">{blocked}</p>;
  const rejectedZone = work?.job?.reason === "INVALID_ZONE" && work.input.operation === "plan-update" ? work.input.update.zone : undefined;
  const staleResult = work?.job?.status === "SUCCEEDED"
    && (work.input.operation === "history" ? !history : (work.input.operation === "plan-read" || work.input.operation === "plan-update") && !plan);
  const hasExportNotice = !!currentExport && (work?.input.operation === "export-start" || work?.input.operation === "export-status")
    && (work?.job?.status === "SUCCEEDED" || !!verifiedOutcome);
  const taskMessage = !allowSaved ? "当前数据库目标有未确认的任务"
    : work?.job?.reason === "REVISION_CONFLICT" ? "计划版本已变更，请重新读取备份计划"
    : work?.job?.reason === "SCOPE_MISMATCH" ? "数据库范围不一致，任务未执行"
    : rejectedZone ? "备份执行器无法使用所选时区，请更换时区后重试"
    : staleResult ? work.input.operation === "history" ? "数据库目标已变更，请重新读取备份历史" : "数据库目标已变更，请重新读取备份计划"
    : hasExportNotice ? null
    : work?.job?.status === "SUCCEEDED" ? successLabel[work.input.operation]
    : verifiedOutcome ? work?.input.operation === "artifact-delete"
      ? "已核实文件已删除，请重新读取备份历史" : "已核实计划已保存，请重新读取备份计划"
    : unknown ? work.input.operation === "export-start" ? "导出受理结果未确认，请按原任务核查" : work.input.operation === "artifact-delete" ? "删除结果未确认" : work.input.operation === "plan-update" ? "保存结果未确认" : "读取结果未确认"
    : work?.job?.reason === "ARTIFACT_UNAVAILABLE" ? "备份文件已变更或不可用，请重新读取备份历史"
    : work?.job?.reason === "ARTIFACT_BUSY" ? "备份文件正在使用，请稍后重试"
    : work?.job?.status === "FAILED_SAFE" ? "任务执行失败"
    : work?.job?.status === "EXPIRED_BEFORE_DISPATCH" ? "派发前已过期"
    : work?.job?.status === "QUEUED" ? "等待派发"
    : work?.job?.status === "DISPATCHED" ? "已派发"
    : work?.taskId ? "正在查询任务状态" : pending === "submit" ? "正在提交任务" : draft ? "提交结果未确认" : null;
  const TaskIcon = (work?.job?.status === "SUCCEEDED" && !staleResult) || verifiedOutcome === "SUCCEEDED" ? Check
    : work?.job && !live(work.job) ? AlertCircle : Clock;

  return <>
    <div className="maintenance-backup-task">
      {taskMessage && <span id={taskStatusId} className="maintenance-backup-state" role="status"><TaskIcon size={16} aria-hidden="true" />{taskMessage}</span>}
      {unknown && work?.taskId && <span className="maintenance-backup-task-reference">
        核对任务 <code>{work.taskId}</code>
      </span>}
      {draft && !challenge && <button className="center-button" type="button" disabled={!!pending} onClick={() => start()}>确认提交结果</button>}
      {(pollIssue || unknown) && <button type="button" className="center-button" disabled={checking || !!pending}
        onClick={() => { setPollIssue(""); setRecheck(value => value + 1); }}>重新查询任务</button>}
      {targetStale && <button type="button" className="center-button" onClick={refreshTargets}>重新读取目标</button>}
      {(access.proof || pending === "lock" || lockUnconfirmed) && <button type="button" className="center-button maintenance-backup-lock"
        disabled={!!pending || !!challenge || !!deleteCandidate} onClick={() => void lock()}>
        <LockKeyhole size={15} aria-hidden="true" />{pending === "lock" ? "正在锁定" : lockUnconfirmed ? "重试锁定" : "锁定当前窗口"}
      </button>}
    </div>
    {!challenge && actionIssue && <p className="center-error" role="alert">{actionIssue}</p>}
    {pollIssue && <p className="center-error" role="alert">{pollIssue}</p>}
    {readTarget && <section className="maintenance-backup-section" aria-label="备份计划">
      <div className="maintenance-backup-heading"><h2>备份计划</h2>
        <button type="button" className="center-button" disabled={controlsDisabled} onClick={() => start({ operation: "plan-read" })}>读取备份计划</button>
      </div>
      {plan && <PlanForm key={plan.revision} plan={plan} editable={scopeCompatible && plan.revision < Number.MAX_SAFE_INTEGER} busy={controlsDisabled}
        rejectedZone={rejectedZone} taskStatusId={taskStatusId} save={update => start({ operation: "plan-update", update })} />}
    </section>}
    {exportTarget && exportStatusTarget && exportTarget.settingsRevision === exportStatusTarget.settingsRevision &&
      <section className="maintenance-backup-section" aria-label="一次性导出">
        <details className="maintenance-backup-advanced">
          <summary>一次性导出高级选项</summary>
          <MaintenanceExportForm busy={controlsDisabled}
            awaitingResult={awaitingExport}
            submit={options => start({ operation: "export-start", options })} />
        </details>
        {currentExport?.attemptId === queryAttempt &&
          <p className="maintenance-backup-meta" role="status">{exportLabel[currentExport.exportState]}</p>}
        <div className="maintenance-backup-heading maintenance-export-query">
          <label className="center-node-select">导出执行编号
            <input value={queryAttempt} maxLength={36} readOnly={awaitingExport} onChange={event => setQueryAttempt(event.target.value.trim())} />
          </label>
          <button type="button" className="center-button" disabled={controlsDisabled || !backupExportIdentifier.test(queryAttempt)}
            onClick={() => start({ operation: "export-status", export: { attemptId: queryAttempt } })}>查询导出结果</button>
        </div>
      </section>}
    {historyTarget && <section className="maintenance-backup-section" aria-label="执行历史">
      <div className="maintenance-backup-heading"><h2>执行历史</h2>
        <button type="button" className="center-button" disabled={controlsDisabled} onClick={() => start({ operation: "history" })}>读取备份历史</button>
      </div>
      {history && canDelete && !deleteScopeCompatible && history.attempts.some(attempt => attempt.artifactToken) &&
        <p className="maintenance-backup-meta">当前目标无法删除文件。请刷新数据库目标后重新读取历史。</p>}
      {downloadStatus && <div className="maintenance-backup-heading">
        <span role="status">{downloadStatus}</span>
        {pending === "download" && <button type="button" className="center-button"
          onClick={() => { action.current?.abort(); setDownloadStatus("已取消下载"); }}>取消下载</button>}
      </div>}
      {history && <HistoryTable history={history} showDownload={canDownload}
        downloadBlocked={controlsDisabled || historyResult?.settingsRevision !== downloadTarget?.settingsRevision || !downloadTarget}
        onDownload={attempt => void startDownload(attempt)} showDelete={canDelete} deleteBlocked={busy || !deleteScopeCompatible}
        onDelete={(attempt, trigger) => {
          if (deleteCandidate) return;
          deleteTrigger.current = trigger;
          setDeleteCandidate(attempt);
        }} />}
    </section>}
    {deleteCandidate && <DeleteArtifactDialog targetId={targetId} attempt={deleteCandidate}
      onCancel={cancelDelete} onConfirm={confirmDelete} />}
    <AccessDialog open={!!challenge} labelledBy={challengeId} initialFocus={passwordInput} onClose={cancelChallenge}>
      <div className="unlock-dialog__header">
        <span className="unlock-dialog__icon"><LockKeyhole size={20} aria-hidden="true" /></span>
        <div><h2 id={challengeId}>二级密码解锁</h2>
          {challenge && <span>{operationLabel[challenge.operation]} · {challenge.targetId}</span>}
        </div>
        <button type="button" className="icon-button" aria-label="关闭解锁" disabled={!!pending} onClick={cancelChallenge}><X size={18} aria-hidden="true" /></button>
      </div>
      <form onSubmit={unlock}>
        <label htmlFor={passwordId}>二级密码</label>
        <input id={passwordId} ref={passwordInput} type="password" required autoComplete="off" disabled={!!pending}
          aria-describedby={actionIssue ? passwordId + "-error" : undefined} />
        {actionIssue && <p className="unlock-dialog__error" id={passwordId + "-error"} role="alert">{actionIssue}</p>}
        <div className="center-form-actions">
          <button type="button" className="center-button" disabled={!!pending} onClick={cancelChallenge}>取消</button>
          <button type="submit" className={`center-button ${challenge?.operation === "artifact-delete" ? "center-button--danger" : "center-button--primary"}`} disabled={!!pending}>
            {pending === "unlock" ? "解锁中" : draft ? "解锁并确认" : challenge?.operation === "artifact-delete" ? "解锁并删除"
              : challenge?.operation === "artifact-download" ? "解锁并下载"
              : challenge?.operation === "export-start" ? "解锁并导出"
              : challenge?.operation === "plan-update" ? "解锁并保存" : "解锁并读取"}
          </button>
        </div>
      </form>
    </AccessDialog>
  </>;
}

const commonZones = [
  ["UTC", "协调世界时"],
  ["Asia/Shanghai", "中国标准时间"],
  ["Asia/Hong_Kong", "香港时间"],
  ["Asia/Singapore", "新加坡时间"],
  ["Asia/Tokyo", "日本标准时间"],
];

function PlanForm({ plan, editable, busy, rejectedZone, taskStatusId, save }: {
  plan: BackupPlan; editable: boolean; busy: boolean; rejectedZone?: string; taskStatusId: string; save: (update: BackupUpdate) => void;
}) {
  const [enabled, setEnabled] = useState(plan.enabled);
  const [zone, setZone] = useState(plan.zone);
  const [time, setTime] = useState(plan.time);
  const savedRetention = plan.retentionCopies ?? 0;
  const [retentionCopies, setRetentionCopies] = useState(savedRetention);
  const retentionChanged = retentionCopies !== savedRetention;
  const [dmOptions, setDmOptions] = useState(plan.dmOptions);
  const advancedChanged = !sameDamengOptions(dmOptions, plan.dmOptions);
  const versions = Array.from({ length: 17 }, (_, index) => index + 9);
  if (plan.dmOptions?.fileVersion && !versions.includes(plan.dmOptions.fileVersion)) versions.push(plan.dmOptions.fileVersion);
  const changed = enabled !== plan.enabled || zone !== plan.zone || time !== plan.time || retentionChanged || advancedChanged;
  const valid = zone !== rejectedZone && /^(?:[01]\d|2[0-3]):[0-5]\d$/.test(time);
  return <form onSubmit={event => {
    event.preventDefault();
    if (editable && !busy && changed && valid) save({ expectedRevision: plan.revision, enabled, zone, time,
      ...(retentionChanged ? { retentionCopies } : {}), ...(advancedChanged ? { dmOptions } : {}) });
  }}>
    <fieldset className="maintenance-backup-plan" disabled={busy || !editable} aria-label="备份计划设置">
      <label className="maintenance-backup-toggle"><input type="checkbox" checked={enabled} onChange={event => setEnabled(event.target.checked)} />启用自动备份</label>
      <label className="center-node-select">时区<select value={zone} aria-invalid={zone === rejectedZone || undefined}
        aria-describedby={zone === rejectedZone ? taskStatusId : undefined} onChange={event => setZone(event.target.value)}>
        {!commonZones.some(([id]) => id === plan.zone) && <option value={plan.zone}>{plan.zone}</option>}
        {commonZones.map(([id, label]) => <option key={id} value={id}>{label}（{id}）</option>)}
      </select></label>
      <label className="center-node-select">每日执行时间<input type="time" required value={time} onChange={event => setTime(event.target.value)} /></label>
      <label className="center-node-select">备份保留份数<select value={retentionCopies}
        onChange={event => setRetentionCopies(Number(event.target.value))}>
        <option value={0}>不自动清理</option>
        {Array.from({ length: 365 }, (_, index) => index + 1).map(copies => <option value={copies} key={copies}>{copies} 份</option>)}
      </select></label>
      {editable && <button type="submit" className="center-button center-button--primary" disabled={!changed || !valid}>保存计划</button>}
      {dmOptions && <details className="maintenance-backup-advanced">
        <summary>高级选项</summary>
        <div className="maintenance-backup-plan">
          <label className="center-node-select">DMP 兼容版本<select value={dmOptions.fileVersion ?? ""}
            onChange={event => setDmOptions({ ...dmOptions, fileVersion: Number(event.target.value) || undefined })}>
            <option value="">原生默认</option>
            {versions.map(version => <option key={version} value={version}>{version}</option>)}
          </select></label>
          <label className="maintenance-backup-toggle"><input type="checkbox" checked={dmOptions.compress}
            onChange={event => setDmOptions({ ...dmOptions, compress: event.target.checked,
              compressionLevel: event.target.checked ? dmOptions.compressionLevel : undefined })} />压缩</label>
          {dmOptions.compress && <label className="center-node-select">压缩级别<select value={dmOptions.compressionLevel ?? ""}
            onChange={event => setDmOptions({ ...dmOptions, compressionLevel: event.target.value === "" ? undefined : Number(event.target.value) })}>
            <option value="">原生默认</option>
            {Array.from({ length: 10 }, (_, level) => <option key={level} value={level}>{level}</option>)}
          </select></label>}
          <label className="maintenance-backup-toggle"><input type="checkbox" checked={dmOptions.lowLoad}
            onChange={event => setDmOptions({ ...dmOptions, lowLoad: event.target.checked })} />低负载</label>
        </div>
      </details>}
    </fieldset>
    <p className="maintenance-backup-meta">当前版本 {plan.revision}{!editable && " · 当前数据库目标无法修改计划"}</p>
  </form>;
}

const attemptReasons = {
  DEXP_EXIT_ZERO: "导出进程正常退出",
  SCHEDULE_CLAIM_UNCONFIRMED: "计划触发未确认",
  DEXP_SETUP_FAILED: "导出准备失败",
  DEXP_START_FAILED: "导出进程启动失败",
  DEXP_TIMEOUT: "导出超时",
  DEXP_INTERRUPTED: "导出中断",
  DEXP_STDIN_CLOSE_FAILED: "导出进程输入关闭失败",
  DEXP_EXIT_NONZERO: "导出进程异常退出",
  ARTIFACT_MISSING_OR_EMPTY: "导出文件缺失或为空",
};
const timestamp = new Intl.DateTimeFormat("zh-CN", {
  year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit", timeZone: "UTC", hour12: false,
});

function formatSize(bytes: number) {
  const units = ["B", "KiB", "MiB", "GiB", "TiB", "PiB"];
  const index = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1);
  return `${(bytes / 1024 ** index).toLocaleString("zh-CN", { maximumFractionDigits: 1 })} ${units[index]}`;
}

function DeleteArtifactDialog({ targetId, attempt, onCancel, onConfirm }: {
  targetId: string; attempt: DeletableAttempt; onCancel: () => void; onConfirm: () => void;
}) {
  const titleId = useId();
  const cancel = useRef<HTMLButtonElement>(null);
  return <AccessDialog open labelledBy={titleId} initialFocus={cancel} onClose={onCancel} className="center-revoke-dialog maintenance-backup-delete-dialog">
    <h2 id={titleId}>删除备份文件</h2>
    <dl>
      <dt>数据库目标</dt><dd>{targetId}</dd>
      <dt>执行编号</dt><dd>{attempt.attemptId}</dd>
      <dt>结束时间（UTC）</dt><dd><time dateTime={attempt.finishedAt}>{timestamp.format(new Date(attempt.finishedAt))}</time></dd>
      <dt>文件大小</dt><dd>{formatSize(attempt.sizeBytes)}</dd>
    </dl>
    <p>删除后无法恢复，执行记录会保留。</p>
    <div className="center-form-actions">
      <button ref={cancel} type="button" className="center-button" onClick={onCancel}>取消</button>
      <button type="button" className="center-button center-button--danger" onClick={onConfirm}>确认删除</button>
    </div>
  </AccessDialog>;
}

function HistoryTable({ history, showDelete, deleteBlocked, onDelete, showDownload, downloadBlocked, onDownload }: {
  history: BackupHistory; showDelete: boolean; deleteBlocked: boolean;
  onDelete: (attempt: DeletableAttempt, trigger: HTMLButtonElement) => void;
  showDownload: boolean; downloadBlocked: boolean; onDownload: (attempt: DeletableAttempt) => void;
}) {
  if (!history.attempts.length) return <p className="center-empty" role="status">暂无备份执行记录</p>;
  return <div className={`center-table-wrap maintenance-backup-history${showDelete || showDownload ? " maintenance-backup-history--with-actions" : ""}`}
    tabIndex={0} role="region" aria-label="备份执行记录">
    <table aria-label="最近备份执行记录">
      <thead><tr><th scope="col">状态</th><th scope="col">原因</th><th scope="col">开始时间（UTC）</th>
        <th scope="col">结束时间（UTC）</th><th scope="col">文件大小</th><th scope="col">执行编号</th>
        {(showDelete || showDownload) && <th className="maintenance-backup-history-action" scope="col">操作</th>}</tr></thead>
      <tbody>{history.attempts.map(attempt => <tr key={attempt.attemptId}>
        <td><span className={`maintenance-backup-state${attempt.state === "FAILED" ? " maintenance-backup-state--failed" : ""}`}>
          {attempt.artifactState === "REMOVED" ? <Check size={15} aria-hidden="true" /> : <AlertCircle size={15} aria-hidden="true" />}
          {attempt.state === "FAILED" ? "备份失败" : attempt.artifactState === "REMOVED" ? "文件已移除"
            : attempt.artifactState === "DELETE_PENDING" ? "移除待完成" : "文件待验证"}
        </span></td>
        <td>{attemptReasons[attempt.reason.replace(/^MYSQLDUMP_/, "DEXP_") as keyof typeof attemptReasons]}</td>
        <td><time dateTime={attempt.startedAt}>{timestamp.format(new Date(attempt.startedAt))}</time></td>
        <td><time dateTime={attempt.finishedAt}>{timestamp.format(new Date(attempt.finishedAt))}</time></td>
        <td>{attempt.sizeBytes === undefined ? "—" : formatSize(attempt.sizeBytes)}</td>
        <td><span className="maintenance-backup-attempt-id" title={attempt.attemptId}>{attempt.attemptId}</span></td>
        {(showDelete || showDownload) && <td><div className="maintenance-backup-row-actions">
          {showDownload && attempt.artifactState && <button type="button" className="center-button"
            aria-label={`下载备份文件 ${attempt.attemptId}`}
            disabled={downloadBlocked || attempt.artifactState !== "AVAILABLE"}
            onClick={() => { if (attempt.artifactState === "AVAILABLE") onDownload(attempt); }}>下载</button>}
          {showDelete && attempt.artifactState && <button type="button" className="center-button center-button--danger"
          aria-label={`${attempt.artifactState === "DELETE_PENDING" ? "继续删除备份文件" : "删除备份文件"} ${attempt.attemptId}`}
          disabled={deleteBlocked || attempt.artifactState === "REMOVED"}
          onClick={event => {
            if (attempt.artifactState === "AVAILABLE" || attempt.artifactState === "DELETE_PENDING") onDelete(attempt, event.currentTarget);
          }}>
          {attempt.artifactState === "DELETE_PENDING" ? "继续删除" : "删除"}
        </button>}{!attempt.artifactState && "—"}</div></td>}
      </tr>)}</tbody>
    </table>
  </div>;
}
