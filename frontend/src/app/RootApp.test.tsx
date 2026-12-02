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

  it("offers the center administrator setup before login", async () => {
    vi.spyOn(window,"fetch").mockReturnValue(jsonResponse({mode:"center",authenticated:false,initializationState:"UNINITIALIZED"}));
    render(<MemoryRouter><RootApp /></MemoryRouter>);
    expect(await screen.findByRole("heading",{name:"设置主控管理员"})).toBeInTheDocument();
    expect(screen.getByLabelText("二级密码")).toBeInTheDocument();
  });

  it("shows login before exposing the console", async () => {
    vi.spyOn(window, "fetch").mockReturnValue(jsonResponse({ authenticated: false, initializationState: "UNINITIALIZED" }));

    render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);

    expect(await screen.findByRole("heading", { name: "登录工作台" })).toBeInTheDocument();
    expect(screen.queryByText("资源使用情况")).not.toBeInTheDocument();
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
