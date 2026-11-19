import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { CenterApp } from "./CenterApp";
import type { BootstrapState } from "../../api/client";
import type { Account } from "../../pages/admin/contracts";

const administrator: Account = { id: "admin", username: "Administrator", displayName: "管理员", role: "ADMINISTRATOR", state: "ACTIVE",
  nodeIds: [], features: [], loginResetRequired: false, secondaryResetRequired: false };
const bootstrap = (account = administrator): BootstrapState => ({ runtimeRole: "CENTER", runtimeEdition: "MAINTENANCE", authenticated: true, initializationState: "READY",
  csrfToken: "csrf", username: account.username, role: account.role, loginResetRequired: account.loginResetRequired,
  secondaryResetRequired: account.secondaryResetRequired, account });
function mount(state: BootstrapState, path = "/", refresh = vi.fn().mockResolvedValue(undefined), loggedOut = vi.fn().mockResolvedValue(undefined)) {
  return { ...render(<MemoryRouter initialEntries={[path]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
    <CenterApp bootstrap={state} onRefresh={refresh} onLoggedOut={loggedOut} />
  </MemoryRouter>), refresh, loggedOut };
}
function response(body: unknown, status = 200) { return Promise.resolve(new Response(status === 204 ? null : JSON.stringify(body), { status })); }

describe("CenterApp", () => {
  beforeEach(() => { vi.spyOn(window, "fetch").mockImplementation(() => response(["assigned", "n", "first", "second"].map(id => ({ id, name: id, lifecycle: "PAIRED", online: true, lastSeenAt: null })))); });
  afterEach(() => vi.restoreAllMocks());

  it("opens granted logs while keeping pending maintenance functions disabled", async () => {
    const fetchMock = vi.spyOn(window, "fetch");
    const account: Account = { ...administrator, id: "alice", username: "alice", role: "OPERATOR", nodeIds: ["assigned"], features: ["logs.read", "db.debug"] };
    mount(bootstrap(account), "/database/terminal");
    expect(await screen.findByRole("heading", { name: "日志中心", level: 1 })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "日志中心" })).toHaveAttribute("href", "/logs");
    expect(screen.getByRole("link", { name: "SQL 调试" })).toHaveAttribute("href", "/database/debug");
    expect(screen.queryByRole("button", { name: "日志清理" })).not.toBeInTheDocument();
    expect(screen.queryByText("数据库终端", { exact: true })).not.toBeInTheDocument();
    expect(fetchMock.mock.calls.every(([url]) => new URL(String(url)).pathname.startsWith("/api/nodes"))).toBe(true);
  });

  it("groups operator permissions into module menus in the approved order without sub-action menus", async () => {
    const fetchMock = vi.spyOn(window, "fetch");
    const account: Account = { ...administrator, id: "alice", role: "OPERATOR", nodeIds: ["n"], features: [
      "host.read", "metrics.read", "logs.read", "logs.cleanup.app", "logs.cleanup.tomcat", "db.update", "package.frontend", "package.war", "package.interface", "package.inject",
      "db.backup.mode", "db.backup.schedule", "db.backup.table", "db.restore.table", "tomcat.control", "redis.flushdb", "redis.restart", "db.terminal", "db.debug", "db.relations", "shell.open", "file.browse", "file.write",
    ] };
    mount(bootstrap(account));
    await screen.findByRole("heading", { name: "资源使用", level: 1 });
    const menu = within(screen.getByRole("navigation", { name: "主导航" }));
    const operations = menu.getByRole("heading", { name: "运维操作" }).parentElement!;
    const modules = Array.from(operations.querySelectorAll("a, button"));
    expect(modules.map(module => module.textContent)).toEqual([
      "数据库升级", "程序包升级", "服务器批量操作", "数据库备份", "中间件控制", "SQL 调试", "数据库关系",
    ]);
    expect(modules.filter(module => module.tagName === "BUTTON").every(button => (button as HTMLButtonElement).disabled)).toBe(true);
    expect(menu.queryByRole("button", { name: "应用日志清理" })).not.toBeInTheDocument();
    expect(menu.queryByRole("button", { name: "自动备份" })).not.toBeInTheDocument();
    expect(menu.queryByRole("button", { name: "单表还原" })).not.toBeInTheDocument();
    expect(menu.queryByRole("button", { name: "WAR 升级" })).not.toBeInTheDocument();
    expect(menu.getByRole("link", { name: "服务器状态" })).toHaveAttribute("href", "/server/status");
    expect(menu.getByRole("link", { name: "日志中心" })).toHaveAttribute("href", "/logs");
    expect(menu.getByRole("link", { name: "程序包升级" })).toHaveAttribute("href", "/packages");
    expect(menu.getByRole("link", { name: "数据库备份" })).toHaveAttribute("href", "/database/backup");
    expect(menu.getByRole("link", { name: "数据库关系" })).toHaveAttribute("href", "/database/relations");
    expect(fetchMock.mock.calls.every(([url]) => new URL(String(url)).pathname.startsWith("/api/nodes"))).toBe(true);
  });

  it("keeps the selected assigned server across reference navigation", async () => {
    const user = userEvent.setup();
    const account: Account = { ...administrator, id: "alice", role: "OPERATOR", nodeIds: ["first", "second"], features: ["host.read"] };
    mount(bootstrap(account));
    await screen.findByRole("option", { name: /second/ });
    await user.selectOptions(screen.getByRole("combobox", { name: "服务器" }), "second");
    await user.click(screen.getByRole("link", { name: "Linux 语句速查" }));
    await user.click(screen.getByRole("link", { name: "服务器状态" }));
    expect(await screen.findByRole("combobox", { name: "服务器" })).toHaveValue("second");
  });

  it("opens package publication for an operator with only the WAR permission", async () => {
    vi.spyOn(window, "fetch").mockImplementation(url => {
      const path = new URL(String(url)).pathname;
      if (path.endsWith("/war-publish-targets")) return response({ targets: [{ targetId: "hr2", settingsRevision: 2 }] });
      if (path.endsWith("/war-publish-history")) return response({ jobs: [] });
      return response([{ id: "n", name: "Test", lifecycle: "PAIRED", online: true }]);
    });
    const account: Account = { ...administrator, id: "publisher", role: "OPERATOR", nodeIds: ["n"], features: ["package.war"] };
    mount(bootstrap(account));
    expect(await screen.findByRole("link", { name: "程序包升级" })).toHaveAttribute("href", "/packages");
    expect(await screen.findByRole("heading", { name: "上传 WAR 包" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "前端包" })).not.toBeInTheDocument();
    expect(screen.queryByRole("checkbox", { name: "发布后清理 Redis 缓存" })).not.toBeInTheDocument();
  });

  it("fails closed for mismatching bootstrap and account roles", async () => {
    const fetchMock = vi.spyOn(window, "fetch");
    mount({ ...bootstrap(), role: "OPERATOR" });
    expect(await screen.findByRole("alert")).toHaveTextContent("账号授权信息不完整");
    expect(screen.queryByRole("button", { name: "新建账号" })).not.toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("renders the real empty admin node inventory and retries failed reads", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementationOnce(() => response({ error: { code: "FAILED", message: "private diagnostic" } }, 503))
      .mockImplementation(() => response([]));
    const user = userEvent.setup();
    mount(bootstrap(), "/admin/nodes");
    expect(await screen.findByRole("alert")).toHaveTextContent("服务器清单读取失败");
    expect(screen.queryByText(/private diagnostic/)).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "重试" }));
    expect(await screen.findByText("暂无已登记服务器")).toBeInTheDocument();
    expect(fetchMock.mock.calls.every(([url]) => new URL(String(url)).pathname === "/api/admin/nodes")).toBe(true);
  });

  it("keeps first-login errors local and waits for authoritative flags before advancing", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementationOnce(() => response({ error: { code: "DENIED", message: "fixture-secret" } }, 403))
      .mockImplementation(() => response(null, 204));
    const user = userEvent.setup();
    const refresh = vi.fn().mockResolvedValue(undefined);
    mount(bootstrap({ ...administrator, loginResetRequired: true, secondaryResetRequired: true }), "/admin/accounts", refresh);
    await user.type(await screen.findByLabelText("当前登录密码", { exact: true }), "fixture-current");
    await user.type(screen.getByLabelText("新登录密码", { exact: true }), "fixture-new");
    await user.type(screen.getByLabelText("确认新登录密码", { exact: true }), "mismatch");
    await user.click(screen.getByRole("button", { name: "修改登录密码" }));
    expect(fetchMock).not.toHaveBeenCalled();
    await user.clear(screen.getByLabelText("确认新登录密码", { exact: true }));
    await user.type(screen.getByLabelText("确认新登录密码", { exact: true }), "fixture-new");
    await user.click(screen.getByRole("button", { name: "修改登录密码" }));
    expect(await screen.findByRole("alert")).not.toHaveTextContent("fixture-secret");
    expect(refresh).not.toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: "修改登录密码" }));
    await waitFor(() => expect(refresh).toHaveBeenCalledTimes(1));
    expect(screen.getByRole("heading", { name: "修改初始登录密码" })).toBeInTheDocument();
    expect(screen.queryByLabelText("二级密码", { exact: true })).not.toBeInTheDocument();
  });

  it("locks repeated secondary submissions and does not advance while its request is pending", async () => {
    let finish!: (response: Response) => void;
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(() => new Promise(resolve => { finish = resolve; }));
    const user = userEvent.setup();
    const { refresh } = mount(bootstrap({ ...administrator, secondaryResetRequired: true }));
    await user.type(await screen.findByLabelText("登录密码", { exact: true }), "fixture-login");
    await user.type(screen.getByLabelText("二级密码", { exact: true }), "fixture-secondary");
    await user.type(screen.getByLabelText("确认二级密码", { exact: true }), "fixture-secondary");
    const submit = screen.getByRole("button", { name: "设置二级密码" });
    await user.dblClick(submit);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(submit).toBeDisabled();
    expect(refresh).not.toHaveBeenCalled();
    await act(async () => finish(new Response(null, { status: 204 })));
    await waitFor(() => expect(refresh).toHaveBeenCalledTimes(1));
  });

  it("does not claim logout when the real logout request fails", async () => {
    vi.spyOn(window, "fetch").mockImplementation(() => response({ error: { code: "FAILED" } }, 503));
    const user = userEvent.setup();
    const { loggedOut } = mount(bootstrap({ ...administrator, id: "op", role: "OPERATOR", nodeIds: ["n"] }));
    await user.click(screen.getByRole("button", { name: "退出登录" }));
    expect(await screen.findByText("退出失败，请重试")).toBeInTheDocument();
    expect(loggedOut).not.toHaveBeenCalled();
    expect(screen.getByRole("heading", { name: "运维工作区", level: 1 })).toBeInTheDocument();
  });

  it("removes the closed mobile drawer from focus order and makes the background inert while open", async () => {
    vi.spyOn(window, "matchMedia").mockImplementation(query => ({
      matches: query === "(max-width: 768px)", media: query, onchange: null,
      addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn(), dispatchEvent: () => false,
    }));
    const user = userEvent.setup();
    const { container } = mount(bootstrap({ ...administrator, id: "op", role: "OPERATOR", nodeIds: ["n"] }));
    await screen.findByRole("heading", { name: "运维工作区", level: 1 });
    const sidebar = container.querySelector(".sidebar");
    expect(sidebar).toHaveAttribute("inert");
    expect(sidebar).toHaveAttribute("aria-hidden", "true");
    expect(screen.queryByRole("link", { name: "Linux 语句速查" })).not.toBeInTheDocument();
    const trigger = screen.getByRole("button", { name: "打开导航" });
    await user.click(trigger);
    expect(screen.getByRole("dialog", { name: "工作区导航" })).toHaveAttribute("aria-modal", "true");
    expect(container.querySelector(".workspace")).toHaveAttribute("inert");
    // jsdom does not apply the mocked media query to stylesheet media rules.
    expect(sidebar?.querySelector('[aria-label="关闭导航"]')).toHaveFocus();
    await user.keyboard("{Escape}");
    expect(sidebar).toHaveAttribute("inert");
    expect(container.querySelector(".workspace")).not.toHaveAttribute("inert");
    expect(trigger).toHaveFocus();
  });

  it("does not repeat the section title in the first-login header breadcrumb", () => {
    mount(bootstrap({ ...administrator, loginResetRequired: true }));
    expect(within(screen.getByRole("banner")).getAllByText("账号安全")).toHaveLength(1);
  });
});
