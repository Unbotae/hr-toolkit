import { describe, expect, it } from "vitest";
import type { CapabilitySnapshot } from "../api/client";
import { buildNavigation } from "./navigation";

const decision = (key: string, available: boolean, reason = "运行条件未满足") => ({
  key,
  available,
  reasonCode: available ? "AVAILABLE" : "UNAVAILABLE",
  reason: available ? "可用" : reason,
  lastVerifiedAt: "2026-09-24T10:00:00Z",
  dependencies: [],
});

const capabilities = (...entries: ReturnType<typeof decision>[]) => Object.fromEntries(
  entries.map((entry) => [entry.key, entry]),
) as CapabilitySnapshot;

describe("buildNavigation", () => {
  it("orders operation entries by the agreed implementation workflow", () => {
    expect(buildNavigation({ unlocked: false, capabilities: null })[1].items.map(item => item.label))
      .toEqual(["数据库升级", "程序包升级", "数据库备份", "中间件控制", "数据库终端", "SQL 调试", "数据库关系", "命令行终端", "文件传输"]);
  });
  it("keeps unavailable capabilities visible with the backend reason", () => {
    const groups = buildNavigation({
      unlocked: false,
      capabilities: capabilities(
        decision("db.backup.mode", false, "未验证数据库服务器 SSH 与备份目录"),
        decision("db.backup.schedule", false, "未验证数据库服务器 SSH 与备份目录"),
        decision("db.backup.table", false, "未验证数据库服务器 SSH 与备份目录"),
      ),
    });
    const backup = groups.flatMap((group) => group.items).find((item) => item.id === "database-backup");

    expect(backup).toMatchObject({
      disabled: true,
      disabledReason: "未验证数据库服务器 SSH 与备份目录",
    });
  });

  it("keeps safe pages available while an available risk page waits for unlock", () => {
    const groups = buildNavigation({
      unlocked: false,
      capabilities: capabilities(decision("db.terminal", true)),
    });
    const items = groups.flatMap((group) => group.items);

    expect(items.find((item) => item.id === "server-status")?.disabled).toBe(false);
    expect(items.find((item) => item.id === "database-terminal")?.disabledReason).toBe("输入二级密码后可用");
  });

  it("enables a page when any of its backend abilities is available", () => {
    const groups = buildNavigation({
      unlocked: true,
      capabilities: capabilities(
        decision("tomcat.control", false, "此功能仅 Tomcat 环境可用"),
        decision("redis.flushdb", true),
      ),
    });
    const middleware = groups.flatMap((group) => group.items).find((item) => item.id === "middleware");

    expect(middleware?.disabled).toBe(false);
  });

  it("uses a conservative status while capabilities are loading", () => {
    const groups = buildNavigation({ unlocked: false, capabilities: null });
    const items = groups.flatMap((group) => group.items);

    expect(items.find((item) => item.id === "logs")?.disabledReason).toBe("正在检查运行条件");
    expect(items.find((item) => item.id === "database-upgrade")?.disabledReason).toBe("正在检查运行条件");
    expect(items.find((item) => item.id === "execution-records")?.disabled).toBe(false);
  });
});
