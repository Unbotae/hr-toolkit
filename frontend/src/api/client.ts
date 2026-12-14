import { nodeScope } from "./workspace-scope";

export type BootstrapState = {
  authenticated: boolean;
  initializationState: string;
  mode?: "center" | "node";
  nodeName?: string;
  username?: string;
  csrfToken?: string;
};

export type CenterNode = {
  id: string;
  name: string;
  address: string;
  registered: boolean;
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
  range: "60s" | "1h" | "24h";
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
  id: string; mode: "PREFLIGHT" | "EXECUTE"; status: "RUNNING" | "SUCCEEDED" | "FAILED" | "INTERRUPTED";
  message: string; begin: string; end: string; startedAt: string; finishedAt: string | null;
  currentScript: string | null; errorCategory: "TOOL" | "SCRIPT" | "INTERRUPTED" | null; log: string; strategy: string;
  candidateScripts: number; currentIndex: number; total: number; okCount: number; skippedCount: number;
  failedCount: number; failures: string[];
  stages: Array<{ key: string; status: string; message: string; updatedAt: string }>;
  fullLogAvailable: boolean; failureLogAvailable: boolean;
};
export type DatabaseUpgradeView = {
  file: { present: boolean; valid: boolean; name: string; path: string; sizeBytes: number; sha256: string;
    uploadedAt: string | null; scriptCount: number; minDate: string | null; maxDate: string | null;
    groups: DatabaseUpgradeGroup[]; error: string | null };
  database: { verified: boolean; type: string; host: string; port: number; database: string; username: string; bindingRevision?: string };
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
  available: boolean; configured: boolean; running: boolean; unavailableReason: string | null;
  database: string; schema: string; databaseHost: string; databasePort: number; databaseUsername: string; polledAt: string;
  settings: { verified: boolean; host: string; sshPort: number; username: string; dexpPath: string;
    dimpPath?: string; sshHostFingerprint?: string | null; sshHostKeyType?: string | null;
    remoteDirectory: string; localDirectory: string; verifiedAt: string | null; scheduleEnabled: boolean;
    cycle: string; weekday: number; hour: number; retentionCopies: number; retentionDays: number;
    fileVersion: string; nextRunAt: string | null; lastRunAt: string | null;
    scheduleConsistent?: boolean; scheduleInstalled?: boolean; schedulePublicationId?: string | null;
    scheduleTimezone?: string | null; scheduleBindingChanged?: boolean; scheduleDatabase?: string;
    scheduleStopPending?: boolean; scheduleTargetId?: string };
  activeJob: null | { id: string; kind: string; status: string; message: string; startedAt: string;
    finishedAt: string | null; log?: string; stages: Array<{ key: string; label: string; status: string; message: string; updatedAt: string }> };
  records: Array<{ id: string; kind: string; status: string; fileName: string; filePath: string;
    logPath: string; sizeBytes: number; fileAvailable?: boolean; startedAt: string; finishedAt: string | null; message: string; command: string;
    databaseServer?: boolean }>;
};
export type ScheduledBackupHistory = { records: DatabaseBackupView["records"]; limited: boolean; activeMarker: boolean };

export type DatabaseBackupVerification = {
  host: string; sshPort: number; username: string; password: string; installationDirectory?: string; dexpPath?: string; dimpPath?: string;
  remoteDirectory: string; localDirectory: string;
  sshHostFingerprint?: string;
  sshHostKeyType?: string;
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
    uploadedAt: string | null; uploadedValid: boolean; error: string | null; uploadedRevision?: string | null }>;
  activeJob: null | { id: string; kind: PackageKind; operation: string; status: string; message: string;
    log: string; startedAt: string; finishedAt: string | null;
    stages: Array<{ key: string; label: string; status: string; message: string; updatedAt: string }> };
  records: Array<{ id: string; kind: PackageKind; operation: string; status: string; version: string;
    packagePath: string | null; logPath: string; sizeBytes: number; startedAt: string; finishedAt: string | null;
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

function apiUrl(path: string) {
  const base = new URL(document.baseURI);
  const normalized = path.replace(/^\//, "");
  const scope = nodeScope();
  if (!scope || normalized.startsWith("api/auth/") || normalized.startsWith("api/center/")) {
    return new URL(normalized, base).toString();
  }
  return new URL(scope.slice(1) + "/" + normalized, base).toString();
}

export function terminalWebSocketUrl(ticket: string, columns: number, rows: number) {
  const url = new URL(`api/terminal/ws?ticket=${encodeURIComponent(ticket)}&columns=${columns}&rows=${rows}`,
    new URL(document.baseURI));
  url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
  return url.toString();
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(apiUrl(path), {
    credentials: "same-origin",
    ...init,
    headers: {
      Accept: "application/json",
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

type DownloadProgress = (received: number, total?: number) => void;

async function requestBlob(path: string, init?: RequestInit, onResponse?: () => void, onProgress?: DownloadProgress): Promise<Blob> {
  const response = await fetch(apiUrl(path), { credentials: "same-origin", ...init,
    headers: { Accept: "application/octet-stream", ...init?.headers } });
  onResponse?.();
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
  if (!onProgress || !response.body) return await response.blob();
  const length = Number(response.headers.get("Content-Length"));
  const encoding = response.headers.get("Content-Encoding");
  const total = (!encoding || encoding === "identity") && Number.isSafeInteger(length) && length > 0 ? length : undefined;
  let received = 0;
  let lastUpdate = performance.now();
  onProgress(0, total);
  const body = response.body.pipeThrough(new TransformStream<Uint8Array, Uint8Array>({
    transform(chunk, controller) {
      received += chunk.byteLength;
      const now = performance.now();
      if (received === chunk.byteLength || now - lastUpdate >= 250) {
        lastUpdate = now;
        onProgress(received, total);
      }
      controller.enqueue(chunk);
    },
    flush() { onProgress(received, total); },
  }));
  return await new Response(body, { headers: { "Content-Type": response.headers.get("Content-Type") || "application/octet-stream" } }).blob();
}

async function requestScheduledBackup(path: string, headers: Record<string, string>, signal?: AbortSignal, onProgress?: DownloadProgress): Promise<Blob> {
  if (!nodeScope()) return requestBlob(path, { headers, signal }, undefined, onProgress);
  const id = Array.from(window.crypto.getRandomValues(new Uint8Array(16)),
    byte => byte.toString(16).padStart(2, "0")).join("");
  const requestHeaders = { ...headers, "X-Backup-Download": id };
  // A separate cache key lets Chromium send HEAD while the GET is still waiting for headers.
  const url = new URL(apiUrl(path));
  url.searchParams.set("presence", "1");
  let pending: AbortController | undefined;
  let finished = false;
  const pulse = async () => {
    if (finished || signal?.aborted) return;
    pending = new AbortController();
    const timeout = window.setTimeout(() => pending?.abort(), 1_500);
    try {
      await fetch(url.toString(), { method: "HEAD", cache: "no-store", credentials: "same-origin",
        headers: requestHeaders, signal: pending.signal });
    } catch {
      // Allow later presence checks to succeed after a transient network error.
    } finally {
      window.clearTimeout(timeout);
      pending = undefined;
      if (!finished && !signal?.aborted) clock = window.setTimeout(pulse, 2_000);
    }
  };
  let clock = window.setTimeout(pulse, 2_000);
  const stop = () => {
    finished = true;
    window.clearTimeout(clock);
    pending?.abort();
  };
  try {
    return await requestBlob(path, { headers: requestHeaders, signal }, stop, onProgress);
  } finally {
    stop();
  }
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
  centerNodes: () => request<CenterNode[]>("api/center/nodes"),
  setupCenter: (code: string, username: string, password: string) => request<void>("api/center/setup", {
    method: "POST", body: JSON.stringify({ code, username, password }),
  }),
  registerCenterNode: (node: { name: string; address: string; code: string }, csrfToken: string) =>
    request<CenterNode>("api/center/nodes", {
      method: "POST", headers: { "X-CSRF-Token": csrfToken }, body: JSON.stringify(node),
    }),
  recoverCenterNode: (id: string, csrfToken: string) => request<CenterNode>("api/center/nodes/recover", {
    method: "POST", headers: { "X-CSRF-Token": csrfToken }, body: JSON.stringify({ id }),
  }),
  logout: (csrfToken: string) => request<void>("api/auth/logout", { method: "POST",
    headers: { "X-CSRF-Token": csrfToken }, body: JSON.stringify({}) }),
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
  middlewareStatus: (windowId?: string, unlockToken?: string) => request<MiddlewareControlView>("api/middleware",
    windowId && unlockToken ? { headers: { "X-Browser-Window-Id": windowId, "X-Unlock-Token": unlockToken } } : undefined),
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
  databaseUpgrade: (csrfToken = "", windowId = "", unlockToken = "") =>
    request<DatabaseUpgradeView>("api/database/upgrade", unlockToken ? { headers: riskHeaders(csrfToken, windowId, unlockToken) } : undefined),
  beginDatabaseUpgradeUpload: (name: string, size: number, csrfToken: string, windowId: string, unlockToken: string,
                              signal?: AbortSignal) =>
    request<DatabaseUpgradeUpload>("api/database/upgrade/upload/init", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ name, size }), signal }),
  appendDatabaseUpgradeUpload: (id: string, offset: number, chunk: Blob, csrfToken: string,
                                windowId: string, unlockToken: string, signal?: AbortSignal) =>
    request<DatabaseUpgradeUpload>(`api/database/upgrade/upload/${encodeURIComponent(id)}/chunk?offset=${offset}`, {
      method: "POST", headers: { ...riskHeaders(csrfToken, windowId, unlockToken),
        "Content-Type": "application/octet-stream" }, body: chunk, signal,
    }),
  completeDatabaseUpgradeUpload: (id: string, csrfToken: string, windowId: string, unlockToken: string, signal?: AbortSignal) =>
    request<DatabaseUpgradeView>(`api/database/upgrade/upload/${encodeURIComponent(id)}/complete`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}), signal }),
  cancelDatabaseUpgradeUpload: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseUpgradeUpload>(`api/database/upgrade/upload/${encodeURIComponent(id)}/cancel`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  removeDatabaseUpgradeFile: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseUpgradeView>("api/database/upgrade/file", { method: "DELETE",
      headers: riskHeaders(csrfToken, windowId, unlockToken) }),
  startDatabaseUpgrade: (mode: "PREFLIGHT" | "EXECUTE", begin: string, end: string,
                         csrfToken: string, windowId: string, unlockToken: string, intentId?: string, bindingRevision?: string) =>
    request<DatabaseUpgradeView>("api/database/upgrade/start", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken),
      body: JSON.stringify({ mode, begin: begin || null, end: end || null, intentId, bindingRevision }) }),
  downloadDatabaseUpgradeLog: (id: string, csrfToken = "", windowId = "", unlockToken = "") =>
    requestBlob(`api/database/upgrade/jobs/${encodeURIComponent(id)}/log`,
      unlockToken ? { headers: riskHeaders(csrfToken, windowId, unlockToken) } : undefined),
  downloadDatabaseUpgradeFailures: (id: string, csrfToken = "", windowId = "", unlockToken = "") =>
    requestBlob(`api/database/upgrade/jobs/${encodeURIComponent(id)}/failures`,
      unlockToken ? { headers: riskHeaders(csrfToken, windowId, unlockToken) } : undefined),
  databaseTerminalStatus: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseTerminalView>("api/database/terminal", { headers: riskHeaders(csrfToken, windowId, unlockToken) }),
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
  databaseBackup: (windowId?: string, unlockToken?: string, poll = false) =>
    request<DatabaseBackupView>(poll ? "api/database/backup?poll=1" : "api/database/backup",
      windowId && unlockToken ? { headers: riskHeaders("", windowId, unlockToken) } : undefined),
  databaseBackupSchedule: (windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>("api/database/backup/schedule", { headers: riskHeaders("", windowId, unlockToken) }),
  scheduledBackupHistory: (windowId: string, unlockToken: string) =>
    request<ScheduledBackupHistory>("api/database/backup/automatic-records", { headers: riskHeaders("", windowId, unlockToken) }),
  verifyDatabaseBackup: (input: DatabaseBackupVerification, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>("api/database/backup/verify", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  startSchemaBackup: (input: ManualSchemaBackupInput, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>("api/database/backup/schema", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  startTableBackup: (table: string, fileVersion: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>("api/database/backup/table", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({ table, fileVersion }) }),
  saveDatabaseBackupSchedule: (input: { enabled: boolean; cycle: string; weekday: number; hour: number;
    retentionCopies: number; retentionDays: number; fileVersion: string; publicationId?: string; previousPublicationId?: string | null;
    targetId?: string },
    csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>("api/database/backup/schedule", { method: "PUT",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  restoreTableBackup: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>(`api/database/backup/records/${encodeURIComponent(id)}/restore`, { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  deleteDatabaseBackup: (id: string, csrfToken: string, windowId: string, unlockToken: string) =>
    request<DatabaseBackupView>(`api/database/backup/records/${encodeURIComponent(id)}`, { method: "DELETE",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: "{}" }),
  downloadDatabaseBackup: (id: string, csrfToken: string, windowId: string, unlockToken: string, signal?: AbortSignal, onProgress?: DownloadProgress) =>
    requestBlob(`api/database/backup/records/${encodeURIComponent(id)}/dmp`,
      { headers: riskHeaders(csrfToken, windowId, unlockToken), signal }, undefined, onProgress),
  downloadDatabaseBackupLog: (id: string, csrfToken: string, windowId: string, unlockToken: string, signal?: AbortSignal) =>
    requestBlob(`api/database/backup/records/${encodeURIComponent(id)}/log`,
      { headers: riskHeaders(csrfToken, windowId, unlockToken), signal }),
  downloadScheduledBackupFile: (id: string, log: boolean, csrfToken: string, windowId: string, unlockToken: string, signal?: AbortSignal, onProgress?: DownloadProgress) =>
    requestScheduledBackup(`api/database/backup/automatic-records/${encodeURIComponent(id)}/${log ? "log" : "dmp"}`,
      riskHeaders(csrfToken, windowId, unlockToken), signal, onProgress),
  packageUpgrade: (windowId?: string, unlockToken?: string) => packageUploadRequest<PackageUpgradeView>("api/packages",
    windowId && unlockToken ? { headers: riskHeaders("", windowId, unlockToken) } : {}, 10_000, "程序包状态读取超时，请刷新重试"),
  platformSettings: () => request<PlatformSettingsView>("api/settings/platform"),
  configurationDrift: () => request<ConfigurationDriftView>("api/settings/configuration"),
  checkConfigurationDrift: (csrfToken: string) => request<ConfigurationDriftView>("api/settings/configuration/check", {
    method: "POST", headers: { "X-CSRF-Token": csrfToken }, body: JSON.stringify({}),
  }),
  revalidateConfiguration: (csrfToken: string, windowId: string, unlockToken: string) =>
    request<ConfigurationDriftView>("api/settings/configuration/revalidate", { method: "POST",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify({}) }),
  saveResourceThresholds: (input: PlatformSettingsView["thresholds"], csrfToken: string,
                           windowId: string, unlockToken: string) =>
    request<PlatformSettingsView>("api/settings/thresholds", { method: "PUT",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  saveRetentionSettings: (input: PlatformSettingsView["retention"], csrfToken: string,
                          windowId: string, unlockToken: string) =>
    request<PlatformSettingsView>("api/settings/retention", { method: "PUT",
      headers: riskHeaders(csrfToken, windowId, unlockToken), body: JSON.stringify(input) }),
  saveInterfacePackageSettings: (input: InterfacePackageSettings, csrfToken: string, windowId: string, unlockToken: string) =>
    request<Pick<PackageUpgradeView, "interfaceSettings">>("api/packages/interface/settings", { method: "PUT",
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
  downloadPackageLog: (id: string, windowId?: string, unlockToken?: string) =>
    requestBlob(`api/packages/records/${encodeURIComponent(id)}/log`,
      windowId && unlockToken ? { headers: riskHeaders("", windowId, unlockToken) } : undefined),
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
