import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type MiddlewareControlView } from "../api/client";
import { MiddlewareControlPage } from "./MiddlewareControlPage";

function view(overrides: Partial<MiddlewareControlView> = {}): MiddlewareControlView {
  return {
    collectedAt: "2026-09-27T02:00:00Z",
    tomcat: { available: true, home: "/app/hr3/tomcat", status: "RUNNING", port: 8082, user: "appuser", error: null },
    redis: { available: true, host: "127.0.0.1", port: 6381, database: 0, status: "RUNNING", error: null, lastMessage: null },
    operation: null,
    ...overrides,
  };
}

describe("MiddlewareControlPage", () => {
  afterEach(() => { vi.restoreAllMocks(); vi.useRealTimers(); });

  it("places the compact Redis controls before Tomcat without issuing operations", async () => {
    vi.spyOn(api, "middlewareStatus").mockResolvedValue(view());
    const operate = vi.spyOn(api, "operateTomcat");
    const flush = vi.spyOn(api, "flushRedis");
    render(<MiddlewareControlPage csrfToken="csrf" unlocked />);
    const redis = await screen.findByRole("region", { name: "Redis" });
    const tomcat = screen.getByRole("region", { name: "Tomcat" });
    expect(redis.nextElementSibling).toBe(tomcat);
    expect(operate).not.toHaveBeenCalled();
    expect(flush).not.toHaveBeenCalled();
    expect(screen.getByText("暂无执行日志")).toBeInTheDocument();
  });

  it("shows independent Tomcat and Redis status in one workbench", async () => {
    vi.spyOn(api, "middlewareStatus").mockResolvedValue(view());
    render(<MiddlewareControlPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    expect(await screen.findByRole("heading", { name: "Tomcat" })).toBeInTheDocument();
    expect(screen.getByText("/app/hr3/tomcat")).toBeInTheDocument();
    expect(screen.getByText("8082")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Redis" })).toBeInTheDocument();
    expect(screen.getByText("127.0.0.1:6381")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "重启 Tomcat" })).toBeEnabled();
  });

  it("confirms a restart and displays operation stages and catalina output", async () => {
    vi.spyOn(api, "middlewareStatus").mockResolvedValue(view());
    vi.spyOn(api, "operateTomcat").mockResolvedValue(view({
      catalina: { text: "Server startup in 42183 ms", source: "MIDDLEWARE", action: "RESTART", startedAt: "2026-09-27T02:00:01Z", state: "SUCCEEDED" },
      operation: {
        id: "op-1", action: "RESTART", status: "SUCCEEDED", message: "重启 Tomcat 完成",
        startedAt: "2026-09-27T02:00:00Z", finishedAt: "2026-09-27T02:00:10Z",
        stages: [
          { key: "TOMCAT", status: "SUCCEEDED", message: "Tomcat 进程和端口已就绪", updatedAt: "2026-09-27T02:00:04Z" },
          { key: "APPLICATION", status: "SUCCEEDED", message: "HR 应用已响应", updatedAt: "2026-09-27T02:00:09Z" },
          { key: "FRONTEND", status: "SUCCEEDED", message: "前端入口文件已就绪", updatedAt: "2026-09-27T02:00:10Z" },
        ],
        log: "Running startup script",
      },
    }));
    const user = userEvent.setup();
    render(<MiddlewareControlPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    await user.click(await screen.findByRole("button", { name: "重启 Tomcat" }));
    expect(screen.getByRole("dialog", { name: "确认重启 Tomcat" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "确认重启" }));

    await waitFor(() => expect(api.operateTomcat).toHaveBeenCalledWith(
      "restart", "csrf", "window-a", "unlock"));
    expect(await screen.findByText("HR 应用已响应")).toBeInTheDocument();
    expect(screen.getByText("Server startup in 42183 ms")).toBeInTheDocument();
  });

  it("requires unlock before an operation and clears only the configured Redis database", async () => {
    vi.spyOn(api, "middlewareStatus").mockResolvedValue(view());
    vi.spyOn(api, "flushRedis").mockResolvedValue(view({
      redis: { ...view().redis, lastMessage: "缓存清理成功" },
    }));
    const requireUnlock = vi.fn();
    const user = userEvent.setup();
    const { rerender } = render(<MiddlewareControlPage csrfToken="csrf" unlocked={false} unlockToken="" windowId="window-a"
      onRequireUnlock={requireUnlock} />);

    await user.click(await screen.findByRole("button", { name: "清理缓存" }));
    expect(requireUnlock).toHaveBeenCalledOnce();

    rerender(<MiddlewareControlPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a"
      onRequireUnlock={requireUnlock} />);
    await user.click(screen.getByRole("button", { name: "清理缓存" }));
    expect(screen.getByRole("dialog", { name: "确认清理 Redis 缓存" })).toHaveTextContent("DB 0");
    await user.click(screen.getByRole("button", { name: "确认清理" }));
    await waitFor(() => expect(api.flushRedis).toHaveBeenCalledWith("csrf", "window-a", "unlock", true));
    expect(await screen.findByText("缓存清理成功")).toBeInTheDocument();
  });

  it("downloads the exact visible systemd excerpt under the bound unit name", async () => {
    const text = "2026-12-07 hr1 专用服务\r\n";
    vi.spyOn(api, "middlewareStatus").mockResolvedValue(view({
      catalina: { source: "WAR", action: "START", state: "FAILED", startedAt: "2026-12-07T00:00:00Z",
        text, unit: "hr1.service", logSource: "JOURNAL" },
    }));
    const create = vi.fn((_blob: Blob) => "blob:local-test");
    const revoke = vi.fn();
    vi.stubGlobal("URL", Object.assign(class extends URL {}, { createObjectURL: create, revokeObjectURL: revoke }));
    const click = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) {
      expect(this.download).toBe("hr1.service.journal.log");
    });
    try {
      render(<MiddlewareControlPage csrfToken="csrf" unlocked />);
      expect(await screen.findByText("systemd 服务日志 · hr1.service")).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "下载日志" }));
      expect(click).toHaveBeenCalledOnce();
      const blob = create.mock.calls[0][0];
      const saved = await new Promise(resolve => {
        const reader = new FileReader();
        reader.onload = () => resolve(reader.result);
        reader.readAsText(blob);
      });
      expect(saved).toBe(text);
      await waitFor(() => expect(revoke).toHaveBeenCalledWith("blob:local-test"), { timeout: 2000 });
    } finally { vi.unstubAllGlobals(); }
  });

  it("keeps Redis usable when Tomcat is unavailable", async () => {
    vi.spyOn(api, "middlewareStatus").mockResolvedValue(view({
      tomcat: { available: false, home: null, status: "UNAVAILABLE", port: null, user: null,
        error: "当前项目未配置可控制的 Tomcat" },
    }));
    render(<MiddlewareControlPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    expect(await screen.findByText("当前项目未配置可控制的 Tomcat")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "启动 Tomcat" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "清理缓存" })).toBeEnabled();
  });
});
