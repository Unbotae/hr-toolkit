
const READ_FEATURES = [
  { id: "host.read", label: "服务器信息" },
  { id: "metrics.read", label: "使用情况" },
  { id: "logs.read", label: "日志查看" },
] as const;
const BACKUP_ARTIFACT_FEATURES = (import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test")
  ? [{ id: "db.backup.delete", label: "删除备份文件" }, { id: "db.backup.download", label: "下载备份文件" },
    { id: "db.backup.export", label: "一次性导出" }] as const : [];
const MAINTENANCE_FEATURES = [
  ...((import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? [] : [
    { id: "logs.cleanup.app", label: "应用日志清理" },
    { id: "logs.cleanup.tomcat", label: "Tomcat 日志清理" },
  ] as const),
  { id: "tomcat.control", label: "Tomcat 控制" },
  { id: "redis.flushdb", label: "Redis 清理" },
  ...((import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? [] : [{ id: "redis.restart", label: "Redis 重启" }] as const),
  { id: "db.update", label: "数据库升级" },
  ...((import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? [] : [{ id: "db.terminal", label: "数据库终端" }] as const),
  { id: "db.debug", label: "SQL 调试" },
  { id: "db.relations", label: "数据库关系" },
  { id: "db.backup.mode", label: "数据库备份" },
  ...BACKUP_ARTIFACT_FEATURES,
  { id: "db.backup.schedule", label: "自动备份" },
  { id: "db.backup.table", label: "单表备份" },
  { id: "db.restore.table", label: "单表还原" },
  { id: "package.frontend", label: "前端升级" },
  { id: "package.war", label: "WAR 升级" },
  { id: "package.interface", label: "接口包升级" },
  { id: "package.inject", label: "配置注入" },
  ...((import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? [] : [
    { id: "file.browse", label: "文件浏览" },
    { id: "file.write", label: "文件写入" },
    { id: "shell.open", label: "命令行终端" },
  ] as const),
] as const;

export type AccountFeature = (typeof READ_FEATURES[number] | typeof MAINTENANCE_FEATURES[number])["id"];
export const ACCOUNT_FEATURES = import.meta.env.MODE === "regular" ? READ_FEATURES : [...READ_FEATURES, ...MAINTENANCE_FEATURES];
export const ACCOUNT_FEATURE_GROUPS: ReadonlyArray<{ label: string; features: readonly AccountFeature[] }> = [
  { label: "服务器信息", features: ["host.read", "metrics.read"] },
  { label: "日志", features: (import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? ["logs.read"] : ["logs.read", "logs.cleanup.app", "logs.cleanup.tomcat"] },
  ...(import.meta.env.MODE === "regular" ? [] : [
  { label: "数据库工具", features: (import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? ["db.update", "db.debug", "db.relations"] : ["db.update", "db.terminal", "db.debug", "db.relations"] },
  { label: "数据库备份", features: ["db.backup.mode", ...BACKUP_ARTIFACT_FEATURES.map(feature => feature.id), "db.backup.schedule", "db.backup.table", "db.restore.table"] },
  { label: "程序包", features: ["package.frontend", "package.war", "package.interface", "package.inject"] },
  { label: "中间件", features: (import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? ["tomcat.control", "redis.flushdb"] : ["tomcat.control", "redis.flushdb", "redis.restart"] },
  ...((import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? [] : [{ label: "文件与终端", features: ["file.browse", "file.write", "shell.open"] }] as const),
  ] satisfies ReadonlyArray<{ label: string; features: readonly AccountFeature[] }>),
];
export type AccountState = "ACTIVE" | "PENDING_DISABLE" | "DISABLED" | "PENDING_DELETE" | "DELETED";
export type AccountNode = { id: string; name: string };
export type AccountGrants = { nodeIds: string[]; features: AccountFeature[] };
export type Account = AccountGrants & {
  id: string;
  username: string;
  displayName: string;
  role: "ADMINISTRATOR" | "OPERATOR";
  state: AccountState;
  loginResetRequired: boolean;
  secondaryResetRequired: boolean;
};
export type CreateAccountInput = AccountGrants & {
  username: string;
  displayName: string;
  initialPassword: string;
};

// The integration adapter supplies authenticated calls; mutation completion is not a local state prediction.
export interface AccountsApi {
  listAccounts(): Promise<Account[]>;
  listNodes(): Promise<AccountNode[]>;
  createAccount(input: CreateAccountInput): Promise<void>;
  updateGrants(accountId: string, grants: AccountGrants): Promise<void>;
  resetLoginPassword(accountId: string, initialPassword: string): Promise<void>;
  resetSecondaryPassword(accountId: string): Promise<void>;
  disableAccount(accountId: string): Promise<void>;
  enableAccount(accountId: string): Promise<void>;
  deleteAccount(accountId: string): Promise<void>;
}
export type AccountsPageProps = { api: AccountsApi; availableFeatures?: readonly AccountFeature[] };
