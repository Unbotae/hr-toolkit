import { act, render, screen, waitFor } from "@testing-library/react";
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

const centerAccount = { id: "administrator", username: "Administrator", displayName: "系统管理员", role: "ADMINISTRATOR",
  state: "ACTIVE", nodeIds: [], features: [], loginResetRequired: false, secondaryResetRequired: false };
function centerState(extra: Record<string, unknown> = {}) {
  return { runtimeRole: "CENTER", authenticated: true, initializationState: "READY", username: "Administrator",
    csrfToken: "center-csrf", role: "ADMINISTRATOR", loginResetRequired: false, secondaryResetRequired: false,
    account: centerAccount, ...extra };
}
function mountCenter(path = "/") {
  return render(<MemoryRouter initialEntries={[path]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);
}

describe("RootApp center role routing", () => {
  afterEach(() => vi.restoreAllMocks());

  it.each([
    ["unknown role", { role: "UNKNOWN" }],
    ["missing account", { account: undefined }],
  ])("fails closed for %s without issuing management or operational requests", async (_name, overrides) => {
    const fetchMock = vi.spyOn(window, "fetch").mockReturnValue(jsonResponse(centerState(overrides)));
    mountCenter("/admin/accounts");
    expect(await screen.findByRole("alert")).toHaveTextContent("账号授权信息不完整");
    expect(screen.queryByRole("button", { name: "新建账号" })).not.toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "资源使用" })).not.toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("mounts real admin accounts requests without calling legacy operational endpoints", async () => {
    const calls: string[] = [];
    vi.spyOn(window, "fetch").mockImplementation((input) => {
      const path = new URL(String(input)).pathname; calls.push(path);
      if (path === "/api/bootstrap") return jsonResponse(centerState());
      if (path === "/api/admin/accounts") return jsonResponse([centerAccount]);
      if (path === "/api/admin/nodes") return jsonResponse([]);
      return jsonResponse({ error: { code: "NOT_FOUND" } }, 404);
    });
    mountCenter();
    expect(await screen.findByRole("heading", { name: "账号", level: 1 })).toBeInTheDocument();
    expect(await screen.findByRole("rowheader", { name: "Administrator" })).toBeInTheDocument();
    expect(calls).toEqual(expect.arrayContaining(["/api/bootstrap", "/api/admin/accounts", "/api/admin/nodes"]));
    expect(calls.every(path => ["/api/bootstrap", "/api/admin/accounts", "/api/admin/nodes"].includes(path))).toBe(true);
    expect(screen.queryByRole("heading", { name: "资源使用" })).not.toBeInTheDocument();
    expect(screen.getByRole("img", { name: "新人力" })).toBeInTheDocument();
  });

  it("routes a zero-rights operator away from admin and legacy paths with no global inventory calls", async () => {
    const account = { ...centerAccount, id: "operator", username: "alice", displayName: "实施甲", role: "OPERATOR", nodeIds: ["assigned-node"] };
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(input => new URL(String(input)).pathname === "/api/nodes"
      ? jsonResponse([{ id: "assigned-node", name: "应用服务器", lifecycle: "PAIRED", online: true, lastSeenAt: null }])
      : jsonResponse(centerState({ runtimeEdition: "MAINTENANCE", role: "OPERATOR", username: "alice", account })));
    const user = userEvent.setup();
    mountCenter("/admin/accounts");
    expect(await screen.findByRole("heading", { name: "运维工作区", level: 1 })).toBeInTheDocument();
    expect(screen.getByText("无可用业务功能")).toBeInTheDocument();
    expect(await screen.findByRole("option", { name: /应用服务器/ })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "账号" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "新建账号" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("link", { name: "Linux 语句速查" }));
    expect(await screen.findByRole("searchbox", { name: "搜索 Linux 命令" })).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(fetchMock.mock.calls.every(([url]) => ["/api/bootstrap", "/api/nodes"].includes(new URL(String(url)).pathname))).toBe(true);
  });

  it("completes first-login steps in order and rechecks bootstrap after each real POST", async () => {
    let stage = 0;
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation((input, init) => {
      const path = new URL(String(input)).pathname;
      if (path === "/api/bootstrap") return jsonResponse(centerState({ loginResetRequired: stage === 0,
        secondaryResetRequired: stage < 2, account: { ...centerAccount, loginResetRequired: stage === 0, secondaryResetRequired: stage < 2 } }));
      if (path === "/api/account/change-password") { stage = 1; return Promise.resolve(new Response(null, { status: 204 })); }
      if (path === "/api/account/setup-secondary") { stage = 2; return Promise.resolve(new Response(null, { status: 204 })); }
      if (path === "/api/admin/accounts") return jsonResponse([centerAccount]);
      if (path === "/api/admin/nodes") return jsonResponse([]);
      return jsonResponse({ error: { code: "NOT_FOUND" } }, 404);
    });
    const user = userEvent.setup();
    mountCenter();
    expect(await screen.findByRole("heading", { name: "修改初始登录密码" })).toBeInTheDocument();
    expect(screen.queryByLabelText("二级密码", { exact: true })).not.toBeInTheDocument();
    await user.type(screen.getByLabelText("当前登录密码", { exact: true }), "fixture-initial");
    await user.type(screen.getByLabelText("新登录密码", { exact: true }), "fixture-changed");
    await user.type(screen.getByLabelText("确认新登录密码", { exact: true }), "fixture-changed");
    await user.click(screen.getByRole("button", { name: "修改登录密码" }));
    expect(await screen.findByRole("heading", { name: "设置个人二级密码" })).toBeInTheDocument();
    await user.type(screen.getByLabelText("登录密码", { exact: true }), "fixture-changed");
    await user.type(screen.getByLabelText("二级密码", { exact: true }), "fixture-secondary");
    await user.type(screen.getByLabelText("确认二级密码", { exact: true }), "fixture-secondary");
    await user.click(screen.getByRole("button", { name: "设置二级密码" }));
    expect(await screen.findByRole("heading", { name: "账号", level: 1 })).toBeInTheDocument();
    const posts = fetchMock.mock.calls.filter(([, init]) => init?.method === "POST");
    expect(posts.map(([url]) => new URL(String(url)).pathname)).toEqual(["/api/account/change-password", "/api/account/setup-secondary"]);
    expect(JSON.parse(String(posts[0][1]?.body))).toEqual({ currentPassword: "fixture-initial", newPassword: "fixture-changed" });
    expect(JSON.parse(String(posts[1][1]?.body))).toEqual({ loginPassword: "fixture-changed", secondaryPassword: "fixture-secondary" });
    expect(posts.every(([, init]) => (init?.headers as Record<string, string>)["X-CSRF-Token"] === "center-csrf")).toBe(true);
    expect(fetchMock.mock.calls.filter(([url]) => new URL(String(url)).pathname === "/api/bootstrap")).toHaveLength(3);
  });

  it("returns center sessions to login on SESSION_EXPIRED without exposing legacy menus", async () => {
    vi.spyOn(window, "fetch").mockImplementation((input) => {
      if (new URL(String(input)).pathname === "/api/bootstrap") return jsonResponse(centerState());
      return jsonResponse({ error: { code: "SESSION_EXPIRED", message: "登录已失效" } }, 401);
    });
    mountCenter();
    expect(await screen.findByRole("heading", { name: "登录工作台" })).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "资源使用" })).not.toBeInTheDocument();
  });

  it("does not resurrect an authenticated workspace or legacy recovery after expiry during initial bootstrap", async () => {
    let finish!: (response: Response) => void;
    let finishFresh!: (response: Response) => void;
    const fetchMock = vi.spyOn(window, "fetch")
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }))
      .mockImplementationOnce(() => new Promise(resolve => { finishFresh = resolve; }));
    mountCenter();
    await waitFor(() => expect(finish).toBeDefined());
    act(() => window.dispatchEvent(new Event("hr-toolkit:session-expired")));
    await waitFor(() => expect(finishFresh).toBeDefined());
    await act(async () => finish(new Response(JSON.stringify(centerState()), { status: 200 })));
    expect(screen.getByRole("status")).toHaveTextContent("正在连接工作台");
    expect(screen.queryByRole("button", { name: "忘记密码" })).not.toBeInTheDocument();
    await act(async () => finishFresh(new Response(JSON.stringify(centerState()), { status: 200 })));
    expect(await screen.findByRole("heading", { name: "登录工作台" })).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "账号", level: 1 })).not.toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: "忘记密码" }));
    expect(await screen.findByRole("heading", { name: "密码帮助" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "下一步" })).not.toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(fetchMock.mock.calls.every(([url]) => new URL(String(url)).pathname === "/api/bootstrap")).toBe(true);
  });

  it("keeps recovery unavailable when an unknown runtime bootstrap recheck also expires", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(() => jsonResponse({ error: {
      code: "SESSION_EXPIRED", message: "登录状态暂时无法确认",
    } }, 401));
    mountCenter();
    expect(await screen.findByText("无法连接工作台")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "忘记密码" })).not.toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it.each(["LEGACY", "OTHER", null])("rejects an unrecognized bootstrap runtime %s without enabling local legacy mode", async runtimeRole => {
    const fetchMock = vi.spyOn(window, "fetch").mockReturnValue(jsonResponse({
      authenticated: false, initializationState: "READY", runtimeRole,
    }));
    mountCenter();
    expect(await screen.findByText("无法连接工作台")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "忘记密码" })).not.toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it.each(["loading", "error"])("retains verified CENTER password-help context after expiry during refresh %s", async phase => {
    let finish!: (response: Response) => void;
    const fetchMock = vi.spyOn(window, "fetch")
      .mockReturnValueOnce(jsonResponse(centerState({ role: "UNKNOWN" })))
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    mountCenter();
    await userEvent.setup().click(await screen.findByRole("button", { name: "重新读取" }));
    await waitFor(() => expect(finish).toBeDefined());
    if (phase === "error") {
      await act(async () => finish(new Response(JSON.stringify({ error: { message: "offline" } }), { status: 503 })));
      expect(await screen.findByText("无法连接工作台")).toBeInTheDocument();
    } else expect(screen.getByRole("status")).toHaveTextContent("正在连接工作台");
    act(() => window.dispatchEvent(new Event("hr-toolkit:session-expired")));
    await userEvent.setup().click(await screen.findByRole("button", { name: "忘记密码" }));
    expect(await screen.findByRole("heading", { name: "密码帮助" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "下一步" })).not.toBeInTheDocument();
    if (phase === "loading") await act(async () => finish(new Response(JSON.stringify(centerState()), { status: 200 })));
    expect(screen.getByRole("heading", { name: "密码帮助" })).toBeInTheDocument();
    expect(fetchMock.mock.calls.every(([url]) => new URL(String(url)).pathname === "/api/bootstrap")).toBe(true);
  });

  it("opens legacy recovery only after a successful legacy bootstrap", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockReturnValue(jsonResponse({ authenticated: false, initializationState: "READY" }));
    mountCenter();
    await userEvent.setup().click(await screen.findByRole("button", { name: "忘记密码" }));
    expect(await screen.findByRole("button", { name: "下一步" })).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

});

it("passes CENTER runtime role to password help after anonymous bootstrap", async () => {
  const fetchMock = vi.spyOn(window, "fetch").mockReturnValue(jsonResponse({ authenticated: false, runtimeRole: "CENTER", initializationState: "READY" }));
  mountCenter();
  await userEvent.setup().click(await screen.findByRole("button", { name: "忘记密码" }));
  expect(await screen.findByRole("heading", { name: "密码帮助" })).toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "下一步" })).not.toBeInTheDocument();
  expect(fetchMock).toHaveBeenCalledTimes(1);
  vi.restoreAllMocks();
});
