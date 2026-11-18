import { bufferedDownloadLimit, chooseBackupDestination, saveMaintenanceAttachment } from "../../api/maintenanceAttachment";
import { useCallback, useEffect, useId, useRef, useState, type FormEvent } from "react";
import { request } from "../../api/client";
import { maintenanceRequestId, maintenanceWindowApi, maintenanceWindowSession } from "../../api/maintenanceRelations";
import { AccessDialog } from "../../components/AccessDialog";
import "./maintenance-relations.css";

type Target = { targetId: string; settingsRevision: number };
const packageLabels = { frontend: "前端包", war: "WAR 包", interface: "接口包" } as const;
export type PublicationKind = keyof typeof packageLabels;
type UpgradeOptions = { begin: string; end: string; dryRun: boolean };
type SourceVersion = { sha256: string; name: string; sizeBytes: number; uploadedAt: string | null };
type Receipt = Target & { name: string; digest: string; sizeBytes: number; requestKey: string;
  upgrade?: UpgradeOptions; clearRedis: boolean; shared?: true };
const jobLabels = {
  QUEUED: "等待节点领取",
  DISPATCHED: "节点正在处理",
  SUCCEEDED: "前端包已发布",
  FAILED_SAFE: "前端包未替换",
  UNKNOWN: "发布结果未知，请核查目标目录",
  EXPIRED_BEFORE_DISPATCH: "任务已过期，未下发到节点",
} as const;
type JobStatus = keyof typeof jobLabels;
type PreviousPackage = { retained: boolean; sizeBytes?: number };
type HistoryJob = { taskId: string; status: JobStatus; reviewed?: true; verifiedOutcome?: "SUCCEEDED" | "FAILED_SAFE" };
type HistoryEntry = HistoryJob & { targetId: string; createdAt: string; sha256?: string; publicationTaskId?: string;
  upgrade?: UpgradeOptions; clearRedis?: true; previousPackage?: PreviousPackage; previousDeletion?: HistoryJob };
const identifier = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
const sha256 = /^[a-f0-9]{64}$/;

function jobLabel(status: JobStatus, kind: PublicationKind, upgrade?: UpgradeOptions) {
  if (!upgrade) {
    if (kind === "frontend") return jobLabels[status];
    if (status === "SUCCEEDED") return `${packageLabels[kind]}已发布，服务已就绪`;
    if (status === "FAILED_SAFE") return `${packageLabels[kind]}未替换`;
    if (status === "UNKNOWN") return kind === "war" ? "WAR 发布结果未确认" : "发布结果未知，请在执行节点核查服务和启动日志";
    return jobLabels[status];
  }
  if (status === "SUCCEEDED") return upgrade.dryRun ? "试跑完成" : "数据库升级完成";
  if (status === "FAILED_SAFE") return "任务未执行数据库修改";
  if (status === "UNKNOWN") return "升级结果未知，请在执行节点核查日志";
  return jobLabels[status];
}

function WarPublicationReviewHint() {
  return <p>请在执行节点核对目标服务状态，查看 Tomcat 的 <code>catalina.out</code> 和 <code>localhost.*.log</code>，
    核查完成后再决定是否重试。</p>;
}

type PackagePageProps = { nodeId: string; csrfToken: string; databaseUpgrade?: boolean; canClearRedis?: boolean };

export function MaintenancePackagePage({ packageKinds = ["frontend"], ...props }:
  PackagePageProps & { packageKinds?: readonly PublicationKind[] }) {
  const [selection, setSelection] = useState<PublicationKind>();
  const kind = selection && packageKinds.includes(selection) ? selection : packageKinds[0];
  if (props.databaseUpgrade) return <PackagePublication {...props} kind="frontend" />;
  if (!kind) return null;
  return <>
    {packageKinds.length > 1 && <div className="maintenance-relations-controls" role="group" aria-label="包类型">
      {packageKinds.map(candidate => <button type="button" key={candidate} aria-pressed={kind === candidate}
        className={kind === candidate ? "center-button center-button--primary" : "center-button"}
        onClick={() => setSelection(candidate)}>{packageLabels[candidate]}</button>)}
    </div>}
    <PackagePublication key={kind} {...props} kind={kind} />
  </>;
}

function PackagePublication({ nodeId, csrfToken, databaseUpgrade = false, canClearRedis = false, kind }:
  PackagePageProps & { kind: PublicationKind }) {
  const nodePath = `api/maintenance/nodes/${encodeURIComponent(nodeId)}`;
  const base = `${nodePath}/${databaseUpgrade ? "database-upgrade" : kind}-source`;
  const operationPath = `${nodePath}/${databaseUpgrade ? "database-upgrade" : `${kind}-publish`}`;
  const targetsPath = !databaseUpgrade && kind === "frontend" ? `${base}-targets` : `${operationPath}-targets`;
  const jobs = `${operationPath}-jobs`;
  const packageLabel = databaseUpgrade ? "升级包" : packageLabels[kind];
  const targetLabel = databaseUpgrade ? "数据库升级目标" : kind === "frontend" ? "前端目标" : `${packageLabel}发布目标`;
  const [begin, setBegin] = useState("");
  const [end, setEnd] = useState("");
  const [dryRun, setDryRun] = useState(true);
  const [clearRedis, setClearRedis] = useState(false);
  const redisOption = kind === "war" && !databaseUpgrade && canClearRedis;
  const validRange = !databaseUpgrade || (/^\d{4}-\d{2}-\d{2}$/.test(begin)
    && /^\d{4}-\d{2}-\d{2}$/.test(end) && begin <= end);
  const [targets, setTargets] = useState<Target[]>();
  const [selected, setSelected] = useState("");
  const [retry, setRetry] = useState(0);
  const [targetError, setTargetError] = useState(false);
  const [file, setFile] = useState<File>();
  const [versions, setVersions] = useState<SourceVersion[]>();
  const [version, setVersion] = useState("");
  const [versionsError, setVersionsError] = useState(false);
  const [versionsRevision, setVersionsRevision] = useState(0);
  const [phase, setPhase] = useState<"unlock" | "upload" | "publish">();
  const [progress, setProgress] = useState(0);
  const [error, setError] = useState("");
  const [receipt, setReceipt] = useState<Receipt>();
  const [jobId, setJobId] = useState("");
  const [jobStatus, setJobStatus] = useState<JobStatus>();
  const [pollError, setPollError] = useState(false);
  const [submitError, setSubmitError] = useState("");
  const [mustReloadTargets, setMustReloadTargets] = useState(false);
  const [unlockRequired, setUnlockRequired] = useState(false);
  const input = useRef<HTMLInputElement>(null);
  const pending = useRef<AbortController | null>(null);
  const target = targets?.find(candidate => candidate.targetId === selected) ?? targets?.[0];
  const chosenVersion = versions?.find(candidate => candidate.sha256 === version) ?? versions?.[0];
  const access = maintenanceWindowSession(csrfToken);
  const jobActive = !!jobId && (!jobStatus || jobStatus === "QUEUED" || jobStatus === "DISPATCHED");
  const formLocked = !!phase || jobActive || (!!receipt && !!submitError);
  const action = receipt?.upgrade ? receipt.upgrade.dryRun ? "开始试跑" : "确认升级" : "确认发布";
  const statusLabel = jobStatus ? jobLabel(jobStatus, kind, receipt?.upgrade) : "正在查询任务状态";

  useEffect(() => () => pending.current?.abort(), []);
  useEffect(() => {
    const controller = new AbortController();
    void request<{ targets: Target[] }>(targetsPath, { signal: controller.signal }).then(result => {
      if (!Array.isArray(result?.targets) || result.targets.some(candidate =>
        typeof candidate?.targetId !== "string" || !identifier.test(candidate.targetId)
          || !Number.isSafeInteger(candidate.settingsRevision) || candidate.settingsRevision < 1)) {
        throw new Error("Invalid targets");
      }
      if (!controller.signal.aborted) setTargets(result.targets);
    }).catch(() => { if (!controller.signal.aborted) setTargetError(true); });
    return () => controller.abort();
  }, [targetsPath, retry]);

  useEffect(() => {
    if (databaseUpgrade) return;
    const controller = new AbortController();
    setVersionsError(false);
    void request<{ versions: SourceVersion[] }>(`${base}-versions`, { signal: controller.signal }).then(result => {
      if (!Array.isArray(result?.versions) || result.versions.some(item =>
        !item || typeof item.sha256 !== "string" || !sha256.test(item.sha256) ||
        typeof item.name !== "string" || !item.name || !Number.isSafeInteger(item.sizeBytes) || item.sizeBytes < 1 ||
        (item.uploadedAt !== null && (typeof item.uploadedAt !== "string" || !Number.isFinite(Date.parse(item.uploadedAt)))))) {
        throw new Error("Invalid package versions");
      }
      if (!controller.signal.aborted) setVersions(result.versions);
    }).catch(() => {
      if (!controller.signal.aborted) {
        setVersions(undefined);
        setVersionsError(true);
      }
    });
    return () => controller.abort();
  }, [base, databaseUpgrade, versionsRevision]);

  useEffect(() => {
    if (!jobActive || pollError) return;
    const controller = new AbortController();
    let timer: number | undefined;
    const read = async () => {
      try {
        const result = await request<{ taskId: string; status: JobStatus; outcome: string | null }>(
          `${jobs}/${encodeURIComponent(jobId)}`, { signal: controller.signal },
        );
        if (controller.signal.aborted) return;
        if (result?.taskId !== jobId || !Object.prototype.hasOwnProperty.call(jobLabels, result.status)) {
          throw new Error("Invalid publication status");
        }
        const { status, outcome } = result;
        const running = status === "QUEUED" || status === "DISPATCHED";
        if (outcome !== (running || status === "EXPIRED_BEFORE_DISPATCH" ? null : status)) {
          throw new Error("Invalid publication outcome");
        }
        setJobStatus(status);
        if (running) timer = window.setTimeout(() => void read(), 1500);
      } catch {
        if (!controller.signal.aborted) setPollError(true);
      }
    };
    void read();
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [jobActive, jobId, jobs, pollError]);

  async function publish(password?: string) {
    if (!receipt || jobId || pending.current) return;
    const controller = new AbortController();
    pending.current = controller;
    setPhase("publish");
    setSubmitError("");
    let submitting = false;
    try {
      if (password) access.proof = await maintenanceWindowApi.unlock(access.windowId, password, csrfToken, controller.signal);
      if (controller.signal.aborted) return;
      if (!access.proof) { setUnlockRequired(true); return; }
      setUnlockRequired(false);
      submitting = true;
      const { targetId, settingsRevision, digest, sizeBytes, requestKey, upgrade } = receipt;
      const result = await request<{ taskId: string }>(jobs, {
        method: "POST", signal: controller.signal,
        headers: { "X-CSRF-Token": csrfToken, "X-Unlock-Token": access.proof },
        body: JSON.stringify({ targetId, settingsRevision, requestKey, windowId: access.windowId,
          source: { sha256: digest, sizeBytes, ...upgrade, ...(receipt.clearRedis ? { clearRedis: true } : {}) } }),
      });
      if (controller.signal.aborted) return;
      if (typeof result?.taskId !== "string" || !identifier.test(result.taskId)) throw new Error("Invalid publication task");
      setJobId(result.taskId);
    } catch (reason) {
      if (controller.signal.aborted) return;
      const code = (reason as { code?: string })?.code;
      if (code === "UNLOCK_DENIED" || !submitting) {
        access.proof = null;
        setUnlockRequired(true);
        setSubmitError("请检查二级密码后重试");
      } else if (code === "TARGET_UNAVAILABLE" || code === "PACKAGE_UNAVAILABLE"
          || code === "MAINTENANCE_WINDOW_CLOSED" || code === "IDEMPOTENCY_CONFLICT") {
        setMustReloadTargets(true);
        setSubmitError(reason instanceof Error ? reason.message : "发布请求已被拒绝");
      } else {
        setSubmitError(code && reason instanceof Error ? reason.message : "提交结果未确认，可用原请求重试");
      }
    } finally {
      if (!controller.signal.aborted) { pending.current = null; setPhase(undefined); }
    }
  }

  function reuseVersion() {
    if (!target || !chosenVersion || formLocked) return;
    setReceipt({ ...target, name: chosenVersion.name, digest: chosenVersion.sha256, sizeBytes: chosenVersion.sizeBytes,
      shared: true, requestKey: maintenanceRequestId(), clearRedis: redisOption && clearRedis });
    setUnlockRequired(!access.proof);
    setJobId("");
    setJobStatus(undefined);
    setPollError(false);
    setSubmitError("");
    setMustReloadTargets(false);
    setError("");
    reset();
  }

  async function upload(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!file?.size || !target || !validRange || pending.current) return;
    const upgrade = databaseUpgrade ? { begin: `${begin} 00:00:00`, end: `${end} 23:59:59`, dryRun } : undefined;
    const field = event.currentTarget.elements.namedItem("secondary") as HTMLInputElement;
    const password = field.value;
    field.value = "";
    if (!password) return;
    const controller = new AbortController();
    pending.current = controller;
    setPhase("unlock");
    setError("");
    setReceipt(undefined);
    setJobId("");
    setJobStatus(undefined);
    setPollError(false);
    setSubmitError("");
    setMustReloadTargets(false);
    setUnlockRequired(false);
    setProgress(0);
    try {
      const proof = await maintenanceWindowApi.unlock(access.windowId, password, csrfToken, controller.signal);
      if (controller.signal.aborted) return;
      setPhase("upload");
      const digest = await sendFile(base, target, file, csrfToken, access.windowId, proof, controller.signal, setProgress);
      if (!controller.signal.aborted) {
        access.proof = proof;
        setReceipt({ ...target, name: file.name, digest, sizeBytes: file.size, requestKey: maintenanceRequestId(),
          upgrade, clearRedis: redisOption && clearRedis });
        if (!databaseUpgrade) {
          setVersion(digest);
          setVersionsRevision(value => value + 1);
        }
      }
    } catch (reason) {
      if (!controller.signal.aborted) setError(reason instanceof Error ? reason.message : "上传失败，请重新选择文件");
    } finally {
      if (pending.current === controller && !controller.signal.aborted) reset();
    }
  }

  function reset() {
    pending.current = null;
    setPhase(undefined);
    setFile(undefined);
    setClearRedis(false);
    if (input.current) input.current.value = "";
  }

  return <section className="maintenance-relations" aria-label={databaseUpgrade ? "数据库升级" : `${packageLabel}发布`}>
    <h2>{kind === "war" ? "上传 WAR 包" : `上传${packageLabel}`}</h2>
    {targetError ? <div className="center-error" role="alert">{targetLabel}读取失败
      <button type="button" className="center-button" onClick={() => {
        setTargetError(false);
        setRetry(value => value + 1);
      }}>重试读取目标</button>
    </div> : !targets ? <p role="status">正在读取{targetLabel}</p>
      : !target ? <p className="center-empty" role="status">当前服务器暂无可用的{targetLabel}</p>
      : <form className="maintenance-relations-challenge" onSubmit={event => void upload(event)}>
      <div className="maintenance-relations-controls">
        <label className="center-node-select">{targetLabel}
          <select value={target.targetId} disabled={formLocked} onChange={event => {
            setSelected(event.target.value); setReceipt(undefined); setClearRedis(false);
          }}>
            {targets.map(candidate => <option key={candidate.targetId}>{candidate.targetId}</option>)}
          </select>
        </label>
        <label>{packageLabel}<input ref={input} type="file" accept={kind === "war" ? ".war" : kind === "interface" ? ".jar" : undefined}
          required disabled={formLocked} onChange={event => {
          setFile(event.target.files?.[0]); setReceipt(undefined); setError("");
        }} /></label>
      </div>
      {!databaseUpgrade && (chosenVersion ? <div className="maintenance-relations-controls">
        <label className="center-node-select">主控安装包
          <select value={chosenVersion.sha256} disabled={formLocked} onChange={event => setVersion(event.target.value)}>
            {versions?.map((item, index) => <option key={item.sha256} value={item.sha256}>
              {index === 0 && item.uploadedAt ? "最新 · " : ""}{item.name}
              {" · "}{item.uploadedAt ? new Date(item.uploadedAt).toLocaleString() : "上传时间未知"}
            </option>)}
          </select>
        </label>
        <button type="button" className="center-button" disabled={formLocked} onClick={reuseVersion}>使用此包</button>
      </div> : versionsError ? <button type="button" className="center-button"
        onClick={() => setVersionsRevision(value => value + 1)}>重试读取主控安装包</button>
        : versions ? <p>主控暂无此类型安装包</p> : <p role="status">正在读取主控安装包</p>)}
      {databaseUpgrade && <div className="maintenance-relations-controls maintenance-upgrade-options">
        <label>起始日期<input type="date" required value={begin} disabled={formLocked}
          onChange={event => { setBegin(event.target.value); setReceipt(undefined); }} /></label>
        <label>截止日期<input type="date" required min={begin || undefined} value={end} disabled={formLocked}
          onChange={event => { setEnd(event.target.value); setReceipt(undefined); }} /></label>
        <label className="maintenance-upgrade-trial"><input type="checkbox" checked={dryRun} disabled={formLocked}
          onChange={event => { setDryRun(event.target.checked); setReceipt(undefined); }} />仅试跑</label>
      </div>}
      {redisOption && !receipt && <div className="maintenance-relations-controls maintenance-relations-challenge maintenance-upgrade-options">
        <label className="maintenance-upgrade-trial">
          <input type="checkbox" checked={clearRedis} disabled={formLocked}
            onChange={event => { setClearRedis(event.target.checked); setReceipt(undefined); }} />
          发布后清理 Redis 缓存
        </label>
      </div>}
      {!receipt?.shared && <div className="maintenance-relations-controls maintenance-relations-challenge">
        <label>二级密码<input name="secondary" type="password" autoComplete="off" required disabled={formLocked} /></label>
        <button className="center-button center-button--primary" type="submit" disabled={!file?.size || !validRange || formLocked}>解锁并上传</button>
        {(phase === "unlock" || phase === "upload") && <button className="center-button" type="button" onClick={() => {
          pending.current?.abort(); reset(); setError("已取消，请重新选择文件上传");
        }}>取消上传</button>}
      </div>}
    </form>}
    {phase === "unlock" && <p role="status">正在验证二级密码</p>}
    {phase === "upload" && <div role="status">
      <p>{progress < 100 ? `正在上传 ${progress}%` : "正在等待主控确认入库"}</p>
      <progress aria-label={`${packageLabel}上传进度`} value={progress} max={100} />
    </div>}
    {error && <p className="center-error" role="alert">{error}</p>}
    {receipt && <div className="maintenance-relations-task">
      <p>{receipt.name} {receipt.shared ? "已选用。" : "已上传到主控。"}</p>
      <p>{databaseUpgrade ? "升级目标" : "发布目标"} {receipt.targetId}</p>
      {redisOption && <p>Redis 缓存：{receipt.clearRedis ? "发布后清理" : "保留"}</p>}
      {receipt.upgrade && <p>{receipt.upgrade.dryRun ? "仅试跑" : "正式升级"} · {receipt.upgrade.begin} 至 {receipt.upgrade.end}</p>}
      <p style={{ overflowWrap: "anywhere" }}>SHA-256 <code>{receipt.digest}</code></p>
      {!jobId && (mustReloadTargets ? <button className="center-button" type="button" onClick={() => {
        setReceipt(undefined);
        setSubmitError("");
        setMustReloadTargets(false);
        setTargets(undefined);
        setRetry(value => value + 1);
      }}>重新选择安装包</button> : unlockRequired ? <form className="maintenance-relations-controls maintenance-relations-challenge" onSubmit={event => {
        event.preventDefault();
        const field = event.currentTarget.elements.namedItem("publishPassword") as HTMLInputElement;
        const password = field.value;
        field.value = "";
        if (password) void publish(password);
      }}>
        <label>{databaseUpgrade ? "任务二级密码" : "发布二级密码"}<input name="publishPassword" type="password" autoComplete="off" required disabled={!!phase} /></label>
        <button className="center-button center-button--primary" type="submit" disabled={!!phase}>{databaseUpgrade ? "解锁并提交" : "解锁并发布"}</button>
      </form> : <button className="center-button center-button--primary" type="button" disabled={!!phase}
        onClick={() => void publish()}>{submitError ? "重试提交" : action}</button>)}
      {phase === "publish" && <p role="status">{databaseUpgrade ? "正在提交升级任务" : "正在提交发布任务"}</p>}
      {submitError && <p className="center-error" role="alert">{submitError}</p>}
      {jobId && <div role="status">
        <p>任务编号 <code>{jobId}</code></p>
        <p>{statusLabel}</p>
        {kind === "war" && jobStatus === "UNKNOWN" && <WarPublicationReviewHint />}
      </div>}
      {pollError && <div className="center-error" role="alert">任务状态暂时无法读取
        <button className="center-button" type="button" onClick={() => setPollError(false)}>重新查询状态</button>
      </div>}
    </div>}
    <PublicationHistory path={`${operationPath}-history`} csrfToken={csrfToken}
      jobId={jobId} jobStatus={jobStatus} databaseUpgrade={databaseUpgrade} kind={kind} targets={targets} />
  </section>;
}

function PublicationHistory({ path, csrfToken, jobId, jobStatus, databaseUpgrade, kind, targets }:
  { path: string; csrfToken: string; jobId: string; jobStatus?: JobStatus; databaseUpgrade: boolean; kind: PublicationKind; targets?: Target[] }) {
  const [rows, setRows] = useState<HistoryEntry[]>();
  const [failed, setFailed] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const reloadHistory = useCallback(() => setRefresh(value => value + 1), []);
  const historyLabel = databaseUpgrade ? "升级记录" : "发布记录";

  useEffect(() => {
    const controller = new AbortController();
    void request<{ jobs: HistoryEntry[] }>(path, { signal: controller.signal }).then(reply => {
      if (!Array.isArray(reply?.jobs) || reply.jobs.length > 30 || reply.jobs.some(row =>
        typeof row?.taskId !== "string" || !identifier.test(row.taskId)
          || typeof row.targetId !== "string" || !identifier.test(row.targetId)
          || (row.publicationTaskId === undefined
            ? typeof row.sha256 !== "string" || !sha256.test(row.sha256)
            : databaseUpgrade || typeof row.publicationTaskId !== "string" || !identifier.test(row.publicationTaskId)
              || row.sha256 !== undefined)
          || !Object.prototype.hasOwnProperty.call(jobLabels, row.status)
          || (databaseUpgrade && (typeof row.upgrade?.begin !== "string" || typeof row.upgrade.end !== "string"
            || typeof row.upgrade.dryRun !== "boolean"))
          || (row.reviewed !== undefined && (row.reviewed !== true || row.status !== "UNKNOWN"))
          || (row.verifiedOutcome !== undefined && (!row.publicationTaskId || !row.reviewed
            || (row.verifiedOutcome !== "SUCCEEDED" && row.verifiedOutcome !== "FAILED_SAFE")))
          || (row.clearRedis !== undefined && (kind !== "war" || row.clearRedis !== true))
          || (row.previousPackage !== undefined && (databaseUpgrade || row.status !== "SUCCEEDED"
            || !validPreviousPackage(row.previousPackage, kind)))
          || (row.previousDeletion !== undefined && (databaseUpgrade || row.status !== "SUCCEEDED"
            || !validHistoryJob(row.previousDeletion)))
          || typeof row.createdAt !== "string" || !Number.isFinite(Date.parse(row.createdAt)))) {
        throw new Error("Invalid publication history");
      }
      if (!controller.signal.aborted) { setRows(reply.jobs); setFailed(false); }
    }).catch(() => { if (!controller.signal.aborted) setFailed(true); });
    return () => controller.abort();
  }, [path, jobId, jobStatus, refresh, databaseUpgrade, kind]);

  return <section className="maintenance-relations-task" aria-label={historyLabel}>
    <div className="maintenance-relations-controls">
      <h2>我的{historyLabel}</h2>
      <button className="center-button" type="button" onClick={reloadHistory}>刷新记录</button>
    </div>
    {failed ? <p className="center-error" role="alert">{historyLabel}暂时无法读取</p>
      : !rows ? <p role="status">正在读取{historyLabel}</p>
      : !rows.length ? <p>暂无{historyLabel}</p>
      : <ul>{rows.map(row => <li key={row.taskId} style={{ overflowWrap: "anywhere" }}>
        <p><strong>{row.targetId}</strong> · {row.publicationTaskId ? rollbackLabel(row)
          : row.reviewed ? "结果未知，已核查并解除占用" : jobLabel(row.status, kind, row.upgrade)} · <time dateTime={row.createdAt}>
          {new Date(row.createdAt).toLocaleString("zh-CN", { hour12: false })}
        </time></p>
        {row.upgrade && <p>{row.upgrade.dryRun ? "仅试跑" : "正式升级"} · {row.upgrade.begin} 至 {row.upgrade.end}</p>}
        {row.clearRedis && <p>已请求清理 Redis 缓存</p>}
        {row.previousPackage && <p>{row.publicationTaskId
          ? (row.previousPackage.retained ? "回滚时已保留替换前版本" : "回滚完成时未找到替换前版本")
          : (row.previousPackage.retained ? "发布时已保留旧包" : "发布完成时未找到旧包")}
          {row.previousPackage.sizeBytes === undefined ? "" : ` · ${row.previousPackage.sizeBytes.toLocaleString("zh-CN")} 字节`}
        </p>}
        {kind === "war" && row.status === "UNKNOWN" && !row.reviewed && <WarPublicationReviewHint />}
        {!databaseUpgrade && row.status === "SUCCEEDED" && <PreviousPackageCheck
          path={path.replace(/-history$/, "-previous")} taskId={row.taskId} csrfToken={csrfToken} kind={kind}
          hintSize={row.previousPackage?.sizeBytes} deletion={row.previousDeletion}
          rollback={rows.find(candidate => candidate.publicationTaskId === row.taskId)}
          target={targets?.find(target => target.targetId === row.targetId)} onRolledBack={reloadHistory} />}
        <p>任务编号 <code>{row.taskId}</code>
          {row.sha256 && <> · SHA-256 <code>{row.sha256}</code></>}
          {row.publicationTaskId && <> · 来源任务 <code>{row.publicationTaskId}</code></>}
        </p>
      </li>)}</ul>}
  </section>;
}

function validHistoryJob(job: HistoryJob) {
  return typeof job?.taskId === "string" && identifier.test(job.taskId)
    && Object.prototype.hasOwnProperty.call(jobLabels, job.status);
}

const deletionLabels: Record<JobStatus, string> = {
  QUEUED: "等待节点领取删除任务",
  DISPATCHED: "节点正在删除历史包",
  SUCCEEDED: "历史包已删除",
  FAILED_SAFE: "节点未删除历史包",
  UNKNOWN: "删除结果待核查，请勿重试",
  EXPIRED_BEFORE_DISPATCH: "删除任务已过期，未下发到节点",
};

const rollbackLabels: Record<JobStatus, string> = {
  QUEUED: "等待节点领取回滚任务",
  DISPATCHED: "节点正在回滚历史包",
  SUCCEEDED: "历史包已回滚",
  FAILED_SAFE: "节点未替换当前包",
  UNKNOWN: "回滚结果待核查，请勿重试",
  EXPIRED_BEFORE_DISPATCH: "回滚任务已过期，未下发到节点",
};

function rollbackLabel(job: HistoryJob) {
  if (job.verifiedOutcome === "SUCCEEDED") return "核查确认已回滚，已解除占用";
  if (job.verifiedOutcome === "FAILED_SAFE") return "核查确认当前包未替换，已解除占用";
  return rollbackLabels[job.status];
}

type HistoryAction = "delete" | "rollback";

function historyActionPath(path: string, action: HistoryAction) {
  return path.replace(/-publish-previous$/, "-previous-" + action + "-jobs");
}

function isRunning(status?: JobStatus) {
  return status === "QUEUED" || status === "DISPATCHED";
}

function PreviousPackageCheck({ path, taskId, csrfToken, kind, hintSize, deletion, rollback, target, onRolledBack }:
  { path: string; taskId: string; csrfToken: string; kind: PublicationKind; hintSize?: number;
    deletion?: HistoryJob; rollback?: HistoryJob; target?: Target; onRolledBack: () => void }) {
  const running = useRef<AbortController>();
  const [working, setWorking] = useState<"check" | "download">();
  const [available, setAvailable] = useState<boolean>();
  const [liveSize, setLiveSize] = useState<number>();
  const [message, setMessage] = useState("");
  const [percent, setPercent] = useState<number>();
  const [large, setLarge] = useState(false);
  useEffect(() => () => running.current?.abort(), []);

  const [jobs, setJobs] = useState<Partial<Record<HistoryAction, HistoryJob>>>({});
  const [pollIssue, setPollIssue] = useState<HistoryAction>();
  const [confirm, setConfirm] = useState<HistoryAction>();
  const [password, setPassword] = useState("");
  const [actionError, setActionError] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const requestKeys = useRef<Partial<Record<HistoryAction, { target: Target; key: string }>>>({});
  const dialogTitle = useId();
  const cancelAction = useRef<HTMLButtonElement>(null);
  const deleteJob = jobs.delete ?? deletion;
  const rollbackJob = rollback?.reviewed && rollback.taskId === jobs.rollback?.taskId ? rollback : jobs.rollback ?? rollback;
  const activeAction = isRunning(deleteJob?.status) ? "delete" : isRunning(rollbackJob?.status) ? "rollback" : undefined;
  const activeId = (activeAction === "delete" ? deleteJob : rollbackJob)?.taskId;
  const locked = !!activeAction || deleteJob?.status === "UNKNOWN" || (rollbackJob?.status === "UNKNOWN" && !rollbackJob.reviewed);
  const unavailable = available === false || deleteJob?.status === "SUCCEEDED";
  const actionLabel = confirm === "rollback" ? "回滚" : "删除";

  useEffect(() => {
    if (!activeAction || !activeId || pollIssue) return;
    const controller = new AbortController();
    const url = historyActionPath(path, activeAction) + "/" + encodeURIComponent(activeId);
    let timer: number | undefined;
    const poll = async () => {
      try {
        const reply = await request<HistoryJob & { outcome: JobStatus | null }>(url, { signal: controller.signal });
        const ongoing = isRunning(reply.status);
        const outcome = ongoing || reply.status === "EXPIRED_BEFORE_DISPATCH" ? null : reply.status;
        if (!validHistoryJob(reply) || reply.taskId !== activeId || reply.outcome !== outcome) {
          throw new Error("Invalid history action status");
        }
        if (controller.signal.aborted) return;
        setJobs(current => ({ ...current, [activeAction]: { taskId: activeId, status: reply.status } }));
        if (ongoing) timer = window.setTimeout(() => void poll(), 1500);
        else if (activeAction === "rollback") onRolledBack();
      } catch {
        if (!controller.signal.aborted) setPollIssue(activeAction);
      }
    };
    void poll();
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [path, activeAction, activeId, pollIssue, onRolledBack]);

  function openAction(action: HistoryAction) {
    setPassword("");
    setActionError("");
    setConfirm(action);
  }

  async function submitAction(event: FormEvent) {
    event.preventDefault();
    if (running.current || !target || !confirm || locked || unavailable) return;
    const action = confirm;
    const controller = new AbortController();
    running.current = controller;
    setSubmitting(true);
    setActionError("");
    const access = maintenanceWindowSession(csrfToken);
    try {
      if (password) access.proof = await maintenanceWindowApi.unlock(access.windowId, password, csrfToken, controller.signal);
      if (!access.proof) throw new Error("请输入二级密码");
      const submission = requestKeys.current[action] ?? { target, key: maintenanceRequestId() };
      requestKeys.current[action] = submission;
      const reply = await request<{ taskId: string }>(historyActionPath(path, action), {
        method: "POST", signal: controller.signal,
        headers: { "X-CSRF-Token": csrfToken, "X-Unlock-Token": access.proof },
        body: JSON.stringify({ ...submission.target, windowId: access.windowId, requestKey: submission.key,
          previous: { publicationTaskId: taskId } }),
      });
      if (typeof reply?.taskId !== "string" || !identifier.test(reply.taskId)) throw new Error("任务回执格式无效");
      if (controller.signal.aborted) return;
      delete requestKeys.current[action];
      setMessage("");
      setJobs(current => ({ ...current, [action]: { taskId: reply.taskId, status: "QUEUED" } }));
      setPollIssue(undefined);
      setConfirm(undefined);
    } catch (error) {
      if (controller.signal.aborted) return;
      if (error && typeof error === "object" && "code" in error && error.code === "UNLOCK_DENIED") access.proof = null;
      if (error && typeof error === "object" && "status" in error && typeof error.status === "number"
          && error.status >= 400 && error.status < 500) delete requestKeys.current[action];
      setActionError(error instanceof Error ? error.message : "提交未确认，请重试同一" + actionLabel + "请求");
    } finally {
      running.current = undefined;
      if (!controller.signal.aborted) {
        setSubmitting(false);
        setPassword("");
      }
    }
  }

  async function act(action: "check" | "download") {
    if (running.current) return;
    const controller = new AbortController();
    running.current = controller;
    setWorking(action);
    setMessage("");
    setPercent(undefined);
    const init: RequestInit = {
      method: "POST", signal: controller.signal, headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify({ taskId }),
    };
    try {
      if (action === "check") {
        const reply = await request<{ taskId: string; available: boolean; sizeBytes?: number }>(path, init);
        if (controller.signal.aborted) return;
        const { taskId: returnedTask, available: found, ...details } = reply;
        if (returnedTask !== taskId || typeof found !== "boolean" || Object.keys(details).some(key => key !== "sizeBytes")
            || !validPreviousPackage({ retained: found, ...details }, kind)) {
          throw new Error("Invalid previous package response");
        }
        const size = details.sizeBytes;
        setAvailable(found);
        setLiveSize(size);
        setMessage(found ? `节点旧包当前可用${size === undefined ? "" : ` · ${size.toLocaleString("zh-CN")} 字节`}`
          : "节点旧包当前不可用");
        return;
      }
      const fileName = `previous-${taskId}.${kind === "frontend" ? "zip" : kind === "war" ? "war" : "jar"}`;
      const estimate = liveSize ?? hintSize;
      const destination = await chooseBackupDestination(large || (estimate === undefined && "showSaveFilePicker" in window)
        ? bufferedDownloadLimit + 1 : estimate ?? 0, fileName);
      if (controller.signal.aborted) return;
      const response = await fetch(new URL(`${path}-download`, document.baseURI).href, {
        ...init, credentials: "same-origin", redirect: "error",
        headers: { ...init.headers, "Content-Type": "application/json", Accept: "application/octet-stream" },
      });
      if (!response.ok) {
        const reply = await response.json().catch(() => null);
        if (reply?.error?.code === "PACKAGE_MISSING") {
          setAvailable(false);
          setMessage("原包已不存在");
          return;
        }
        throw new Error(reply?.error?.message || "旧包下载未完成，请重试");
      }
      const size = Number(response.headers.get("Content-Length"));
      if (!Number.isSafeInteger(size) || size <= 0 || size > 2 * 1024 * 1024 * 1024) {
        await response.body?.cancel().catch(() => {});
        throw new Error("旧包下载未完成，请重试");
      }
      await saveMaintenanceAttachment(response, size, fileName, controller.signal,
        bytes => setPercent(Math.min(100, Math.floor(bytes * 100 / size))), destination);
      if (!controller.signal.aborted) setMessage("历史包下载完成");
    } catch (error) {
      if (controller.signal.aborted) return;
      if (action === "check") setMessage("暂时无法核对节点旧包，请重试");
      else if (error instanceof DOMException && error.name === "AbortError") setMessage("已取消选择保存位置");
      else if (typeof error === "object" && error !== null && "code" in error && error.code === "DOWNLOAD_TOO_LARGE") {
        setLarge(true);
        setMessage("历史包较大，请通过 HTTPS 或本机地址打开工具箱后重试");
      } else {
        setMessage("旧包下载未完成，请重试");
      }
    } finally {
      running.current = undefined;
      if (!controller.signal.aborted) setWorking(undefined);
    }
  }

  const blocked = !!working || submitting || !!confirm;
  const unavailableHint = unavailable ? "原包已不存在" : undefined;
  const mutationHint = unavailableHint ?? (!target ? "当前发布目标不可用" : undefined);
  const mutationDisabled = blocked || unavailable || locked || !target;
  return <div>
    <div className="maintenance-relations-controls">
      <button type="button" className="center-button" disabled={blocked} onClick={() => void act("check")}>核对节点旧包</button>
      <button type="button" className="center-button" disabled={blocked || unavailable || locked}
        title={unavailableHint} onClick={() => void act("download")}>下载历史包</button>
      <button type="button" className="center-button" disabled={mutationDisabled}
        title={mutationHint} onClick={() => openAction("rollback")}>回滚历史包</button>
      <button type="button" className="center-button" disabled={mutationDisabled}
        title={mutationHint} onClick={() => openAction("delete")}>删除历史包</button>
    </div>
    {deleteJob && <p role="status">{deletionLabels[deleteJob.status]} <code>{deleteJob.taskId}</code></p>}
    {rollbackJob && rollbackJob.status !== "SUCCEEDED" && !rollbackJob.reviewed && <p role="status">{rollbackLabel(rollbackJob)} <code>{rollbackJob.taskId}</code></p>}
    {pollIssue && <p role="alert">{pollIssue === "delete" ? "删除" : "回滚"}状态暂时无法读取。 <button type="button" className="center-button"
      onClick={() => setPollIssue(undefined)}>继续查询</button></p>}
    <AccessDialog open={!!confirm} labelledBy={dialogTitle} initialFocus={cancelAction}
      className="center-revoke-dialog" onClose={() => { if (!submitting) setConfirm(undefined); }}>
      <h2 id={dialogTitle}>{actionLabel}历史包</h2>
      <p>{target?.targetId} · {packageLabels[kind]}</p>
      <p>{confirm === "rollback" ? "用选中的历史包替换当前版本，并保留替换前的版本。" : "删除后无法下载或回滚，发布记录会保留。"}</p>
      <form onSubmit={event => void submitAction(event)}>
        {!maintenanceWindowSession(csrfToken).proof && <label>{actionLabel}二级密码
          <input type="password" autoComplete="off" value={password} disabled={submitting}
            onChange={event => setPassword(event.target.value)} />
        </label>}
        {actionError && <p role="alert" className="center-error">{actionError}</p>}
        <div className="center-form-actions">
          <button ref={cancelAction} type="button" className="center-button" disabled={submitting}
            onClick={() => setConfirm(undefined)}>取消</button>
          <button type="submit" className="center-button center-button--danger"
            disabled={submitting || (!password && !maintenanceWindowSession(csrfToken).proof)}>
            {submitting ? "正在提交" : "确认" + actionLabel}
          </button>
        </div>
      </form>
    </AccessDialog>
    {(working || message) && <p role="status">{working === "check" ? "正在核对节点旧包"
      : working === "download" ? percent === undefined ? "正在准备历史包" : `正在下载历史包 · ${percent}%`
        : message}</p>}
  </div>;
}

function validPreviousPackage(evidence: PreviousPackage, kind: PublicationKind) {
  if (!evidence || typeof evidence.retained !== "boolean") return false;
  const needsSize = evidence.retained && kind !== "frontend";
  return Object.keys(evidence).length === (needsSize ? 2 : 1)
    && (needsSize ? Number.isSafeInteger(evidence.sizeBytes) && (evidence.sizeBytes ?? -1) >= 0
      : evidence.sizeBytes === undefined);
}

function sendFile(base: string, target: Target, file: File, csrf: string, windowId: string, proof: string,
  signal: AbortSignal, onProgress: (percent: number) => void): Promise<string> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    const interrupted = () => reject(new Error("上传已中断，请重新选择文件上传"));
    const abort = () => xhr.abort();
    xhr.addEventListener("load", () => {
      const body = xhr.response;
      if (xhr.status === 201 && typeof body?.sha256 === "string" && sha256.test(body.sha256)) resolve(body.sha256);
      else reject(new Error(typeof body?.error?.message === "string" ? body.error.message : "主控未确认上传，请重新选择文件上传"));
    });
    xhr.addEventListener("error", interrupted);
    xhr.addEventListener("abort", interrupted);
    xhr.addEventListener("loadend", () => signal.removeEventListener("abort", abort));
    xhr.upload.addEventListener("progress", event => onProgress(Math.min(100, Math.floor(event.loaded * 100 / file.size))));
    xhr.open("POST", new URL(base, document.baseURI).href);
    xhr.responseType = "json";
    xhr.setRequestHeader("Content-Type", "application/octet-stream");
    xhr.setRequestHeader("X-CSRF-Token", csrf);
    xhr.setRequestHeader("X-Unlock-Token", proof);
    xhr.setRequestHeader("X-Window-Id", windowId);
    xhr.setRequestHeader("X-Target-Id", target.targetId);
    xhr.setRequestHeader("X-Settings-Revision", String(target.settingsRevision));
    if (file.name.length <= 255) xhr.setRequestHeader("X-Package-Name", encodeURIComponent(file.name));
    signal.addEventListener("abort", abort, { once: true });
    xhr.send(file);
  });
}
