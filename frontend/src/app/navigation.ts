import type { LucideIcon } from "lucide-react";
import {
  Activity,
  Archive,
  BookOpenText,
  Boxes,
  Database,
  FileClock,
  Files,
  PackageOpen,
  ScrollText,
  ServerCog,
  SquareTerminal,
} from "lucide-react";
import type { CapabilitySnapshot } from "../api/client";

export type NavigationCapabilities = {
  unlocked: boolean;
  centerManaged?: boolean;
  capabilities: CapabilitySnapshot | null;
  capabilityStatus?: "loading" | "ready" | "error";
};

export type NavigationItem = {
  id: string;
  label: string;
  path: string;
  icon: LucideIcon;
  risk?: boolean;
  disabled: boolean;
  disabledReason?: string;
  requiresUnlock?: boolean;
};

export type NavigationGroup = {
  id: string;
  label: string;
  items: NavigationItem[];
};

type ItemSeed = Omit<NavigationItem, "disabled" | "disabledReason"> & {
  anyCapabilities?: string[];
};

const safeItems: ItemSeed[] = [
  { id: "server-status", label: "服务器状态", path: "/server/status", icon: Activity },
  { id: "logs", label: "日志中心", path: "/logs", icon: ScrollText, anyCapabilities: ["logs.read"] },
  { id: "execution-records", label: "执行记录", path: "/records", icon: FileClock },
];

const operationItems: ItemSeed[] = [
  { id:"database-relations",label:"数据库关系",path:"/database/relations",icon:Database,risk:true,anyCapabilities:["db.terminal"] },
  { id:"sql-debug",label:"SQL 调试",path:"/database/debug",icon:Activity,risk:true,anyCapabilities:["db.terminal"] },
  { id: "middleware", label: "中间件控制", path: "/operations/middleware", icon: ServerCog, risk: true, anyCapabilities: ["tomcat.control", "redis.flushdb"] },
  { id: "database-upgrade", label: "数据库升级", path: "/database/upgrade", icon: Boxes, risk: true, anyCapabilities: ["db.update"] },
  { id: "database-terminal", label: "数据库终端", path: "/database/terminal", icon: Database, risk: true, anyCapabilities: ["db.terminal"] },
  {
    id: "database-backup",
    label: "数据库备份",
    path: "/database/backup",
    icon: Archive,
    risk: true,
    anyCapabilities: ["db.backup.mode", "db.backup.schedule", "db.backup.table"],
  },
  { id: "package-upgrade", label: "程序包升级", path: "/packages", icon: PackageOpen, risk: true, anyCapabilities: ["package.frontend", "package.war", "package.interface", "package.inject"] },
  { id: "file-transfer", label: "文件传输", path: "/files", icon: Files, risk: true, anyCapabilities: ["file.browse", "file.write"] },
  { id: "terminal", label: "命令行终端", path: "/terminal", icon: SquareTerminal, risk: true, anyCapabilities: ["shell.open"] },
];
const operationOrder = ["database-upgrade", "package-upgrade", "database-backup", "middleware", "database-terminal", "sql-debug", "database-relations", "terminal", "file-transfer"];
operationItems.sort((a, b) => operationOrder.indexOf(a.id) - operationOrder.indexOf(b.id));

export function buildNavigation(capabilities: NavigationCapabilities): NavigationGroup[] {
  const resolve = (item: ItemSeed): NavigationItem => {
    if (item.anyCapabilities?.length) {
      if (!capabilities.capabilities) {
        return {
          ...item,
          disabled: true,
          disabledReason: capabilities.capabilityStatus === "error" ? "运行条件读取失败" : "正在检查运行条件",
        };
      }
      const decisions = item.anyCapabilities.map((key) => capabilities.capabilities?.[key]).filter(Boolean);
      if (!decisions.some((decision) => decision?.available)) {
        const reason = decisions.find((decision) => decision?.reason)?.reason ?? "当前运行条件不支持此功能";
        return { ...item, disabled: true, disabledReason: reason };
      }
    }
    if (item.risk && !capabilities.unlocked) {
      return {
        ...item,
        disabled: true,
        disabledReason: "输入二级密码后可用",
        requiresUnlock: true,
      };
    }
    return { ...item, disabled: false };
  };

  if (capabilities.centerManaged) {
    const byId = new Map([...safeItems,...operationItems].map(item=>[item.id,item]));
    byId.set("upgrades",{id:"upgrades",label:"升级记录",path:"/upgrades",icon:FileClock});
    const group=(id:string,label:string,ids:string[])=>({id,label,items:ids.map(key=>resolve(byId.get(key)!))});
    return [group("observe","日常查看",["server-status","logs"]),group("application","应用运维",["package-upgrade","middleware"]),group("database","数据库运维",["database-upgrade","database-backup","sql-debug","database-relations"]),group("records","记录",["upgrades","execution-records"])];
  }
  return [
    { id: "observe", label: "信息查看", items: safeItems.map(resolve) },
    { id: "operate", label: "运维操作", items: operationItems.map(resolve) },
  ];
}

export const referenceItem: NavigationItem = {
  id: "linux-reference",
  label: "Linux 语句速查",
  path: "/reference/linux",
  icon: BookOpenText,
  disabled: false,
};

export const routeTitles = new Map(
  [...safeItems, ...operationItems, referenceItem].map((item) => [item.path, item.label]),
);
