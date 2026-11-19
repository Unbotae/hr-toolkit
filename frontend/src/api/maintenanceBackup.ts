import { chooseBackupDestination, saveMaintenanceAttachment } from "./maintenanceAttachment";
export { chooseBackupDestination } from "./maintenanceAttachment";
import { request } from "./client";
import type { RelationsJobStatus } from "./maintenanceRelations";

export type BackupTarget = { targetId: string; settingsRevision: number };
export type DamengScheduleOptions = { compress: boolean; lowLoad: boolean; fileVersion?: number; compressionLevel?: number };
export type DamengExportOptions = {
  dmOptions?: DamengScheduleOptions;
  structureOnly?: boolean;
  includeTables?: string[];
  excludeTables?: string[];
  rowFilter?: { column: string; operator: string; type?: "NUMBER" | "TEXT"; value?: string };
  volumeSize?: string;
  encryptionAlgorithm?: string;
};
export type BackupExportState = "ACCEPTED" | "EXPORTED" | "FAILED" | "UNCONFIRMED";
export type BackupExportResult = { attemptId: string; exportState: BackupExportState };
export type BackupPlan = { revision: number; enabled: boolean; zone: string; time: string; retentionCopies?: number; dmOptions?: DamengScheduleOptions };
export type BackupUpdate = Omit<BackupPlan, "revision"> & { expectedRevision: number };
type BackupType = { databaseType?: "MYSQL"; artifactFormat?: "ZIP" };
type BackupArtifact = BackupType & { attemptId: string; artifactToken: string };
export type BackupIntent = { operation: "plan-read" | "history" }
  | { operation: "plan-update"; update: BackupUpdate }
  | { operation: "artifact-delete"; artifact: BackupArtifact }
  | { operation: "export-start"; options: DamengExportOptions }
  | { operation: "export-status"; export: { attemptId: string } };
export type BackupOperation = BackupIntent["operation"] | "artifact-download";
export type BackupDownload = BackupTarget & { operation: "artifact-download"; requestKey: string; windowId: string;
  artifact: BackupArtifact & { sizeBytes: number } };
export type BackupSubmission = BackupTarget & { requestKey: string; windowId: string } & BackupIntent;

const failureReasons = [
  "SCHEDULE_CLAIM_UNCONFIRMED", "DEXP_SETUP_FAILED", "DEXP_START_FAILED", "DEXP_TIMEOUT", "DEXP_INTERRUPTED",
  "DEXP_STDIN_CLOSE_FAILED", "DEXP_EXIT_NONZERO", "ARTIFACT_MISSING_OR_EMPTY",
] as const;
type LegacyFailure = typeof failureReasons[number];
type MySqlFailure<T> = T extends `DEXP_${infer Suffix}` ? `MYSQLDUMP_${Suffix}` : T;

type AttemptIdentity = BackupType & { attemptId: string; startedAt: string; finishedAt: string };
type ArtifactDetails = { artifactState: "AVAILABLE" | "DELETE_PENDING"; artifactToken: string }
  | { artifactState: "REMOVED"; artifactToken?: never }
  | { artifactState?: never; artifactToken?: never };
export type BackupArtifactAttempt = AttemptIdentity & { state: "ARTIFACT_UNVERIFIED"; reason: "DEXP_EXIT_ZERO" | "MYSQLDUMP_EXIT_ZERO"; sizeBytes: number } & ArtifactDetails;
export type BackupAttempt = BackupArtifactAttempt | (AttemptIdentity & {
  state: "FAILED"; reason: LegacyFailure | MySqlFailure<LegacyFailure>; sizeBytes?: never; artifactState?: never; artifactToken?: never;
});
export type BackupHistory = { attempts: BackupAttempt[]; limit: 30 };
type BackupResult = { plan: BackupPlan } | BackupHistory | { attemptId: string; removed: true } | BackupExportResult;
export type BackupJob = {
  taskId: string;
  status: RelationsJobStatus;
  outcome: "SUCCEEDED" | "FAILED_SAFE" | "UNKNOWN" | null;
  data: BackupResult | null;
  verifiedOutcome?: "SUCCEEDED";
  reason?: "SCOPE_MISMATCH" | "REVISION_CONFLICT" | "INVALID_ZONE" | "ARTIFACT_UNAVAILABLE" | "ARTIFACT_BUSY";
};

const identifier = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
export const backupExportIdentifier = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/;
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
      || typeof plan.zone !== "string" || !zoneId.test(plan.zone) || typeof plan.time !== "string" || !minute.test(plan.time)
      || (plan.retentionCopies !== undefined && (!Number.isInteger(plan.retentionCopies)
        || plan.retentionCopies < 0 || plan.retentionCopies > 365))) {
    throw invalid();
  }
  const { revision, enabled, zone, time, retentionCopies, dmOptions } = plan;
  if (dmOptions !== undefined) {
    if (!dmOptions || typeof dmOptions.compress !== "boolean" || typeof dmOptions.lowLoad !== "boolean"
        || (dmOptions.fileVersion !== undefined && (!Number.isInteger(dmOptions.fileVersion) || dmOptions.fileVersion < 1))
        || (dmOptions.compressionLevel !== undefined
          && (!dmOptions.compress || !Number.isInteger(dmOptions.compressionLevel)
            || dmOptions.compressionLevel < 0 || dmOptions.compressionLevel > 9))) throw invalid();
  }
  return { revision, enabled, zone, time, ...(retentionCopies === undefined ? {} : { retentionCopies }),
    ...(dmOptions === undefined ? {} : { dmOptions }) };
}

export function sameDamengOptions(first?: DamengScheduleOptions, second?: DamengScheduleOptions) {
  return first?.compress === second?.compress && first?.lowLoad === second?.lowLoad
    && first?.fileVersion === second?.fileVersion && first?.compressionLevel === second?.compressionLevel;
}

function readAttempt(attempt: BackupAttempt): BackupAttempt {
  if (!validId(attempt?.attemptId) || typeof attempt.startedAt !== "string" || typeof attempt.finishedAt !== "string"
      || !instant.test(attempt.startedAt) || !instant.test(attempt.finishedAt)) throw invalid();
  const { attemptId, state, reason, startedAt, finishedAt, sizeBytes, artifactState, artifactToken, databaseType, artifactFormat } = attempt;
  if (databaseType !== undefined && databaseType !== "MYSQL") throw invalid();
  if (artifactFormat !== undefined && (artifactFormat !== "ZIP" || databaseType !== undefined || state !== "ARTIFACT_UNVERIFIED")) throw invalid();
  const type: BackupType = databaseType ? { databaseType } : artifactFormat ? { artifactFormat } : {};
  const start = Date.parse(startedAt);
  const finish = Date.parse(finishedAt);
  if (!Number.isFinite(start) || !Number.isFinite(finish) || finish < start) throw invalid();
  if (state === "ARTIFACT_UNVERIFIED" && (databaseType ? reason === "MYSQLDUMP_EXIT_ZERO" : reason === "DEXP_EXIT_ZERO") && Number.isSafeInteger(sizeBytes) && sizeBytes > 0) {
    const entry = { attemptId, state, reason, startedAt, finishedAt, sizeBytes, ...type };
    if ((artifactState === "AVAILABLE" || artifactState === "DELETE_PENDING")
        && typeof artifactToken === "string" && fingerprint.test(artifactToken)) return { ...entry, artifactState, artifactToken };
    if (artifactState === "REMOVED" && artifactToken === undefined) return { ...entry, artifactState };
    if (artifactState === undefined && artifactToken === undefined) return entry;
  }
  const legacyReason = reason.replace(/^MYSQLDUMP_/, "DEXP_") as LegacyFailure;
  const matchesType = !legacyReason.startsWith("DEXP_") || reason.startsWith(databaseType ? "MYSQLDUMP_" : "DEXP_");
  if (state === "FAILED" && matchesType && failureReasons.includes(legacyReason) && sizeBytes === undefined
      && artifactState === undefined && artifactToken === undefined) {
    return { attemptId, state, reason, startedAt, finishedAt, ...type };
  }
  throw invalid();
}

function readHistory(history: BackupHistory): BackupHistory {
  if (history.limit !== 30 || !Array.isArray(history.attempts) || history.attempts.length > history.limit) throw invalid();
  const attempts = history.attempts.map(readAttempt);
  if (new Set(attempts.map(attempt => attempt.attemptId)).size !== attempts.length) throw invalid();
  return { attempts, limit: history.limit };
}

export function backupFilename(attemptId: string, databaseType?: "MYSQL", artifactFormat?: "ZIP") {
  return "backup-" + attemptId + (artifactFormat === "ZIP" ? ".zip" : databaseType === "MYSQL" ? ".sql" : ".dmp");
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
  await saveMaintenanceAttachment(response, size, backupFilename(input.artifact.attemptId, input.artifact.databaseType, input.artifact.artifactFormat), signal, progress, destination);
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
    if (verifiedOutcome !== undefined && (status !== "UNKNOWN" || (operation !== "plan-update" && operation !== "artifact-delete" && operation !== "export-start")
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
        if ((operation === "export-start" || operation === "export-status") && "exportState" in data
            && typeof data.attemptId === "string" && backupExportIdentifier.test(data.attemptId)
            && (operation === "export-start" ? data.attemptId === taskId && data.exportState === "ACCEPTED"
              : ["EXPORTED", "FAILED", "UNCONFIRMED"].includes(data.exportState)))
          return { taskId, status, outcome, data: { attemptId: data.attemptId, exportState: data.exportState } };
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
