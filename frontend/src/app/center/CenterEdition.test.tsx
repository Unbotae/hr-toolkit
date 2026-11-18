import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { CenterApp } from "./CenterApp";
import type { BootstrapState } from "../../api/client";
import { ACCOUNT_FEATURES, type Account } from "../../pages/admin/contracts";

const admin: Account = { id: "admin", username: "manager", displayName: "管理员", role: "ADMINISTRATOR", state: "ACTIVE",
  nodeIds: [], features: [], loginResetRequired: false, secondaryResetRequired: false };
function mount(edition: string, account: Account) {
  const state = { runtimeRole: "CENTER", runtimeEdition: edition, authenticated: true, initializationState: "READY", csrfToken: "csrf",
    username: account.username, role: account.role, account, availableFeatures: ACCOUNT_FEATURES.map(x => x.id) } as BootstrapState;
  return render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><CenterApp bootstrap={state}
    onRefresh={vi.fn().mockResolvedValue(undefined)} onLoggedOut={vi.fn().mockResolvedValue(undefined)} /></MemoryRouter>);
}
describe("center edition interface", () => {
  beforeEach(() => { vi.spyOn(window, "fetch").mockImplementation(async url => new Response(JSON.stringify(
    String(url).endsWith("/api/admin/accounts") ? [admin] : [{ id: "node-a", name: "Server A", lifecycle: "PAIRED", online: true }]), { status: 200 })); });
  afterEach(() => vi.restoreAllMocks());
  const operator: Account = { ...admin, id: "operator", username: "operator", role: "OPERATOR", nodeIds: ["node-a"], features: ACCOUNT_FEATURES.map(x => x.id) };
  const maintenanceRoutes = [
    ["数据库升级", "/database/upgrade"], ["程序包升级", "/packages"], ["服务器批量操作", "/operations/batch-packages"], ["数据库备份", "/database/backup"],
    ["中间件控制", "/operations/middleware"], ["SQL 调试", "/database/debug"], ["数据库关系", "/database/relations"],
  ] as const;
  const removedFeatures = ["数据库终端", "命令行终端", "文件传输"];
  it("regular only displays status and logs even if a stale grant or advertised feature claims maintenance", async () => {
    mount("REGULAR", operator);
    await screen.findByRole("combobox", { name: "服务器" });
    expect(screen.getByRole("link", { name: "服务器状态" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "日志中心" })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Linux 语句速查" })).not.toBeInTheDocument();
    const menu = within(screen.getByRole("navigation", { name: "主导航" }));
    for (const label of [...maintenanceRoutes.map(([name]) => name), ...removedFeatures])
      expect(menu.queryByText(label, { exact: true })).not.toBeInTheDocument();
  });
  it("maintenance shows its intended modules and never renders removed generic functions", async () => {
    mount("MAINTENANCE", operator);
    await screen.findByRole("combobox", { name: "服务器" });
    const menu = within(screen.getByRole("navigation", { name: "主导航" }));
    for (const [name, path] of maintenanceRoutes)
      expect(menu.getByRole("link", { name })).toHaveAttribute("href", path);
    for (const label of removedFeatures)
      expect(menu.queryByText(label, { exact: true })).not.toBeInTheDocument();
  });
  it("maintenance requires a backup entry grant even when other backup grants exist", async () => {
    mount("MAINTENANCE", { ...operator, features: ["db.backup.table", "db.backup.delete"] });
    await screen.findByRole("combobox", { name: "服务器" });
    expect(screen.queryByText("数据库备份")).not.toBeInTheDocument();
  });
  it("regular account editor cannot offer maintenance or removed permissions", async () => {
    mount("REGULAR", admin);
    await userEvent.setup().click(await screen.findByRole("button", { name: "新建账号" }));
    expect(await screen.findByRole("checkbox", { name: "服务器信息" })).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "日志查看" })).toBeInTheDocument();
    for (const label of ["数据库升级", "WAR 升级", "SQL 调试", "删除备份文件", "应用日志清理", "数据库终端", "命令行终端", "文件写入"])
      expect(screen.queryByRole("checkbox", { name: label })).not.toBeInTheDocument();
  });
  it("maintenance account editor requires explicit backup history permission for file deletion", async () => {
    mount("MAINTENANCE", admin);
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "新建账号" }));
    await user.click(await screen.findByRole("checkbox", { name: "删除备份文件" }));
    expect(screen.getByRole("checkbox", { name: "数据库备份" })).not.toBeChecked();
    await user.click(screen.getByRole("checkbox", { name: "Server A" }));
    await user.type(screen.getByLabelText("用户名"), "backup-operator");
    await user.type(screen.getByLabelText("显示名称"), "备份值班");
    await user.type(screen.getByLabelText("初始登录密码"), "fixture-secret");
    const create = screen.getByRole("button", { name: "创建账号" });
    await user.click(create);
    expect(screen.getByText("删除备份文件需要数据库备份")).toBeInTheDocument();
    const fetch = vi.mocked(window.fetch);
    expect(fetch.mock.calls.some(([, init]) => init?.method === "POST")).toBe(false);
    await user.click(screen.getByRole("checkbox", { name: "数据库备份" }));
    await user.click(create);
    await waitFor(() => {
      const submit = fetch.mock.calls.find(([, init]) => init?.method === "POST");
      expect(JSON.parse(String(submit?.[1]?.body)).features).toEqual(["db.backup.delete", "db.backup.mode"]);
    });
  });
  it("unknown edition does not fall back to maintenance permissions", async () => {
    mount("UNKNOWN", operator);
    await screen.findByRole("combobox", { name: "服务器" });
    const menu = within(screen.getByRole("navigation", { name: "主导航" }));
    for (const label of [...maintenanceRoutes.map(([name]) => name), ...removedFeatures])
      expect(menu.queryByText(label, { exact: true })).not.toBeInTheDocument();
  });
});
