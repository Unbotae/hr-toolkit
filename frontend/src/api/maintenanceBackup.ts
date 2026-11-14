import { request } from "./client";
import type { RelationsJobStatus } from "./maintenanceRelations";

export type BackupTarget = { targetId: string; settingsRevision: number };
export type BackupPlan = { revision: number; enabled: boolean; zone: string; time: string };
export type BackupUpdate = Omit<BackupPlan, "revision"> & { expectedRevision: number };
type BackupArtifact = { attemptId: string; artifactToken: string };
export type BackupIntent = { operation: "plan-read" | "history" }
  | { operation: "plan-update"; update: BackupUpdate }
  | { operation: "artifact-delete"; artifact: BackupArtifact };
export type BackupOperation = BackupIntent["operation"] | "artifact-download";
export type BackupDownload = BackupTarget & { operation: "artifact-download"; requestKey: string; windowId: string;
  artifact: BackupArtifact & { sizeBytes: number } };
export type BackupSubmission = BackupTarget & { requestKey: string; windowId: string } & BackupIntent;

const failureReasons = [
  "SCHEDULE_CLAIM_UNCONFIRMED", "DEXP_SETUP_FAILED", "DEXP_START_FAILED", "DEXP_TIMEOUT", "DEXP_INTERRUPTED",
  "DEXP_STDIN_CLOSE_FAILED", "DEXP_EXIT_NONZERO", "ARTIFACT_MISSING_OR_EMPTY",
] as const;
type AttemptIdentity = { attemptId: string; startedAt: string; finishedAt: string };
type ArtifactDetails = { artifactState: "AVAILABLE" | "DELETE_PENDING"; artifactToken: string }
  | { artifactState: "REMOVED"; artifactToken?: never }
  | { artifactState?: never; artifactToken?: never };
export type BackupArtifactAttempt = AttemptIdentity & { state: "ARTIFACT_UNVERIFIED"; reason: "DEXP_EXIT_ZERO"; sizeBytes: number } & ArtifactDetails;
export type BackupAttempt = BackupArtifactAttempt | (AttemptIdentity & {
  state: "FAILED"; reason: typeof failureReasons[number]; sizeBytes?: never; artifactState?: never; artifactToken?: never;
});
export type BackupHistory = { attempts: BackupAttempt[]; limit: 30 };
type BackupResult = { plan: BackupPlan } | BackupHistory | { attemptId: string; removed: true };
export type BackupJob = {
  taskId: string;
  status: RelationsJobStatus;
  outcome: "SUCCEEDED" | "FAILED_SAFE" | "UNKNOWN" | null;
  data: BackupResult | null;
  verifiedOutcome?: "SUCCEEDED";
  reason?: "SCOPE_MISMATCH" | "REVISION_CONFLICT" | "INVALID_ZONE" | "ARTIFACT_UNAVAILABLE" | "ARTIFACT_BUSY";
};

const identifier = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
const instant = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/;
const minute = /^(?:[01]\d|2[0-3]):[0-5]\d$/;
const zoneId = /^[A-Za-z0-9_.+~:/-]{1,128}$/;
const fingerprint = /^[a-f0-9]{64}$/;
const invalid = () => new Error("数据库备份响应格式无效");
const base = (nodeId: string, operation: BackupOperation) =>
  `api/maintenance/nodes/${encodeURIComponent(nodeId)}/backup-${operation}`;
const validId = (value: unknown) => typeof value === "string" && identifier.test(value);

function readPlan(plan: BackupPlan | undefined): BackupPlan {
  if (!plan || !Number.isSafeInteger(plan.revision) || plan.revision < 0 || typeof plan.enabled !== "boolean"
      || typeof plan.zone !== "string" || !zoneId.test(plan.zone) || typeof plan.time !== "string" || !minute.test(plan.time)) {
    throw invalid();
  }
  const { revision, enabled, zone, time } = plan;
  return { revision, enabled, zone, time };
}

function readAttempt(attempt: BackupAttempt): BackupAttempt {
  if (!validId(attempt?.attemptId) || typeof attempt.startedAt !== "string" || typeof attempt.finishedAt !== "string"
      || !instant.test(attempt.startedAt) || !instant.test(attempt.finishedAt)) throw invalid();
  const { attemptId, state, reason, startedAt, finishedAt, sizeBytes, artifactState, artifactToken } = attempt;
  const start = Date.parse(startedAt);
  const finish = Date.parse(finishedAt);
  if (!Number.isFinite(start) || !Number.isFinite(finish) || finish < start) throw invalid();
  if (state === "ARTIFACT_UNVERIFIED" && reason === "DEXP_EXIT_ZERO" && Number.isSafeInteger(sizeBytes) && sizeBytes > 0) {
    const entry = { attemptId, state, reason, startedAt, finishedAt, sizeBytes };
    if ((artifactState === "AVAILABLE" || artifactState === "DELETE_PENDING")
        && typeof artifactToken === "string" && fingerprint.test(artifactToken)) return { ...entry, artifactState, artifactToken };
    if (artifactState === "REMOVED" && artifactToken === undefined) return { ...entry, artifactState };
    if (artifactState === undefined && artifactToken === undefined) return entry;
  }
  if (state === "FAILED" && failureReasons.includes(reason) && sizeBytes === undefined
      && artifactState === undefined && artifactToken === undefined) {
    return { attemptId, state, reason, startedAt, finishedAt };
  }
  throw invalid();
}

function readHistory(history: BackupHistory): BackupHistory {
  if (history.limit !== 30 || !Array.isArray(history.attempts) || history.attempts.length > history.limit) throw invalid();
  const attempts = history.attempts.map(readAttempt);
  if (new Set(attempts.map(attempt => attempt.attemptId)).size !== attempts.length) throw invalid();
  return { attempts, limit: history.limit };
}

type DownloadPicker = (options: { suggestedName: string }) => Promise<{ createWritable(): Promise<WritableStream<Uint8Array>> }>;

export async function chooseBackupDestination(size: number, name: string) {
  if (size <= 128 * 1024 * 1024) return undefined;
  const picker = (window as Window & { showSaveFilePicker?: DownloadPicker }).showSaveFilePicker;
  if (!picker) throw new Error("大文件需要使用支持文件保存的浏览器，并通过 HTTPS 或本机地址打开工具箱");
  return picker.call(window, { suggestedName: name });
}

export async function downloadBackup(nodeId: string, input: BackupDownload, csrfToken: string, proof: string,
  signal: AbortSignal, progress: (bytes: number) => void, destination?: Awaited<ReturnType<typeof chooseBackupDestination>>) {
  const { operation, ...body } = input;
  const response = await fetch(new URL(`${base(nodeId, operation)}-jobs`, document.baseURI), {
    method: "POST", credentials: "same-origin", redirect: "error", signal,
    headers: { "Content-Type": "application/json", Accept: "application/octet-stream",
      "X-CSRF-Token": csrfToken, "X-Unlock-Token": proof },
    body: JSON.stringify(body),
  });
  if (!response.ok) {
    const reply = await response.json().catch(() => null);
    throw Object.assign(new Error(reply?.error?.message || "下载失败，请重试"), { code: reply?.error?.code });
  }
  const size = input.artifact.sizeBytes;
  if (!response.body || response.headers.get("Content-Length") !== String(size)
      || response.headers.get("Content-Type") !== "application/octet-stream") throw invalid();
  const reader = response.body.getReader();
  const blocks: ArrayBuffer[] = [];
  let writer: WritableStreamDefaultWriter<Uint8Array> | undefined;
  let bytes = 0;
  try {
    writer = destination ? (await destination.createWritable()).getWriter() : undefined;
    progress(0);
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      bytes += value.byteLength;
      if (bytes > size || signal.aborted) throw invalid();
      if (writer) await writer.write(value);
      else blocks.push(value.slice().buffer);
      progress(bytes);
    }
    if (bytes !== size || signal.aborted) throw new Error("下载中断，请重新发起");
    if (writer) {
      await writer.close();
    } else {
      const url = URL.createObjectURL(new Blob(blocks, { type: "application/octet-stream" }));
      const link = document.createElement("a");
      link.href = url;
      link.download = `backup-${input.artifact.attemptId}.dmp`;
      document.body.appendChild(link);
      link.click();
      link.remove();
      window.setTimeout(() => URL.revokeObjectURL(url), 30_000);
    }
  } catch (error) {
    await writer?.abort().catch(() => {});
    throw error;
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
    writer?.releaseLock();
  }
}

export const maintenanceBackupApi = {
  async targets(nodeId: string, operation: BackupOperation, signal: AbortSignal): Promise<BackupTarget[]> {
    const response = await request<{ targets: BackupTarget[] }>(`${base(nodeId, operation)}-targets`, { signal });
    if (!Array.isArray(response?.targets)) throw invalid();
    const targets = response.targets.map(target => {
      if (!validId(target?.targetId) || !Number.isSafeInteger(target.settingsRevision) || target.settingsRevision < 1) throw invalid();
      return { targetId: target.targetId, settingsRevision: target.settingsRevision };
    });
    if (new Set(targets.map(target => target.targetId)).size !== targets.length) throw invalid();
    return targets;
  },

  async submit(nodeId: string, input: BackupSubmission, csrfToken: string, proof: string, signal: AbortSignal): Promise<string> {
    const { operation, ...body } = input;
    const response = await request<{ taskId: string }>(`${base(nodeId, operation)}-jobs`, {
      method: "POST", headers: { "X-CSRF-Token": csrfToken, "X-Unlock-Token": proof },
      body: JSON.stringify(body), signal,
    });
    if (!validId(response?.taskId)) throw invalid();
    return response.taskId;
  },

  async job(nodeId: string, operation: BackupOperation, taskId: string, signal: AbortSignal): Promise<BackupJob> {
    const response = await request<BackupJob>(`${base(nodeId, operation)}-jobs/${encodeURIComponent(taskId)}`, { signal });
    if (response?.taskId !== taskId) throw invalid();
    const { status, outcome, data, reason, verifiedOutcome } = response;
    if (verifiedOutcome !== undefined && (status !== "UNKNOWN" || (operation !== "plan-update" && operation !== "artifact-delete")
        || verifiedOutcome !== "SUCCEEDED")) throw invalid();
    const updateRefusal = operation === "plan-update" && (reason === "REVISION_CONFLICT" || reason === "INVALID_ZONE");
    const deleteRefusal = operation === "artifact-delete" && (reason === "ARTIFACT_UNAVAILABLE" || reason === "ARTIFACT_BUSY");
    if (reason !== undefined && (status !== "FAILED_SAFE" || (reason !== "SCOPE_MISMATCH" && !updateRefusal && !deleteRefusal))) throw invalid();
    switch (status) {
      case "SUCCEEDED":
        if (outcome !== status || !data || typeof data !== "object") throw invalid();
        if (operation === "history" && "attempts" in data) return { taskId, status, outcome, data: readHistory(data) };
        if ((operation === "plan-read" || operation === "plan-update") && "plan" in data)
          return { taskId, status, outcome, data: { plan: readPlan(data.plan) } };
        if (operation === "artifact-delete" && "removed" in data && data.removed === true && validId(data.attemptId))
          return { taskId, status, outcome, data: { attemptId: data.attemptId, removed: true } };
        throw invalid();
      case "FAILED_SAFE":
      case "UNKNOWN":
        if (outcome !== status || data !== null) throw invalid();
        break;
      case "QUEUED":
      case "DISPATCHED":
      case "EXPIRED_BEFORE_DISPATCH":
        if (outcome !== null || data !== null) throw invalid();
        break;
      default:
        throw invalid();
    }
    return { taskId, status, outcome, data, reason, verifiedOutcome };
  },
};
