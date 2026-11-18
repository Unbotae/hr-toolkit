import { Database, FileUp, Folder, Gauge, Network, Package, ScrollText, Shield, Terminal, type LucideIcon } from "lucide-react";
import type { AccountFeature } from "../../pages/admin/contracts";
import type { CenterNavigationGroup } from "./CenterShell";

type Module = { id: string; label: string; icon: LucideIcon; features: readonly AccountFeature[] };
export const sqlDebugPath = (import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test") ? "/database/debug" : null;
export const backupPath = (import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test") ? "/database/backup" : null;
const information: Module[] = [
  { id: "status", label: "服务器状态", icon: Gauge, features: ["host.read", "metrics.read"] },
  { id: "logs", label: "日志中心", icon: ScrollText, features: ["logs.read"] },
];
const operations: Module[] = import.meta.env.MODE === "regular" ? [] : [
  { id: "database-upgrade", label: "数据库升级", icon: FileUp, features: ["db.update"] },
  { id: "packages", label: "程序包升级", icon: Package, features: ["package.frontend", "package.war", "package.interface", "package.inject"] },
  { id: "batch-packages", label: "服务器批量操作", icon: Package, features: ["package.frontend", "package.war", "package.interface"] },
  ...(backupPath ? [{ id: "backup", label: "数据库备份", icon: Database, features: ["db.backup.mode", "db.backup.schedule"] } satisfies Module] : []),
  { id: "middleware", label: "中间件控制", icon: Shield, features: ["tomcat.control", "redis.flushdb", "redis.restart"] },
  ...((import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? [] : [{ id: "database-terminal", label: "数据库终端", icon: Database, features: ["db.terminal"] } satisfies Module]),
  { id: "debug", label: "SQL 调试", icon: Database, features: ["db.debug"] },
  { id: "relations", label: "数据库关系", icon: Network, features: ["db.relations"] },
  ...((import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? [] : [
    { id: "terminal", label: "命令行终端", icon: Terminal, features: ["shell.open"] },
    { id: "files", label: "文件传输", icon: Folder, features: ["file.browse", "file.write"] },
  ] satisfies Module[]),
];

export function operatorNavigation(features: readonly AccountFeature[], relations?: boolean, backup?: boolean, middleware?: boolean, packages?: boolean, debug?: boolean, databaseUpgrade?: boolean, batchPackages?: boolean): CenterNavigationGroup[] {
  const items = (modules: Module[]) => modules.filter(module => (module.id !== "backup" || backup) && (module.id !== "batch-packages" || batchPackages) && module.features.some(feature => features.includes(feature)))
    .map(({ id, label, icon }) => id === "status"
      ? { id, label, icon, path: features.includes("metrics.read") ? "/server/status" : "/server/environment" }
      : id === "logs" ? { id, label, icon, path: "/logs" }
      : id === "debug" && debug && sqlDebugPath ? { id, label, icon, path: sqlDebugPath }
      : id === "relations" && relations ? { id, label, icon, path: "/database/relations" }
      : id === "middleware" && middleware ? { id, label, icon, path: "/operations/middleware" }
      : id === "packages" && packages ? { id, label, icon, path: "/packages" }
      : id === "batch-packages" ? { id, label, icon, path: "/operations/batch-packages" }
      : id === "database-upgrade" && databaseUpgrade ? { id, label, icon, path: "/database/upgrade" }
      : id === "backup" && backupPath ? { id, label, icon, path: backupPath }
      : { id, label, icon, disabledReason: "节点执行通道尚未接入" });
  return [
    { id: "information", label: "信息查看", items: items(information) },
    ...(import.meta.env.MODE === "regular" ? [] : [{ id: "operations", label: "运维操作", items: items(operations) }]),
  ].filter(group => group.items.length > 0);
}
