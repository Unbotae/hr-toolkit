import { ConnectionError, fetchService } from "./transport";
import {browserWindowId,storedUnlockToken} from "../app/unlockSession";
import {browserScope,serviceUrl} from "../features/center/scope";
export type BootstrapState = {
  authenticated: boolean;
  mode?: "center" | "node";
  nodeName?: string;
  nodeHost?: string;
  initializationState: string;
  username?: string;
  csrfToken?: string;
};

export type HostDisk = {
  device: string;
  mountPoint: string;
  totalBytes: number;
  usableBytes: number;
};

export type HostSnapshot = {
  operatingSystem: string;
  operatingSystemVersion: string;
  architecture: string;
  hostname: string;
  cpuCores: number;
  memoryTotalBytes: number;
  memoryAvailableBytes: number;
  disks: HostDisk[];
};

export type InitializationProject = {
  applicationName: string | null;
  middlewareType: "TOMCAT" | "TONGWEB" | "BES" | "OTHER" | null;
  databaseType: "DM" | "MYSQL" | null;
  redisEnabled: boolean;
  interfaceEnabled: boolean;
};

export type InitializationPaths = {
  applicationLogDirectory?: string | null;
  tomcatHome?: string | null;
  tomcatStartupTimeoutSeconds?: number | null;
  frontendDirectory?: string | null;
  uploadDirectory: string;
  backupDirectory: string;
  packageDirectory: string;
  injectionDirectory: string;
  nginxReferencePath?: string | null;
  workDirectoriesVerified?: boolean;
  tomcatVerified?: boolean;
};

export type InitializationModuleKey = "WORKSPACE" | "DATABASE" | "REDIS" | "LOGS" | "MIDDLEWARE" | "FRONTEND" | "WAR" | "INTERFACE" | "INJECTION" | "FILES" | "TERMINAL" | "BACKUP";
export type InitializationModuleStatus = "UNVERIFIED" | "PASSED" | "FAILED" | "SKIPPED";
export type InitializationModule = {
  key: InitializationModuleKey;
  label: string;
  status: InitializationModuleStatus;
  message: string;
  detail: string | null;
  verifiedAt: string | null;
  features: string[];
};

export type InitializationView = {
  state: string;
  bindingVerified?: boolean;
  modules?: InitializationModule[];
  project: InitializationProject;
  applicationConfig: {
    path?: string | null;
    fingerprint?: string | null;
    selectedDatabaseId?: string | null;
    databaseType?: string | null;
    databaseHost?: string | null;
    databasePort?: number;
    databaseName?: string | null;
    databaseUsername?: string | null;
    redisHost?: string | null;
    redisPort?: number;
    redisDatabase?: number;
    redisPasswordConfigured?: boolean;
    logDirectory?: string | null;
  };
  paths: InitializationPaths;
  interfacePackage?: {
    jarPath?: string | null; configPath?: string | null; startCommand?: string | null;
    port?: number | null; healthUrl?: string | null; startupTimeoutSeconds?: number | null;
  } | null;
  backup?: {
    sshHostFingerprint?: string | null; sshHostKeyType?: string | null;
    host?: string | null; sshPort?: number | null; username?: string | null;
    installationDirectory?: string | null; dexpPath?: string | null; dimpPath?: string | null;
    remoteDirectory?: string | null; localDirectory?: string | null;
  } | null;
};

export type DatabaseCandidate = {
  id: string;
  type: string;
  host: string;
  port: number;
  database: string;
  username: string;
  passwordConfigured: boolean;
  sourcePath: string;
};

export type ApplicationDetection = {
  applicationName?: string | null;
  databases: DatabaseCandidate[];
  redis?: {
    host: string;
    port: number;
    database: number;
    passwordConfigured: boolean;
    sourcePath: string;
  } | null;
  logDirectory?: string | null;
  logSourcePath?: string | null;
  configFingerprint: string;
};

export type InitializationCompletion = {
  secondaryPassword: string;
  secondaryPasswordConfirmation: string;
  securityQuestion: string;
  securityAnswer: string;
  acceptUnavailable?: boolean;
};

export type UnlockGrant = {
  unlocked: true;
  unlockToken: string;
};

export type CapabilityDecision = {
  key: string;
  available: boolean;
  reasonCode: string;
  reason: string;
  lastVerifiedAt: string | null;
  dependencies: string[];
};

export type CapabilitySnapshot = Record<string, CapabilityDecision>;

export type MetricPoint = { timestamp: number; value: number };

export type ResourceMetrics = {
  range: "60s" | "10m" | "1h" | "24h";
  startAt: number;
  endAt: number;
  gapThresholdMillis: number;
  cpuCores: number;
  current: {
    timestamp: number;
    cpuPercent: number | null;
    memoryPercent: number | null;
    memoryUsedBytes: number | null;
    memoryTotalBytes: number | null;
    cpuError: string | null;
    memoryError: string | null;
  };
  cpuSeries: MetricPoint[];
  memorySeries: MetricPoint[];
  disks: Array<{
    id: string;
    device: string;
    mountPoint: string;
    totalBytes: number;
    usedBytes: number;
    usableBytes: number;
    usedPercent: number;
  }>;
  selectedDiskId: string | null;
  diskError: string | null;
  logUsage: { bytes: number | null; sampledAt: number | null; error: string | null };
  logSeries: MetricPoint[];
  historyError: string | null;
};

export type HostEnvironment = {
  collectedAt: string;
  system: {
    hostname: string | null;
    operatingSystem: string | null;
    operatingSystemVersion: string | null;
    kernelVersion: string | null;
    architecture: string | null;
    ipAddresses: string[];
    currentUser: string | null;
    error: string | null;
  };
  hardware: {
    cpuModel: string | null;
    cpuCores: number;
    memoryTotalBytes: number;
    disks: Array<{ device: string; mountPoint: string; totalBytes: number; usableBytes: number }>;
    error: string | null;
  };
  javaRuntime: {
    version: string | null;
    vendor: string | null;
    home: string | null;
    virtualMachine: string | null;
    inputArguments: string | null;
    error: string | null;
  };
  commands: Array<{ comment: string; command: string }>;
};

export type ApplicationComponents = {
  collectedAt: string;
  verifiedAt: string | null;
  application: {
    name: string | null;
    configPath: string | null;
    frontendDirectory: string | null;
    logDirectory: string | null;
  };
  middleware: {
    type: string;
    home: string | null;
    port: number | null;
    status: string;
    error: string | null;
  };
  database: {
    type: string | null;
    host: string | null;
    port: number;
    database: string | null;
    schema: string | null;
    username: string | null;
    status: string;
    version: string | null;
    error: string | null;
  };
  redis: {
    host: string | null;
    port: number;
    database: number;
    status: string;
    version: string | null;
    error: string | null;
  } | null;
  interfacePackage: {
    path: string | null;
    configPath: string | null;
    port: number | null;
    status: string;
    error: string | null;
  } | null;
  nginxReferencePath: string | null;
};

export type MiddlewareControlView = {
  catalina?: null | { action: "START" | "STOP" | "RESTART"; source: "WAR" | "MIDDLEWARE";
    state: string; startedAt: string; text: string; truncated?: boolean; logSource?: "CATALINA" | "JOURNAL"; unit?: string; notice?: string };
  collectedAt: string;
  tomcat: {
    available: boolean;
    home: string | null;
    status: string;
    port: number | null;
    user: string | null;
    error: string | null;
  };
  redis: {
    available: boolean;
    host: string | null;
    port: number;
    database: number;
    status: string;
    error: string | null;
    lastMessage: string | null;
  };
  operation: null | {
    id: string;
    action: "START" | "STOP" | "RESTART";
    status: "RUNNING" | "SUCCEEDED" | "FAILED";
    message: string;
    startedAt: string;
    finishedAt: string | null;
    stages: Array<{ key: string; status: string; message: string; updatedAt: string }>;
    log: string;
  };
};

export type NotificationTimelineEntry = {
  occurredAt: string;
  action: string;
  message: string;
};

export type NotificationEvent = {
  id: string;
  resourceKey: string;
  resourceLabel: string;
  severity: "REMINDER" | "WARNING";
  state: "ACTIVE_UNREAD" | "ACTIVE_READ" | "RESOLVED_UNREAD" | "RESOLVED_READ" | "HANDLED";
  currentPercent: number;
  reminderThreshold: number;
  warningThreshold: number;
  firstAt: string;
  lastChangedAt: string;
  timeline: NotificationTimelineEntry[];
};

export type NotificationView = {
  unreadCount: number;
  events: NotificationEvent[];
  storageError: string | null;
};

export type LogSource = {
  id: string;
  group: string;
  label: string;
  path: string;
  fileName: string;
  sizeBytes: number;
  modifiedAt: number;
  custom: boolean;
};

export type LogSourcesView = { sources: LogSource[]; polledAt: string };

export type LogChunk = {
  sourceId: string;
  fileName: string;
  content: string;
  startOffset: number;
  endOffset: number;
  fileSize: number;
  truncated: boolean;
  reset: boolean;
  resetReason: string | null;
  fileKey?: string | null;
};

export type HistoryLogFile = {
  id: string;
  group: string;
  type: string;
  fileName: string;
  path: string;
  logDate: string | null;
  segment: number | null;
  sizeBytes: number;
  modifiedAt: number;
  current: boolean;
};

export type HistoryLogChunk = {
  fileId: string;
  fileName: string;
  content: string;
  startOffset: number;
  startLineNumber: number;
  nextOffset: number;
  fileSize: number;
  hasPrevious: boolean;
  hasNext: boolean;
};

export type HistoryLogMatch = {
  found: boolean;
  offset: number;
  nextOffset: number;
  lineNumber: number;
  line: string | null;
};

export type LogSearchRequest = {
  type: string;
  dateFrom: string;
  dateTo: string;
  keyword: string;
  caseSensitive: boolean;
  exact: boolean;
};

export type LogSearchHit = {
  fileId: string;
  fileName: string;
  logDate: string | null;
  segment: number | null;
  lineNumber: number;
  offset: number;
  timestamp: string | null;
  line: string;
  before: string | null;
  after: string | null;
};

export type LogSearchView = {
  id: string;
  state: "RUNNING" | "STOPPING" | "STOPPED" | "COMPLETED" | "FAILED";
  scannedFiles: number;
  totalFiles: number;
  matches: LogSearchHit[];
  truncated: boolean;
  error: string | null;
  startedAt: number;
  finishedAt: number | null;
};

export type LogCleanupRule = { enabled: boolean; retentionDays: number; dailyTime: string };
export type LogCleanupFile = { fileName: string; path: string; sizeBytes: number; effectiveDate: string };
export type LogCleanupPreview = {
  scope: "app" | "tomcat";
  root: string;
  scannedFiles: number;
  skippedFiles: number;
  candidateBytes: number;
  candidates: LogCleanupFile[];
};
export type LogCleanupRun = {
  id: string;
  scope: "app" | "tomcat";
  trigger: "MANUAL" | "SCHEDULED";
  status: "SUCCEEDED" | "FAILED";
  startedAt: string;
  finishedAt: string;
  scannedFiles: number;
  deletedFiles: number;
  skippedFiles: number;
  failedFiles: number;
  releasedBytes: number;
  error: string | null;
};
export type LogCleanupView = {
  application: LogCleanupRule;
  tomcat: LogCleanupRule;
  applicationRoot: string | null;
  tomcatRoot: string | null;
  applicationNextRun: string | null;
  tomcatNextRun: string | null;
  recentRuns: LogCleanupRun[];
};

export type ExecutionStep = { name: string; status: string; occurredAt: string; message: string };
export type ExecutionArtifact = { name: string; type: string; location: string; sizeBytes: number; available: boolean };
export type ExecutionRecord = {
  id: string; startedAt: string; finishedAt: string; module: string; feature: string; operation: string;
  target: string; executor: string; result: "SUCCEEDED" | "FAILED" | "INTERRUPTED";
  durationMillis: number; summary: string; errorCategory: string | null;
  parameters: Record<string, string>; targetSnapshot: Record<string, string>; timeline: ExecutionStep[];
  relatedNotificationIds: string[]; artifacts: ExecutionArtifact[]; logAvailable: boolean; logBytes: number;
};
export type ExecutionRecordDetail = { record: ExecutionRecord; log: string };
export type ExecutionRecordFilters = {
  from?: string; to?: string; module?: string; operation?: string; result?: string;
  executor?: string; keyword?: string; page?: number; pageSize?: number;
};
export type ExecutionRecordPage = {
  records: ExecutionRecord[]; total: number; page: number; pageSize: number;
  modules: string[]; operations: string[]; executors: string[];
};

export type FileEntry = {
  name: string; path: string; type: "DIRECTORY" | "FILE" | "SYMLINK";
  sizeBytes: number; modifiedAt: string; permissions: string; readable: boolean; writable: boolean;
};
export type FileDirectory = { path: string; parent: string | null; entries: FileEntry[] };
export type FileSearchResult = {
  name: string; path: string; parent: string | null; type: "DIRECTORY" | "FILE";
  sizeBytes: number; modifiedAt: string;
};
export type FileSearch = {
  root: string; query: string; recursive: boolean; truncated: boolean;
  results: FileSearchResult[]; errors: string[];
};
export type FilePreview = { path: string; fileName: string; sizeBytes: number; encoding: string; content: string };
export type FileUpload = {
  id: string; fileName: string; targetPath: string; totalBytes: number; uploadedBytes: number;
  state: "UPLOADING" | "COMPLETED" | "CANCELED"; message: string;
};
export type TerminalTicket = { ticket: string; expiresAt: string };

export type DatabaseUpgradeGroup = { type: string; count: number; minDate: string | null; maxDate: string | null };
export type DatabaseUpgradeJob = {
  id: string; mode: "PREFLIGHT" | "EXECUTE"; status: "RUNNING" | "SUCCEEDED" | "FAILED";
  message: string; begin: string; end: string; startedAt: string; finishedAt: string | null;
  currentScript: string | null; errorCategory: "TOOL" | "SCRIPT" | null; log: string; strategy: string;
  candidateScripts: number; currentIndex: number; total: number; okCount: number; skippedCount: number;
  failedCount: number; failures: string[];
  stages: Array<{ key: string; status: string; message: string; updatedAt: string }>;
  fullLogAvailable: boolean; failureLogAvailable: boolean;
};
export type DatabaseUpgradeView = {
  sharedResult?: null | {nodeId:string;nodeName:string;id:string;mode:string;status:string;startedAt:string;finishedAt:string;okCount:number;skippedCount:number;failedCount:number;total:number};
  file: { present: boolean; valid: boolean; name: string; path: string; sizeBytes: number; sha256: string;
    uploadedAt: string | null; scriptCount: number; minDate: string | null; maxDate: string | null;
    groups: DatabaseUpgradeGroup[]; error: string | null };
  database: { bindingRevision: string; verified: boolean; type: string; host: string; port: number; database: string; username: string };
  job: DatabaseUpgradeJob | null;
  polledAt: string;
};
export type DatabaseUpgradeUpload = {
  id: string; state: "UPLOADING" | "CANCELED"; message: string; uploadedBytes: number; totalBytes: number;
};

export type DatabaseTerminalColumn = { index: number; name: string; type: string };
export type DatabaseTerminalResult = {
  id: string; status: "SUCCEEDED" | "FAILED"; message: string; sql: string; statementIndex: number;
  statementCount: number; errorState: string | null; errorCode: number; updateCount: number; page: number;
  pageSize: number; hasMore: boolean; canceled: boolean; durationMillis: number; startedAt: string;
  finishedAt: string; columns: DatabaseTerminalColumn[]; rows: Array<Array<unknown>>;
};
export type DatabaseTerminalView = {
  connection: { connected: boolean; configured: boolean; autoCommit: boolean; transactionDirty: boolean;
    executing: boolean; type: string; host: string; port: number; database: string; mode: string;
    connectedAt: string | null; error: string | null };
  result: DatabaseTerminalResult | null;
  polledAt: string;
};
export type DatabaseObjectTree = {
  schema: string; polledAt: string; groups: Array<{ key: string; label: string; error: string | null;
    items: Array<{ kind: string; name: string; previewSql: string | null; exportSql?: string | null }> }>;
};

export type DatabaseBackupView = {
  ownerNodeId?: string | null; ownerNodeName?: string | null;
  available: boolean; configured: boolean; running: boolean; unavailableReason: string | null;
  database: string; schema: string; databaseHost: string; databasePort: number; databaseUsername: string; polledAt: string;
  settings: { sshHostFingerprint?:string;sshHostKeyType?:string;installationDirectory?:string; schedulePublicationId?:string|null;scheduleStopPending?:boolean; scheduleTargetId?:string; verified: boolean; host: string; sshPort: number; username: string; dexpPath: string;
    remoteDirectory: string; localDirectory: string; verifiedAt: string | null; scheduleEnabled: boolean;
    cycle: string; weekday: number; hour: number; retentionCopies: number; retentionDays: number;
    fileVersion: string; nextRunAt: string | null; lastRunAt: string | null };
  activeJob: null | { id: string; kind: string; status: string; message: string; startedAt: string;
    finishedAt: string | null; log?: string; stages: Array<{ key: string; label: string; status: string; message: string; updatedAt: string }> };
  records: Array<{ id: string; kind: string; status: string; fileName: string; filePath: string;
    logPath: string; sizeBytes: number; fileAvailable?: boolean; startedAt: string; finishedAt: string | null; message: string; command: string }>;
};

export type DatabaseBackupVerification = {
  sshHostFingerprint?:string;sshHostKeyType?:string;
  host: string; sshPort: number; username: string; password: string; installationDirectory?: string; dexpPath?: string; dimpPath?: string;
  remoteDirectory: string; localDirectory: string;
};
export type ManualSchemaBackupInput = {
  databaseHost: string; databasePort: number; databaseUsername: string; databasePassword: string;
  schema: string; fileName: string; localDirectory: string; remoteDirectory: string; fileVersion: string;
};

export type PackageKind = "FRONTEND" | "WAR" | "INTERFACE" | "INJECT";
export type PackageUpgradeView = {
  activeUpload?: (PackageUpload & { kind: PackageKind; name: string }) | null;
  packages: Record<PackageKind, { kind: PackageKind; label: string; available: boolean; currentPath: string;
    currentVersion: string; versionSource: string; uploadedName: string | null; uploadedVersion: string | null;
    uploadedAt: string | null; uploadedValid: boolean; uploadedRevision?: string; error: string | null }>;
  activeJob: null | { id: string; kind: PackageKind; operation: string; status: string; message: string;
    log: string; startedAt: string; finishedAt: string | null;
    stages: Array<{ key: string; label: string; status: string; message: string; updatedAt: string }> };
  records: Array<{ id: string; kind: PackageKind; operation: string; status: string; version: string;
    batchId?: string; applicationName?: string; packageName?: string; warning?: string; sha256?: string; baselineRecordId?: string; recoveryOf?: string; warReplaced?: boolean;
    targetPath?: string; downloadable?: boolean; packagePath: string | null; logPath: string; sizeBytes: number; startedAt: string; finishedAt: string | null;
    message: string }>;
  interfaceSettings: { enabled: boolean; verified: boolean; jarPath: string; configPath: string;
    startCommand: string; port: number | null; healthUrl: string; startupTimeoutSeconds?: number };
  polledAt: string;
};
export type PackageUpload = { id: string; state: string; message: string; uploadedBytes: number; totalBytes: number };
export type InterfacePackageSettings = { enabled: boolean; jarPath: string; configPath: string; startCommand: string;
  port: number | null; healthUrl: string; startupTimeoutSeconds?: number };

export type PlatformSettingsView = {
  thresholds: { cpuReminder: number; cpuWarning: number; memoryReminder: number; memoryWarning: number;
    diskReminder: number; diskWarning: number };
  retention: { executionRecordDays: number; notificationDays: number };
};

export type ConfigurationDriftView = {
  backupStopPending?:boolean;
  status: "UNCHECKED" | "MATCHED" | "CHANGED" | "UNAVAILABLE";
  checkedAt: string | null;
  applicationConfigPath: string | null;
  components: Array<{ key: "DATABASE" | "REDIS" | "LOGS"; label: string;
    status: "UNCHECKED" | "MATCHED" | "CHANGED" | "UNAVAILABLE" | "NOT_APPLICABLE";
    message: string; savedSummary: string; currentSummary: string }>;
};

type ApiErrorBody = { error?: { code?: string; message?: string } };
export const SESSION_EXPIRED_EVENT = "hr-toolkit:session-expired";

function notifyExpiredSession(status: number, body: ApiErrorBody) {
  if (status === 401 && body.error?.code === "AUTH_REQUIRED") window.dispatchEvent(new Event(SESSION_EXPIRED_EVENT));
}

const apiUrl = serviceUrl;

export function terminalWebSocketUrl(ticket: string, columns: number, rows: number) {
  const url = new URL(`api/terminal/ws?ticket=${encodeURIComponent(ticket)}&columns=${columns}&rows=${rows}`,
    new URL(document.baseURI));
  url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
  return url.toString();
}

function nodeGrantHeaders(path:string):Record<string,string> {
  if(!browserScope().nodeId || !/^api\/(middleware|packages|database|settings)(?:[/?]|$)/.test(path)) return {};
  const token=storedUnlockToken();return token?{"X-Browser-Window-Id":browserWindowId(),"X-Unlock-Token":token}:{};
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetchService(apiUrl(path), {
    credentials: "same-origin",
    ...init,
    headers: {
      Accept: "application/json",
      ...nodeGrantHeaders(path),
      ...(init?.body ? { "Content-Type": "application/json; charset=UTF-8" } : {}),
      ...init?.headers,
    },
  });
  if (!response.ok) {
    let message = "请求失败";
    let code: string | undefined;
    try {
      const body = await response.json() as ApiErrorBody;
      notifyExpiredSession(response.status, body);
      message = body.error?.message || message;
      code = body.error?.code;
    } catch {
      // Keep a stable message when the server response is not JSON.
    }
    throw Object.assign(new Error(message), {status: response.status, code});
  }
  if (response.status === 204) return undefined as T;
  return response.json() as Promise<T>;
}

async function packageUploadRequest<T>(path: string, init: RequestInit, timeoutMs: number,
                                       timeoutMessage = "上传请求超时，请重新上传程序包"): Promise<T> {
  const controller = new AbortController();
  const abort = () => controller.abort();
  const signal = init.signal;
  signal?.addEventListener("abort", abort, { once: true });
  if (signal?.aborted) abort();
  let timedOut = false;
  const timer = window.setTimeout(() => {
    timedOut = true;
    controller.abort();
  }, timeoutMs);
  try { return await request<T>(path, { ...init, signal: controller.signal }); }
  catch (failure) {
    if (timedOut) throw new Error(timeoutMessage);
    throw failure;
  } finally {
    window.clearTimeout(timer);
    signal?.removeEventListener("abort", abort);
  }
}

export type DownloadOptions = {
  signal?: AbortSignal;
  onProgress?: (received: number, total?: number) => void;
};

async function requestBlob(path: string, init?: RequestInit, download?: DownloadOptions): Promise<Blob> {
  const response = await fetchService(apiUrl(path), { credentials: "same-origin", ...init, ...(download?.signal ? { signal: download.signal } : {}),
    headers: { Accept: "application/octet-stream", ...nodeGrantHeaders(path), ...init?.headers } });
  if (!response.ok) {
    let message = "下载失败";
    try {
      const body = await response.json() as ApiErrorBody;
      notifyExpiredSession(response.status, body);
      message = body.error?.message || message;
    } catch {
      // Preserve the stable download message for non-JSON server responses.
    }
    throw new Error(message);
  }
  return response.blob(download?.onProgress);
}

function riskHeaders(csrfToken: string, windowId: string, unlockToken: string) {
  return { "X-CSRF-Token": csrfToken, "X-Browser-Window-Id": windowId, "X-Unlock-Token": unlockToken };
}

export type SqlDebugNode={id:string;parentId:string|null;kind:string;name:string;sql:string;level:number;count:number;durationMs:number;parameters:string;returnValue:string;outputParameters:string;affectedRows:string;errors:string[];relationship?:string};
export type SqlDebugRow={id:string;time:string;session:string;sql:string;durationMs:number;result:string;parameters:string;nestedSql:(string|null)[];nodes?:SqlDebugNode[];errors?:string[]};
export type DatabaseRelationsOptions={depth?:number;refresh?:boolean;candidates?:boolean;analysis?:'update'|'references'};
export type DatabaseRelationsView={schema:string;query:string;bindingId?:string;rootId?:string|null;analysis?:'update'|'references';startOperation?:string;snapshotAt?:string;cached?:boolean;coverage?:{objects:number;columns:number;sources:number;sourceCharacters:number;sourceComplete:boolean;nativeComplete:boolean;unmappedSources?:number};nodes:{id:string;name:string;type:string;distance?:number;stage?:string;operation?:string;operations?:string[];columns?:string[]}[];edges:{source:string;target:string;kind:string;evidence:string;code:string;line:number;confidence:string;distance?:number;triggerEvent?:string;triggerStatus?:string;triggerTiming?:string;operation?:string;columns?:string[];predicate?:string;assignments?:Record<string,string>;parameterBindings?:Record<string,string>;arguments?:string[];condition?:string}[];warnings:string[];truncated:boolean};
export type SqlDebugView={running:boolean;database:string;username:string;startedAt:string|null;message:string|null;total:number;rows:SqlDebugRow[];coverage?:string[];failed?:boolean};

function operationHeaders(csrfToken: string, settingsMode: boolean, windowId?: string, unlockToken?: string) {
  return settingsMode ? riskHeaders(csrfToken, windowId ?? "", unlockToken ?? "") : { "X-CSRF-Token": csrfToken };
}

export const api = {
  bootstrap: () => request<BootstrapState>("api/bootstrap"),
  logout: async (csrfToken: string) => {
    try {
      await request<void>("api/auth/logout", { method: "POST", headers: { "X-CSRF-Token": csrfToken }, body: JSON.stringify({}) });
    } catch (error) {
      if (error instanceof Error && "status" in error && error.status === 401 &&
          "code" in error && error.code === "AUTH_REQUIRED") return;
      if (error instanceof ConnectionError) throw new Error("未能确认退出，请检查网络或主控连接后重试");
      throw error;
    }
  },
  capabilities: () => request<CapabilitySnapshot>("api/capabilities"),
  resourceMetrics: (range: ResourceMetrics["range"]) =>
    request<ResourceMetrics>(`api/metrics?range=${encodeURIComponent(range)}`),
  refreshResourceMetrics: (csrfToken: string) => request<void>("api/metrics/refresh", {
    method: "POST",
    headers: { "X-CSRF-Token": csrfToken },
    body: JSON.stringify({}),
  }),
  hostEnvironment: () => request<HostEnvironment>("api/host/environment"),
  refreshHostEnvironment: (csrfToken: string) => request<HostEnvironment>("api/host/environment/refresh", {
    method: "POST",
    headers: { "X-CSRF-Token": csrfToken },
    body: JSON.stringify({}),
  }),
  applicationComponents: () => request<ApplicationComponents>("api/components"),
  refreshApplicationComponents: (csrfToken: string) => request<ApplicationComponents>("api/components/refresh", {
    method: "POST",
    headers: { "X-CSRF-Token": csrfToken },
    body: JSON.stringify({}),
  }),
  middlewareStatus: (polling = false) => request<MiddlewareControlView>("api/middleware" + (polling ? "?poll=1" : "")),
  browseFiles: (path?: string) => request<FileDirectory>(`api/files${path ? `?path=${encodeURIComponent(path)}` : ""}`),
  searchFiles: (path: string, query: string, recursive: boolean) => request<FileSearch>(
    `api/files/search?path=${encodeURIComponent(path)}&query=${encodeURIComponent(query)}&recursive=${recursive}`),
  previewFile: (path: string, encoding?: string) => request<FilePreview>(
    `api/files/preview?path=${encodeURIComponent(path)}${encoding ? `&encoding=${encodeURIComponent(encoding)}` : ""}`),
  renameFile: (path: string, newName: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<FileEntry>("api/files/rename", { method: "POST", headers: riskHeaders(csrfToken, windowId, unlockToken),
      body: JSON.stringify({ path, newName }) }),
  beginFileUpload: (directory: string, name: string, size: number, overwrite: boolean,
                    csrfToken: string, windowId: string, unlockToken: string) =>
    request<FileUpload>("api/files/upload/init", { method: "POST", headers: riskHeaders(csrfToken, windowId, unlockToken),
      body: JSON.stringify({ directory, name, size, overwrite }) }),
  appendFileUpload: (id: string, offset: number, chunk: Blob, csrfToken: string, windowId: string, unlockToken: string) =>
    request<FileUpload>(`api/files/upload/${encodeURIComponent(id)}/chunk?offset=${offset}`, { method: "POST",
      headers: { ...riskHeaders(csrfToken, windowId, unlockToken), "Content-Type": "application/octet-stream" }, body: chunk }),
  completeFileUpload: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<FileUpload>(`api/files/upload/${encodeURIComponent(id)}/complete`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  cancelFileUpload: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<FileUpload>(`api/files/upload/${encodeURIComponent(id)}/cancel`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  downloadFile: (path: string, csrfToken: string, windowId: string, unlockToken: string) =>
    requestBlob(`api/files/download?path=${encodeURIComponent(path)}`,
      { headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  terminalTicket: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<TerminalTicket>("api/terminal/ticket", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  databaseUpgrade: () => request<DatabaseUpgradeView>("api/database/upgrade"),
  beginDatabaseUpgradeUpload: (name: string, size: number, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseUpgradeUpload>("api/database/upgrade/upload/init", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ name, size }) }),
  appendDatabaseUpgradeUpload: (id: string, offset: number, chunk: Blob, csrfToken: string,
                                windowId: string, unlockToken: string) =>
    request<DatabaseUpgradeUpload>(`api/database/upgrade/upload/${encodeURIComponent(id)}/chunk?offset=${offset}`, {
      method: "POST", headers: { ...riskHeaders(csrfToken, windowId, unlockToken),
        "Content-Type": "application/octet-stream" }, body: chunk,
    }),
  completeDatabaseUpgradeUpload: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseUpgradeView>(`api/database/upgrade/upload/${encodeURIComponent(id)}/complete`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  cancelDatabaseUpgradeUpload: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseUpgradeUpload>(`api/database/upgrade/upload/${encodeURIComponent(id)}/cancel`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  removeDatabaseUpgradeFile: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseUpgradeView>("api/database/upgrade/file", { method: "DELETE",
      headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  startDatabaseUpgrade: (mode: "PREFLIGHT" | "EXECUTE", begin: string, end: string,
                         csrfToken: string, windowId: string, unlockToken: string, intentId: string, bindingRevision: string) =>
    request<DatabaseUpgradeView>("api/database/upgrade/start", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ mode, begin: begin || null, end: end || null, intentId, bindingRevision }) }),
  downloadDatabaseUpgradeLog: (id: string) => requestBlob(`api/database/upgrade/jobs/${encodeURIComponent(id)}/log`),
  downloadDatabaseUpgradeFailures: (id: string) => requestBlob(`api/database/upgrade/jobs/${encodeURIComponent(id)}/failures`),
  databaseTerminalStatus: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseTerminalView>("api/database/terminal", { headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  databaseRelationSource: (csrfToken:string,windowId:string,unlockToken:string,objectId:string) =>
    request<{bindingId:string;source:string;truncated:boolean}>(`api/database/relations?${new URLSearchParams({analysis:"source",query:objectId})}`, {headers:riskHeaders(csrfToken,windowId,unlockToken)}),
  databaseRelationsContext: (csrfToken:string,windowId:string,unlockToken:string) => request<{schema:string;bindingId:string;databaseType?:string}>("api/database/relations?query=",{headers:riskHeaders(csrfToken,windowId,unlockToken)}),
  databaseRelations: (csrfToken:string,windowId:string,unlockToken:string,query:string,direction:string="both",options:DatabaseRelationsOptions={}) => request<DatabaseRelationsView>(`api/database/relations?${new URLSearchParams({query,direction,depth:String(options.depth??(options.analysis==='update'?4:1)),refresh:String(options.refresh??false),candidates:String(options.candidates??true),...(options.analysis?{analysis:options.analysis}:{})})}`,{headers:riskHeaders(csrfToken,windowId,unlockToken)}),
  sqlDebug: (csrfToken:string,windowId:string,unlockToken:string,action?:"start"|"stop") => request<SqlDebugView>("api/database/debug",{method:action?"POST":"GET",headers:riskHeaders(csrfToken,windowId,unlockToken),...(action?{body:JSON.stringify({action})}:{})}),
  connectDatabaseTerminal: (temporary: boolean, username: string, password: string, csrfToken: string,
                            windowId: string, unlockToken: string) =>
    request<DatabaseTerminalView>("api/database/terminal/connect", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ temporary, username, password }) }),
  disconnectDatabaseTerminal: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseTerminalView>("api/database/terminal/disconnect", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  databaseObjects: (query: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseObjectTree>(`api/database/terminal/objects?q=${encodeURIComponent(query)}`,
      { headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  databaseObjectDefinition: (kind: string, name: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<{ definition: string }>(`api/database/terminal/definition?kind=${encodeURIComponent(kind)}&name=${encodeURIComponent(name)}`,
      { headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  executeDatabaseSql: (sql: string, pageSize: number, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseTerminalView>("api/database/terminal/execute", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ sql, pageSize }) }),
  databaseResultPage: (resultId: string, page: number, csrfToken: string, windowId: string, unlockToken: string, pageSize?: number) =>
    request<DatabaseTerminalView>(`api/database/terminal/results/${encodeURIComponent(resultId)}?page=${page}${pageSize === undefined ? "" : `&pageSize=${pageSize}`}`,
      { headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  exportDatabaseQuery: (sql: string, name: string, csrfToken: string, windowId: string, unlockToken: string) =>
    requestBlob("api/database/terminal/export", { method: "POST",
      headers: { ...riskHeaders(csrfToken, windowId, unlockToken), "Content-Type": "application/json; charset=UTF-8" },
      body: JSON.stringify({ sql, name }) }),
  cancelDatabaseSql: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseTerminalView>("api/database/terminal/cancel", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  setDatabaseAutoCommit: (autoCommit: boolean, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseTerminalView>("api/database/terminal/transaction", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ autoCommit }) }),
  commitDatabaseTransaction: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseTerminalView>("api/database/terminal/commit", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  rollbackDatabaseTransaction: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseTerminalView>("api/database/terminal/rollback", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  automaticBackupHistory:()=>request<{records:DatabaseBackupView["records"];limited:boolean;activeMarker:boolean}>("api/database/backup/automatic-records"),
  automaticBackupArtifact:(id:string,log:boolean,csrf:string,window:string,token:string, download?: DownloadOptions)=>requestBlob("api/database/backup/automatic-records/"+encodeURIComponent(id)+(log?"/log":"/dmp"),{headers:riskHeaders(csrf,window,token)},download),
  databaseBackupSchedule: () => request<DatabaseBackupView>("api/database/backup/schedule"),
  databaseBackup: () => request<DatabaseBackupView>("api/database/backup"),
  backupFingerprint: (scope:"init"|"settings"|"backup",input:Pick<DatabaseBackupVerification,"host"|"sshPort"|"sshHostKeyType">,csrf:string,window:string,token:string) =>
    request<{sshHostFingerprint:string;sshHostKeyType:string}>((scope==="init"?"api/init/modules/BACKUP":scope==="settings"?"api/settings/initialization/modules/BACKUP":"api/database/backup")+"/fingerprint",{method:"POST",headers:operationHeaders(csrf,scope!=="init",window,token),body:JSON.stringify(input)}),
  verifyDatabaseBackup: (input: DatabaseBackupVerification, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>("api/database/backup/verify", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  startSchemaBackup: (input: ManualSchemaBackupInput, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>("api/database/backup/schema", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  startTableBackup: (table: string, fileVersion: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>("api/database/backup/table", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ table, fileVersion }) }),
  saveDatabaseBackupSchedule: (input: { previousPublicationId?:string|null;publicationId?:string;targetId?:string; enabled: boolean; cycle: string; weekday: number; hour: number;
    retentionCopies: number; retentionDays: number; fileVersion: string }, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>("api/database/backup/schedule", { method: "PUT",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  restoreTableBackup: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>(`api/database/backup/records/${encodeURIComponent(id)}/restore`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  deleteDatabaseBackup: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>(`api/database/backup/records/${encodeURIComponent(id)}`, { method: "DELETE",
      headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  downloadDatabaseBackup: (id: string, csrfToken: string, windowId: string, unlockToken: string, download?: DownloadOptions) =>
    requestBlob(`api/database/backup/records/${encodeURIComponent(id)}/dmp`,
      { headers: riskHeaders(csrfToken, windowId, unlockToken) }, download),
  downloadDatabaseBackupLog: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    requestBlob(`api/database/backup/records/${encodeURIComponent(id)}/log`,
      { headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  packageUpgrade: () => packageUploadRequest<PackageUpgradeView>("api/packages", {}, 10_000, "程序包状态读取超时，请刷新重试"),
  platformSettings: () => request<PlatformSettingsView>("api/settings/platform"),
  configurationDrift: () => request<ConfigurationDriftView>("api/settings/configuration"),
  checkConfigurationDrift: (csrfToken: string) => request<ConfigurationDriftView>("api/settings/configuration/check", {
    method: "POST", headers: { "X-CSRF-Token": csrfToken }, body: JSON.stringify({}),
  }),
  revalidateConfiguration: (csrfToken: string, windowId: string, unlockToken: string, component?:ConfigurationDriftView["components"][number]["key"]) =>
    request<ConfigurationDriftView>("api/settings/configuration/revalidate", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(component?{component}:{}) }),
  saveResourceThresholds: (input: PlatformSettingsView["thresholds"], csrfToken: string,
                           windowId: string, unlockToken: string) =>
    request<PlatformSettingsView>("api/settings/thresholds", { method: "PUT",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  saveRetentionSettings: (input: PlatformSettingsView["retention"], csrfToken: string,
                          windowId: string, unlockToken: string) =>
    request<PlatformSettingsView>("api/settings/retention", { method: "PUT",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  saveInterfacePackageSettings: (input: InterfacePackageSettings, csrfToken: string, windowId: string, unlockToken: string) =>
    request<PackageUpgradeView>("api/packages/interface/settings", { method: "PUT",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  beginPackageUpload: (kind: PackageKind, name: string, size: number, csrfToken: string, windowId: string, unlockToken: string,
                       options?: { signal?: AbortSignal; uploadId?: string }) =>
    packageUploadRequest<PackageUpload>("api/packages/upload/init", { method: "POST", headers: riskHeaders(csrfToken, windowId, unlockToken),
      body: JSON.stringify({ kind, name, size, uploadId: options?.uploadId }), signal: options?.signal }, 30_000),
  appendPackageUpload: (kind: PackageKind, id: string, offset: number, chunk: Blob, csrfToken: string, windowId: string, unlockToken: string,
                        signal?: AbortSignal) =>
    packageUploadRequest<PackageUpload>(`api/packages/upload/${encodeURIComponent(id)}/chunk?kind=${kind}&offset=${offset}`, { method: "POST",
      headers: { ...riskHeaders(csrfToken, windowId, unlockToken), "Content-Type": "application/octet-stream" }, body: chunk, signal }, 60_000),
  completePackageUpload: (kind: PackageKind, id: string, csrfToken: string, windowId: string, unlockToken: string, signal?: AbortSignal) =>
    packageUploadRequest<PackageUpgradeView>(`api/packages/upload/${encodeURIComponent(id)}/complete?kind=${kind}`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ awaitAcknowledgement: true }), signal }, 120_000),
  acknowledgePackageUpload: (kind: PackageKind, id: string, csrfToken: string, windowId: string, unlockToken: string, signal?: AbortSignal) =>
    packageUploadRequest<PackageUpgradeView>(`api/packages/upload/${encodeURIComponent(id)}/acknowledge?kind=${kind}`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}), signal }, 30_000),
  cancelPackageUpload: (kind: PackageKind, id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    packageUploadRequest<PackageUpload>(`api/packages/upload/${encodeURIComponent(id)}/cancel?kind=${kind}`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}), keepalive: true }, 10_000),
  startPackageUpgrade: (kind: PackageKind, clearRedis: boolean, csrfToken: string, windowId: string, unlockToken: string, requestId?: string, uploadRevision?: string) =>
    request<PackageUpgradeView>(`api/packages/${kind}/start`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ clearRedis, requestId, uploadRevision }) }),
  rollbackPackage: (id: string, kind: PackageKind, csrfToken: string, windowId: string, unlockToken: string, requestId?: string) =>
    request<PackageUpgradeView>(`api/packages/records/${encodeURIComponent(id)}/rollback`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ kind, requestId }) }),
  recoverPackage: (kind:PackageKind, id: string, action: string, csrfToken: string, windowId: string, unlockToken: string, requestId: string) =>
    request<PackageUpgradeView>(`api/packages/records/${encodeURIComponent(id)}/recover`, {method:"POST",
      headers:riskHeaders(csrfToken,windowId,unlockToken),body:JSON.stringify({kind,action,requestId})}),
  downloadPackageVersion: (id: string, kind: PackageKind, csrfToken: string, windowId: string, unlockToken: string) =>
    requestBlob(`api/packages/records/${encodeURIComponent(id)}/file?kind=${kind}`, { headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  downloadPackageLog: (id: string, windowId = "", unlockToken = "") => requestBlob(`api/packages/records/${encodeURIComponent(id)}/log`,
    {headers:{"X-Browser-Window-Id":windowId,"X-Unlock-Token":unlockToken}}),
  downloadInjectedWar: (csrfToken: string, windowId: string, unlockToken: string) =>
    requestBlob("api/packages/injected/download", { headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  operateTomcat: (action: "start" | "stop" | "restart", csrfToken: string,
                  windowId: string, unlockToken: string) =>
    request<MiddlewareControlView>(`api/middleware/tomcat/${action}`, {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken, "X-Browser-Window-Id": windowId, "X-Unlock-Token": unlockToken },
      body: JSON.stringify({}),
    }),
  flushRedis: (csrfToken: string, windowId: string, unlockToken: string, confirmed: boolean) =>
    request<MiddlewareControlView>("api/middleware/redis/flush", {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken, "X-Browser-Window-Id": windowId, "X-Unlock-Token": unlockToken },
      body: JSON.stringify({ confirmed }),
    }),
  notifications: () => request<NotificationView>("api/notifications"),
  logSources: () => request<LogSourcesView>("api/logs/sources"),
  logChunk: (sourceId: string, offset: number, fileKey?: string) =>
    request<LogChunk>(`api/logs/chunk?sourceId=${encodeURIComponent(sourceId)}&offset=${offset}`
      + (fileKey ? `&fileKey=${encodeURIComponent(fileKey)}` : "")),
  validateCustomLog: (path: string, csrfToken: string) => request<LogSource>("api/logs/custom/validate", {
    method: "POST",
    headers: { "X-CSRF-Token": csrfToken },
    body: JSON.stringify({ path }),
  }),
  downloadRecentLog: (sourceId: string, lines = 200) =>
    requestBlob(`api/logs/recent?sourceId=${encodeURIComponent(sourceId)}&lines=${lines}`),
  historyLogFiles: () => request<{ files: HistoryLogFile[]; polledAt: string }>("api/logs/history/files"),
  historyLogChunk: (fileId: string, offset: number) =>
    request<HistoryLogChunk>(`api/logs/history/chunk?fileId=${encodeURIComponent(fileId)}&offset=${offset}`),
  findHistoryLog: (fileId: string, query: string, fromOffset: number, forward: boolean, caseSensitive: boolean) =>
    request<HistoryLogMatch>(`api/logs/history/find?fileId=${encodeURIComponent(fileId)}&query=${encodeURIComponent(query)}&fromOffset=${fromOffset}&direction=${forward ? "next" : "previous"}&caseSensitive=${caseSensitive}`),
  jumpHistoryLogTime: (fileId: string, target: string) =>
    request<{ offset: number }>(`api/logs/history/time?fileId=${encodeURIComponent(fileId)}&target=${encodeURIComponent(target)}`),
  downloadHistoryLog: (fileId: string) =>
    requestBlob(`api/logs/history/download?fileId=${encodeURIComponent(fileId)}`),
  startLogSearch: (search: LogSearchRequest, csrfToken: string) => request<LogSearchView>("api/logs/search", {
    method: "POST",
    headers: { "X-CSRF-Token": csrfToken },
    body: JSON.stringify(search),
  }),
  logSearchView: (id: string) => request<LogSearchView>(`api/logs/search/${encodeURIComponent(id)}`),
  stopLogSearch: (id: string, csrfToken: string) => request<LogSearchView>(`api/logs/search/${encodeURIComponent(id)}/stop`, {
    method: "POST",
    headers: { "X-CSRF-Token": csrfToken },
    body: JSON.stringify({}),
  }),
  logCleanup: () => request<LogCleanupView>("api/logs/cleanup"),
  previewLogCleanup: (scope: "app" | "tomcat", retentionDays: number, csrfToken: string) =>
    request<LogCleanupPreview>(`api/logs/cleanup/${scope}/preview`, {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify({ retentionDays }),
    }),
  saveLogCleanup: (scope: "app" | "tomcat", rule: LogCleanupRule, csrfToken: string,
                   windowId: string, unlockToken: string) =>
    request<LogCleanupView>(`api/logs/cleanup/${scope}/rule`, {
      method: "PUT",
      headers: { "X-CSRF-Token": csrfToken, "X-Browser-Window-Id": windowId, "X-Unlock-Token": unlockToken },
      body: JSON.stringify(rule),
    }),
  runLogCleanup: (scope: "app" | "tomcat", retentionDays: number, csrfToken: string,
                  windowId: string, unlockToken: string, confirmed: boolean) =>
    request<LogCleanupRun>(`api/logs/cleanup/${scope}/run`, {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken, "X-Browser-Window-Id": windowId, "X-Unlock-Token": unlockToken },
      body: JSON.stringify({ retentionDays, confirmed }),
    }),
  executionRecords: (filters: ExecutionRecordFilters) =>
    request<ExecutionRecordPage>(`api/records?${queryString(filters)}`),
  executionRecord: (id: string) => request<ExecutionRecordDetail>(`api/records/${encodeURIComponent(id)}`),
  downloadExecutionRecordLog: (id: string) => requestBlob(`api/records/${encodeURIComponent(id)}/log`),
  exportExecutionRecords: (filters: ExecutionRecordFilters) =>
    requestBlob(`api/records/export?${queryString(filters)}`),
  markAllNotificationsRead: (csrfToken: string) => request<NotificationView>("api/notifications/read-all", {
    method: "POST",
    headers: { "X-CSRF-Token": csrfToken },
    body: JSON.stringify({}),
  }),
  markNotificationRead: (id: string, csrfToken: string) => request<NotificationView>(`api/notifications/${encodeURIComponent(id)}/read`, {
    method: "POST",
    headers: { "X-CSRF-Token": csrfToken },
    body: JSON.stringify({}),
  }),
  handleNotification: (id: string, csrfToken: string) => request<NotificationView>(`api/notifications/${encodeURIComponent(id)}/handle`, {
    method: "POST",
    headers: { "X-CSRF-Token": csrfToken },
    body: JSON.stringify({}),
  }),
  login: (username: string, password: string) => request<BootstrapState>("api/auth/login", {
    method: "POST",
    body: JSON.stringify({ username, password }),
  }),
  loginRecoveryQuestion: (username: string) => request<{ question: string }>("api/auth/recovery/question", {
    method: "POST",
    body: JSON.stringify({ username }),
  }),
  verifyLoginRecovery: (username: string, answer: string) => request<{ resetToken: string }>("api/auth/recovery/verify", {
    method: "POST",
    body: JSON.stringify({ username, answer }),
  }),
  resetLoginPassword: (username: string, resetToken: string, newPassword: string, confirmation: string) =>
    request<void>("api/auth/recovery/reset", {
      method: "POST",
      body: JSON.stringify({ username, resetToken, newPassword, confirmation }),
    }),
  hostSnapshot: () => request<HostSnapshot>("api/init/host"),
  initializationDraft: () => request<InitializationView>("api/init/draft"),
  initializationBind: (input: { path: string; applicationName?: string; candidateId?: string; middlewareType: "TOMCAT" | "TONGWEB" | "BES" | "OTHER"; databaseType: "DM" | "MYSQL"; interfaceEnabled: boolean }, csrfToken: string, settingsMode = false, windowId?: string, unlockToken?: string) =>
    request<{ view: InitializationView; detection: ApplicationDetection }>(`${settingsMode ? "api/settings/initialization" : "api/init"}/bind`, {
      method: "POST",
      headers: operationHeaders(csrfToken, settingsMode, windowId, unlockToken),
      body: JSON.stringify(input),
    }),
  initializationSelect: (candidateId: string, csrfToken: string, settingsMode = false, windowId?: string, unlockToken?: string) =>
    request<InitializationView>(settingsMode ? "api/settings/initialization/select" : "api/init/application/select", {
      method: "POST",
      headers: operationHeaders(csrfToken, settingsMode, windowId, unlockToken),
      body: JSON.stringify({ candidateId }),
    }),
  initializationVerify: (key: InitializationModuleKey, input: {
    paths?: InitializationPaths;
    middlewareType?: "TOMCAT" | "TONGWEB" | "BES" | "OTHER";
    interfacePackage?: InterfacePackageSettings;
    backup?: DatabaseBackupVerification;
  }, csrfToken: string, settingsMode = false, windowId?: string, unlockToken?: string) =>
    request<InitializationView>(`${settingsMode ? "api/settings/initialization" : "api/init"}/modules/${encodeURIComponent(key)}/verify`, {
      method: "POST",
      headers: operationHeaders(csrfToken, settingsMode, windowId, unlockToken),
      body: JSON.stringify(input),
    }),
  initializationSkip: (key: InitializationModuleKey, csrfToken: string, settingsMode = false, windowId?: string, unlockToken?: string) =>
    request<InitializationView>(`${settingsMode ? "api/settings/initialization" : "api/init"}/modules/${encodeURIComponent(key)}/skip`, {
      method: "POST",
      headers: operationHeaders(csrfToken, settingsMode, windowId, unlockToken),
      body: JSON.stringify({}),
    }),
  initializationComplete: (completion: Partial<InitializationCompletion> & { acceptUnavailable: boolean }, csrfToken: string, settingsMode = false, windowId?: string, unlockToken?: string) =>
    request<InitializationView>(`${settingsMode ? "api/settings/initialization" : "api/init"}/complete`, {
      method: "POST",
      headers: operationHeaders(csrfToken, settingsMode, windowId, unlockToken),
      body: JSON.stringify(completion),
    }),
  saveInitializationProject: (project: InitializationProject, csrfToken: string) =>
    request<InitializationView>("api/init/project", {
      method: "PUT",
      headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify(project),
    }),
  detectApplicationConfig: (path: string, csrfToken: string) =>
    request<ApplicationDetection>("api/init/application/detect", {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify({ path }),
    }),
  selectInitializationDatabase: (candidateId: string, csrfToken: string) =>
    request<InitializationView>("api/init/application/select", {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify({ candidateId }),
    }),
  saveInitializationPaths: (paths: InitializationPaths, csrfToken: string) =>
    request<InitializationView>("api/init/paths", {
      method: "PUT",
      headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify(paths),
    }),
  completeInitialization: (completion: InitializationCompletion, csrfToken: string) =>
    request<InitializationView>("api/init/complete", {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify(completion),
    }),
  unlockOperations: (windowId: string, password: string, csrfToken: string) =>
    request<UnlockGrant>("api/security/unlock", {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify({ windowId, password }),
    }),
  unlockStatus: (windowId: string, unlockToken: string) =>
    request<{ unlocked: boolean }>(`api/security/unlock?windowId=${encodeURIComponent(windowId)}`, {
      headers: { "X-Unlock-Token": unlockToken },
    }),
  lockOperations: (windowId: string, unlockToken: string, csrfToken: string) =>
    request<void>("api/security/lock", {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken, "X-Unlock-Token": unlockToken },
      body: JSON.stringify({ windowId }),
    }),
  recoveryQuestion: () => request<{ question: string }>("api/security/recovery-question"),
  resetSecondaryPassword: (answer: string, newPassword: string, confirmation: string, csrfToken: string) =>
    request<void>("api/security/reset", {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken },
      body: JSON.stringify({ answer, newPassword, confirmation }),
    }),
};

function queryString(filters: ExecutionRecordFilters) {
  const values = new URLSearchParams();
  Object.entries(filters).forEach(([key, value]) => {
    if (value !== undefined && value !== null && String(value).trim() !== "") values.set(key, String(value));
  });
  return values.toString();
}
