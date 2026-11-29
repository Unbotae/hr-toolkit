import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { RootApp } from "./RootApp";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve(new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  }));
}

describe("RootApp", () => {
  afterEach(() => vi.restoreAllMocks());

  it("shows login before exposing the console", async () => {
    vi.spyOn(window, "fetch").mockReturnValue(jsonResponse({ authenticated: false, initializationState: "UNINITIALIZED" }));

    render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);

    expect(await screen.findByRole("heading", { name: "登录工作台" })).toBeInTheDocument();
    expect(screen.queryByText("资源使用情况")).not.toBeInTheDocument();
  });

  it("sets up a fresh center administrator before showing the ordinary login", async () => {
    let configured = false;
    vi.spyOn(window, "fetch").mockImplementation((input, init) => {
      if (String(input).endsWith("api/bootstrap")) {
        return jsonResponse({ mode: "center", authenticated: false, initializationState: configured ? "READY" : "UNINITIALIZED" });
      }
      if (String(input).endsWith("api/center/setup") && init?.method === "POST") {
        expect(JSON.parse(String(init.body))).toEqual({ code: "test-code", username: "operator", password: "fixture-password" });
        configured = true;
        return Promise.resolve(new Response(null, { status: 204 }));
      }
      throw new Error("Unexpected request " + String(input));
    });
    const user = userEvent.setup();
    render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);
    expect(await screen.findByRole("heading", { name: "设置主控管理员" })).toBeInTheDocument();
    await user.type(screen.getByLabelText("首次设置码"), "test-code");
    await user.type(screen.getByLabelText("用户名"), "operator");
    await user.type(screen.getByLabelText("密码", { exact: true }), "fixture-password");
    await user.type(screen.getByLabelText("确认密码", { exact: true }), "fixture-password");
    await user.click(screen.getByRole("button", { name: "保存并前往登录" }));
    expect(await screen.findByRole("heading", { name: "登录工作台" })).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "服务器清单" })).not.toBeInTheDocument();
  });

  it("opens the application binding step after login", async () => {
    const fetchMock = vi.spyOn(window, "fetch")
      .mockReturnValueOnce(jsonResponse({ authenticated: false, initializationState: "UNINITIALIZED" }))
      .mockReturnValueOnce(jsonResponse({ authenticated: true, username: "admin", csrfToken: "csrf", initializationState: "UNINITIALIZED" }))
      .mockReturnValueOnce(jsonResponse({
        state: "UNINITIALIZED",
        project: { applicationName: null, middlewareType: null, databaseType: null, redisEnabled: false, interfaceEnabled: false },
        applicationConfig: {},
        paths: {
          uploadDirectory: "/work/uploads",
          backupDirectory: "/work/backups",
          packageDirectory: "/work/packages",
          injectionDirectory: "/work/packages/war-injected",
          workDirectoriesVerified: false,
          tomcatVerified: false,
        },
      }))

    const user = userEvent.setup();
    render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);
    await user.type(await screen.findByLabelText("用户名"), "admin");
    await user.type(screen.getByLabelText("密码"), "secret");
    await user.click(screen.getByRole("button", { name: "登录" }));

    expect(await screen.findByRole("heading", { name: "绑定应用" })).toBeInTheDocument();
    expect(screen.getByLabelText("系统配置文件application.yml路径")).toBeInTheDocument();
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(3));
  });

  it("enters the application when initialization is complete", async () => {
    vi.spyOn(window, "fetch").mockReturnValue(jsonResponse({
      authenticated: true,
      initializationState: "READY",
      username: "admin",
      csrfToken: "csrf",
    }));

    render(<MemoryRouter initialEntries={["/"]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);

    expect(await screen.findByRole("heading", { name: "资源使用" })).toBeInTheDocument();
  });

  it("registers a server from the center workspace with the current session", async () => {
    const node = { id: "node-1", name: "四川测试", address: "https://127.0.0.1:18443", registered: true };
    let registered = false;
    const requests = vi.spyOn(window, "fetch").mockImplementation((input, init) => {
      if (String(input).endsWith("api/bootstrap")) {
        return jsonResponse({ authenticated: true, mode: "center", initializationState: "READY", username: "admin", csrfToken: "center-csrf" });
      }
      if (String(input).endsWith("api/center/nodes") && init?.method === "POST") {
        expect(init.headers).toMatchObject({ "X-CSRF-Token": "center-csrf" });
        expect(JSON.parse(String(init.body))).toEqual({ name: node.name, address: node.address, code: "test-code" });
        registered = true;
        return jsonResponse(node);
      }
      if (String(input).endsWith("api/center/nodes")) return jsonResponse(registered ? [node] : []);
      throw new Error("Unexpected request " + String(input));
    });
    const user = userEvent.setup();
    render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);
    expect(await screen.findByRole("heading", { name: "服务器清单" })).toBeInTheDocument();
    await user.type(screen.getByLabelText("服务器名称"), node.name);
    await user.type(screen.getByLabelText("节点地址"), node.address);
    await user.type(screen.getByLabelText("登记码"), "test-code");
    await user.click(screen.getByRole("button", { name: "登记服务器" }));
    expect(await screen.findByText("四川测试")).toBeInTheDocument();
    expect(screen.getByText("已登记")).toBeInTheDocument();
    expect(screen.getByLabelText("登记码")).toHaveValue("");
    expect(requests).not.toHaveBeenCalledWith(expect.stringContaining("/api/metrics"), expect.anything());
  });

  it("returns to login when a protected request reports that the session expired", async () => {
    window.sessionStorage.setItem("hr-unlock-token", "expired-window-grant");
    vi.spyOn(window, "fetch").mockImplementation((input) => {
      if (String(input).includes("api/bootstrap")) return jsonResponse({ authenticated: true,
        initializationState: "READY", username: "admin", csrfToken: "csrf" });
      return jsonResponse({ error: { code: "AUTH_REQUIRED", message: "请先登录" } }, 401);
    });
    render(<MemoryRouter initialEntries={["/"]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);
    expect(await screen.findByRole("heading", { name: "登录工作台" })).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "资源使用" })).not.toBeInTheDocument();
    expect(window.sessionStorage.getItem("hr-unlock-token")).toBeNull();
  });
});
