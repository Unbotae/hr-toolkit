import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { api } from "../api/client";

const capabilitySnapshot = {
  "logs.read": { key: "logs.read", available: true, reasonCode: "AVAILABLE", reason: "可用", lastVerifiedAt: null, dependencies: [] },
  "db.terminal": { key: "db.terminal", available: true, reasonCode: "AVAILABLE", reason: "可用", lastVerifiedAt: null, dependencies: [] },
  "db.update": { key: "db.update", available: true, reasonCode: "AVAILABLE", reason: "可用", lastVerifiedAt: null, dependencies: [] },
};

function renderApp(initialEntry = "/server/status", node?: { name: string; home: string; operator: string }) {
  vi.spyOn(api, "initializationDraft").mockResolvedValue({
    state: "READY",
    project: { applicationName: "HR2", middlewareType: "TOMCAT", databaseType: "DM", redisEnabled: true, interfaceEnabled: false },
    applicationConfig: {},
    paths: { uploadDirectory: "/work/uploads", backupDirectory: "/work/backups", packageDirectory: "/work/packages", injectionDirectory: "/work/injected" },
  });
  vi.spyOn(api, "capabilities").mockResolvedValue(capabilitySnapshot);
  vi.spyOn(api, "resourceMetrics").mockResolvedValue({
    range: "60s", startAt: 0, endAt: 60_000, gapThresholdMillis: 15_000, cpuCores: 4,
    current: { timestamp: 60_000, cpuPercent: 10, memoryPercent: 20, memoryUsedBytes: 20, memoryTotalBytes: 100, cpuError: null, memoryError: null },
    cpuSeries: [], memorySeries: [], disks: [], selectedDiskId: null, diskError: null,
    logUsage: { bytes: null, sampledAt: null, error: "应用日志目录未配置" }, logSeries: [], historyError: null,
  });
  vi.spyOn(api, "hostEnvironment").mockResolvedValue({
    collectedAt: "2026-09-26T08:30:00Z",
    system: { hostname: "hr3", operatingSystem: "Linux", operatingSystemVersion: "1", kernelVersion: "5.10", architecture: "x86_64", ipAddresses: [], currentUser: "appuser", error: null },
    hardware: { cpuModel: "CPU", cpuCores: 4, memoryTotalBytes: 100, disks: [], error: null },
    javaRuntime: { version: "1.8", vendor: "OpenJDK", home: "/java", virtualMachine: "JVM", inputArguments: "", error: null },
    commands: [],
  });
  vi.spyOn(api, "notifications").mockResolvedValue({ unreadCount: 0, events: [], storageError: null });
  return render(
    <MemoryRouter initialEntries={[initialEntry]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
      <App csrfToken="csrf-token" node={node} />
    </MemoryRouter>,
  );
}

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve(new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  }));
}

describe("App", () => {
  it("places the node return link in the sidebar and explains how to enable the maintenance package", async () => {
    const user = userEvent.setup();
    renderApp("/server/status", { name: "验收节点", home: "/hr-toolkit/", operator: "administrator" });
    expect(within(screen.getByRole("navigation", { name: "主导航" })).getByRole("link", { name: "返回服务器清单" }))
      .toHaveAttribute("href", "/hr-toolkit/");
    await user.click(screen.getByRole("button", { name: "启用运维包" }));
    const dialog = screen.getByRole("dialog", { name: "启用运维包" });
    expect(within(dialog).getByText(/启动本节点的临时运维进程/)).toBeInTheDocument();
  });
  it("uses the company brand and original scroll log icon in the application shell", async () => {
    renderApp();
    expect(screen.getByRole("img", { name: "新人力" })).toBeInTheDocument();
    expect(screen.getByText("实施控制台")).toBeInTheDocument();
    expect(screen.queryByText("HR 运维工作台")).not.toBeInTheDocument();
    const logLink = await screen.findByRole("link", { name: "日志中心" });
    expect(logLink.querySelector(".lucide-scroll-text")).not.toBeNull();
  });

  it("shows the requested operation and a close control in the unlock prompt", async () => {
    const user = userEvent.setup(); renderApp();
    const trigger = await screen.findByRole("button", { name: "数据库终端，输入二级密码后可用" });
    await user.click(trigger);
    const dialog = screen.getByRole("dialog", { name: "请先解锁二级功能" });
    expect(within(dialog).getByText("数据库终端", { exact: true })).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "关闭提示" }));
    await waitFor(() => expect(screen.queryByRole("dialog", { name: "请先解锁二级功能" })).not.toBeInTheDocument());
    await waitFor(() => expect(trigger).toHaveFocus());
  });

  it("keeps keyboard focus inside the password dialog and cancels without unlocking", async () => {
    const user = userEvent.setup(); renderApp();
    const trigger = screen.getByRole("button", { name: "二级功能未解锁" });
    await user.click(trigger);
    const dialog = screen.getByRole("dialog", { name: "解锁运维操作" });
    await user.click(within(dialog).getByRole("button", { name: "取消" }));
    await waitFor(() => expect(trigger).toHaveFocus());
    await user.click(trigger);
    const reopened = screen.getByRole("dialog", { name: "解锁运维操作" });
    within(reopened).getByRole("button", { name: "取消" }).focus();
    await user.tab();
    expect(within(reopened).getByRole("button", { name: "关闭解锁窗口" })).toHaveFocus();
    await user.keyboard("{Escape}");
    await waitFor(() => expect(trigger).toHaveFocus());
    expect(screen.queryByRole("button", { name: "二级功能已解锁，点击锁定" })).not.toBeInTheDocument();
  });
  it("offers a centered immediate unlock action for a locked operation", async () => {
    const user = userEvent.setup(); renderApp();
    await user.click(await screen.findByRole("button", { name: "数据库终端，输入二级密码后可用" }));
    expect(screen.getByRole("dialog", { name: "请先解锁二级功能" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "立即解锁" }));
    expect(screen.queryByRole("dialog", { name: "请先解锁二级功能" })).not.toBeInTheDocument();
    expect(screen.getByRole("dialog", { name: "解锁运维操作" })).toBeInTheDocument();
  });
  afterEach(() => vi.restoreAllMocks());

  it("opens on resource usage with the configured project identity", async () => {
    renderApp();

    expect(screen.getByRole("heading", { name: "资源使用" })).toBeInTheDocument();
    expect(await screen.findByText("HR2")).toBeInTheDocument();
    expect(screen.queryByText("HR3 测试系统")).not.toBeInTheDocument();
    expect(screen.getByRole("navigation", { name: "主导航" })).toHaveAttribute("data-collapsed", "false");
    expect(screen.getByText("数据库终端")).toBeInTheDocument();
  });

  it("navigates between server information tabs", async () => {
    const user = userEvent.setup();
    renderApp();

    await user.click(screen.getByRole("tab", { name: "主机环境" }));

    expect(await screen.findByRole("heading", { name: "主机环境" })).toBeInTheDocument();
    expect(screen.getByText("hr3")).toBeInTheDocument();
  });

  it("collapses the sidebar", async () => {
    const user = userEvent.setup();
    renderApp();

    await user.click(screen.getByRole("button", { name: "折叠侧栏" }));

    expect(screen.getByRole("navigation", { name: "主导航" })).toHaveAttribute("data-collapsed", "true");
    expect(screen.getByRole("button", { name: "展开侧栏" })).toBeInTheDocument();
  });

  it("opens and closes the alerts drawer", async () => {
    const user = userEvent.setup();
    renderApp();

    await user.click(await screen.findByRole("button", { name: "查看提醒，无未读" }));
    expect(screen.getByRole("dialog", { name: "提醒" })).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "关闭提醒" }));
    expect(screen.queryByRole("dialog", { name: "提醒" })).not.toBeInTheDocument();
  });

  it("opens the secondary password dialog", async () => {
    const user = userEvent.setup();
    renderApp();

    await user.click(screen.getByRole("button", { name: "二级功能未解锁" }));
    expect(screen.getByRole("dialog", { name: "解锁运维操作" })).toBeInTheDocument();
    expect(screen.getByLabelText("二级密码")).toHaveFocus();
  });

  it("does not mount a risk workspace when its URL is opened before unlocking", async () => {
    const backupSpy = vi.spyOn(api, "databaseBackup");
    const user = userEvent.setup();
    renderApp("/database/backup");

    expect(await screen.findByRole("heading", { name: "数据库备份已锁定" })).toBeInTheDocument();
    expect(backupSpy).not.toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: "输入二级密码" }));
    expect(screen.getByRole("dialog", { name: "解锁运维操作" })).toBeInTheDocument();
  });

  it("shows the backend capability reason for an unavailable operation", async () => {
    vi.spyOn(api, "capabilities").mockResolvedValue({
      "db.backup.mode": {
        key: "db.backup.mode",
        available: false,
        reasonCode: "DATABASE_SSH_NOT_VERIFIED",
        reason: "未验证数据库服务器 SSH 与备份目录",
        lastVerifiedAt: null,
        dependencies: ["database.ssh"],
      },
    });
    render(
      <MemoryRouter initialEntries={["/server/status"]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
        <App csrfToken="csrf-token" />
      </MemoryRouter>,
    );

    expect(await screen.findByRole("button", { name: "数据库备份，未验证数据库服务器 SSH 与备份目录" })).toBeInTheDocument();
  });

  it("unlocks risk operations for this browser window", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(() =>
      jsonResponse({ unlocked: true, unlockToken: "unlock-token" }),
    );
    const user = userEvent.setup();
    renderApp();

    await user.click(screen.getByRole("button", { name: "二级功能未解锁" }));
    await user.type(screen.getByLabelText("二级密码"), "secondary-secret");
    await user.click(screen.getByRole("button", { name: "解锁运维操作" }));

    await waitFor(() => expect(screen.getByRole("button", { name: "二级功能已解锁，点击锁定" })).toBeInTheDocument());
    expect(window.sessionStorage.getItem("hr-unlock-token")).toBe("unlock-token");
    expect(fetchMock.mock.calls[0][1]).toMatchObject({
      method: "POST",
      headers: expect.objectContaining({ "X-CSRF-Token": "csrf-token" }),
    });
  });

  it("keeps the dialog open and shows an incorrect-password error", async () => {
    vi.spyOn(window, "fetch").mockImplementation(() =>
      jsonResponse({ error: { message: "二级密码错误" } }, 401),
    );
    const user = userEvent.setup();
    renderApp();

    await user.click(screen.getByRole("button", { name: "二级功能未解锁" }));
    await user.type(screen.getByLabelText("二级密码"), "wrong");
    await user.click(screen.getByRole("button", { name: "解锁运维操作" }));

    expect(await within(screen.getByRole("dialog", { name: "解锁运维操作" })).findByRole("alert")).toHaveTextContent("二级密码错误");
    expect(screen.getByRole("dialog", { name: "解锁运维操作" })).toBeInTheDocument();
    expect(window.sessionStorage.getItem("hr-unlock-token")).toBeNull();
  });

  it("restores a valid unlock grant after refresh and actively locks it", async () => {
    window.sessionStorage.setItem("hr-browser-window-id", "window-a");
    window.sessionStorage.setItem("hr-unlock-token", "unlock-token");
    const fetchMock = vi.spyOn(window, "fetch")
      .mockImplementationOnce(() => jsonResponse({ unlocked: true }))
      .mockImplementationOnce(() => Promise.resolve(new Response(null, { status: 204 })));
    const user = userEvent.setup();
    renderApp();

    const lockButton = await screen.findByRole("button", { name: "二级功能已解锁，点击锁定" });
    await user.click(lockButton);

    await waitFor(() => expect(screen.getByRole("button", { name: "二级功能未解锁" })).toBeInTheDocument());
    expect(window.sessionStorage.getItem("hr-unlock-token")).toBeNull();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it("resets the secondary password through the configured security question", async () => {
    const fetchMock = vi.spyOn(window, "fetch")
      .mockImplementationOnce(() => jsonResponse({ question: "项目名称" }))
      .mockImplementationOnce(() => Promise.resolve(new Response(null, { status: 204 })));
    const user = userEvent.setup();
    renderApp();

    await user.click(screen.getByRole("button", { name: "二级功能未解锁" }));
    await user.click(screen.getByRole("button", { name: "忘记密码" }));

    expect(await screen.findByRole("dialog", { name: "重置二级密码" })).toBeInTheDocument();
    expect(screen.getByText("项目名称")).toBeInTheDocument();
    await user.type(screen.getByLabelText("安全问题答案"), "HR3");
    await user.type(screen.getByLabelText("新二级密码"), "new-secondary");
    await user.type(screen.getByLabelText("确认二级密码"), "new-secondary");
    await user.click(screen.getByRole("button", { name: "确认重置" }));

    expect(await screen.findByText("二级密码已重置，请使用新密码解锁")).toBeInTheDocument();
    expect(screen.queryByRole("dialog", { name: "重置二级密码" })).not.toBeInTheDocument();
    expect(fetchMock.mock.calls[1][1]).toMatchObject({
      method: "POST",
      headers: expect.objectContaining({ "X-CSRF-Token": "csrf-token" }),
    });
  });
});
