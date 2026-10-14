import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { InitializationPage } from "./InitializationPage";
import { api } from "../api/client";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve(new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  }));
}

const moduleKeys = ["WORKSPACE", "DATABASE", "REDIS", "LOGS", "MIDDLEWARE", "FRONTEND", "WAR", "INTERFACE", "INJECTION", "FILES", "TERMINAL", "BACKUP"] as const;
const labels = ["工作目录", "数据库", "Redis", "应用日志", "中间件", "前端升级", "WAR升级", "接口升级", "WAR注入", "文件传输", "终端", "数据库备份"];

function view(overrides: Partial<{ bindingVerified: boolean; statuses: Record<string, string> }> = {}) {
  return {
    state: "DRAFT",
    project: { applicationName: "HR应用", middlewareType: "TOMCAT" as const, databaseType: "DM" as const, redisEnabled: true, interfaceEnabled: false },
    applicationConfig: { path: "/app/hr/application.yml", selectedDatabaseId: "dm-1", databaseType: "DM", databaseHost: "10.0.0.2", databasePort: 5236, databaseName: "HR", databaseUsername: "HR", redisHost: "127.0.0.1", redisPort: 6379, redisDatabase: 0, logDirectory: "/app/hr/logs" },
    paths: { uploadDirectory: "/actual/uploads", backupDirectory: "/actual/backups", packageDirectory: "/actual/packages", injectionDirectory: "/actual/injection", tomcatHome: "/app/tomcat" },
    bindingVerified: overrides.bindingVerified ?? true,
    modules: moduleKeys.map((key, index) => ({
      key,
      label: labels[index],
      status: (overrides.statuses?.[key] ?? "UNVERIFIED") as "UNVERIFIED" | "PASSED" | "FAILED" | "SKIPPED",
      message: "待验证",
      detail: null,
      verifiedAt: null,
      features: [],
    })),
  };
}

const detection = {
  applicationName: "HR应用",
  logDirectory: "/app/hr/logs",
  configFingerprint: "fingerprint",
  redis: { host: "127.0.0.1", port: 6379, database: 0, passwordConfigured: true, sourcePath: "spring.redis" },
  databases: [
    { id: "dm-1", type: "DM", host: "10.0.0.2", port: 5236, database: "HR", username: "HR", passwordConfigured: true, sourcePath: "spring.datasource" },
    { id: "mysql-1", type: "MYSQL", host: "10.0.0.3", port: 3306, database: "HR", username: "hr", passwordConfigured: true, sourcePath: "spring.datasource.hikari" },
  ],
};

function passedView() {
  return view({ statuses: Object.fromEntries(moduleKeys.map((key) => [key, "PASSED"])) });
}

describe("InitializationPage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("requires only application.yml path before binding and shows the bound summary", async () => {
    const bound = view();
    const fetchMock = vi.spyOn(window, "fetch").mockReturnValueOnce(jsonResponse({ view: bound, detection }));
    const user = userEvent.setup();

    render(<InitializationPage csrfToken="csrf-token" initialView={view({ bindingVerified: false })} />);

    expect(screen.getByRole("heading", { name: "绑定应用" })).toBeInTheDocument();
    expect(screen.queryByRole("checkbox", { name: /Redis/ })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "绑定应用" })).toBeDisabled();
    await user.type(screen.getByLabelText("application.yml 路径"), "/app/hr/application.yml");
    await user.click(screen.getByRole("button", { name: "绑定应用" }));

    expect(await screen.findByRole("heading", { name: "工作目录" })).toBeInTheDocument();
    expect(screen.getByText("/app/hr/logs")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "开始验证" })).toBeInTheDocument();
    expect(fetchMock.mock.calls[0][0]).toContain("api/init/bind");
    expect(JSON.parse(String(fetchMock.mock.calls[0][1]?.body))).toEqual({ path: "/app/hr/application.yml", applicationName: "HR应用", middlewareType: "TOMCAT", databaseType: "DM", interfaceEnabled: false });
  });

  it("selects one database candidate when the binding has multiple configurations", async () => {
    const unselected = view({ bindingVerified: false });
    const selected = view();
    vi.spyOn(window, "fetch")
      .mockReturnValueOnce(jsonResponse({ view: unselected, detection }))
      .mockReturnValueOnce(jsonResponse(selected));
    const user = userEvent.setup();

    render(<InitializationPage csrfToken="csrf-token" initialView={view({ bindingVerified: false })} />);
    await user.type(screen.getByLabelText("application.yml 路径"), "/app/application.yml");
    await user.click(screen.getByRole("button", { name: "绑定应用" }));

    expect(await screen.findByText("选择当前数据库")).toBeInTheDocument();
    await user.click(screen.getByLabelText(/MySQL.*10\.0\.0\.3/));
    await user.click(screen.getByRole("button", { name: "绑定当前数据库" }));
    expect(await screen.findByRole("button", { name: "开始验证" })).toBeInTheDocument();
  });

  it("keeps a failed module current and offers skip instead of auto-advancing", async () => {
    const failed = view({ statuses: { WORKSPACE: "FAILED" } });
    const fetchMock = vi.spyOn(window, "fetch")
      .mockReturnValueOnce(jsonResponse({ view: view(), detection }))
      .mockReturnValueOnce(jsonResponse(failed))
      .mockReturnValueOnce(jsonResponse(view({ statuses: { WORKSPACE: "SKIPPED" } })));
    const user = userEvent.setup();

    render(<InitializationPage csrfToken="csrf-token" initialView={view({ bindingVerified: false })} />);
    await user.type(screen.getByLabelText("application.yml 路径"), "/app/application.yml");
    await user.click(screen.getByRole("button", { name: "绑定应用" }));
    await user.click(await screen.findByRole("button", { name: "开始验证" }));

    expect(await screen.findByRole("button", { name: "重新验证" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "跳过该模块，下一步" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "工作目录" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "跳过该模块，下一步" }));
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(3));
    expect(screen.getByRole("heading", { name: "数据库" })).toBeInTheDocument();
  });

  it("enters settings mode on bound modules and completes without a security password", async () => {
    const complete = { ...view(), state: "READY" };
    const onCompleted = vi.fn();
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation((url) => String(url).includes("/complete") ? jsonResponse(complete) : jsonResponse({ hostname: "hr3", currentUser: "appuser" }));
    const user = userEvent.setup();

    render(<InitializationPage csrfToken="csrf-token" mode="settings" onCompleted={onCompleted} initialView={{ ...view(), modules: view().modules.map((module) => ({ ...module, status: "PASSED" as const, message: "已通过" })) }} />);
    expect(screen.getByRole("heading", { name: "工作目录" })).toBeInTheDocument();
    expect(screen.queryByLabelText("二级密码")).not.toBeInTheDocument();
    for (let index = 0; index < moduleKeys.length; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));
    await user.click(screen.getByRole("button", { name: "保存验证结果" }));
    const request = fetchMock.mock.calls.find(([url]) => String(url).includes("/complete"));
    expect(request?.[0]).toContain("api/settings/initialization/complete");
    expect(JSON.parse(String(request?.[1]?.body))).toEqual({ acceptUnavailable: false });
    await waitFor(() => expect(onCompleted).toHaveBeenCalledOnce());
  });

  it("embeds settings without a second full-screen rail and opens any module directly", async () => {
    const user = userEvent.setup();
    const { container } = render(<InitializationPage csrfToken="csrf" mode="settings" initialView={view()} />);
    expect(container.querySelector(".initialization-page--embedded")).not.toBeNull();
    expect(container.querySelector("main")).toBeNull();
    expect(container.querySelector(".setup-rail")).toBeNull();
    const middleware = screen.getByRole("button", { name: "5 中间件 未验证" });
    expect(middleware).toBeEnabled();
    await user.click(middleware);
    expect(screen.getByLabelText("Tomcat 安装目录")).toHaveValue("/app/tomcat");
  });

  it("keeps dirty settings across other module responses until each edit is verified", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(() => jsonResponse(passedView()));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={passedView()} />);
    fireEvent.change(screen.getByLabelText("文件上传目录"), { target: { value: "/edited/uploads" } });
    await user.click(screen.getByRole("button", { name: /^4 应用日志/ }));
    fireEvent.change(screen.getByLabelText("应用日志目录"), { target: { value: "/edited/logs" } });
    await user.click(screen.getByRole("button", { name: /^2 数据库/ }));
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^1 工作目录 未验证$/ })).toBeEnabled();
    expect(screen.getByRole("button", { name: /^4 应用日志 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^12 数据库备份/ }));
    await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("button", { name: "保存验证结果" })).toBeDisabled();
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes("/complete"))).toBe(false);

    await user.click(screen.getByRole("button", { name: /^1 工作目录/ }));
    expect(screen.getByLabelText("文件上传目录")).toHaveValue("/edited/uploads");
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^1 工作目录 已通过$/ })).toBeEnabled();
    expect(screen.getByRole("button", { name: /^4 应用日志 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^4 应用日志/ }));
    expect(screen.getByLabelText("应用日志目录")).toHaveValue("/edited/logs");
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^4 应用日志 已通过$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^12 数据库备份/ }));
    await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("button", { name: "保存验证结果" })).toBeEnabled();
    const requests = fetchMock.mock.calls.map(([, options]) => JSON.parse(String(options?.body)));
    expect(requests[1]).toMatchObject({ paths: { uploadDirectory: "/edited/uploads" } });
    expect(requests[2]).toMatchObject({ paths: { applicationLogDirectory: "/edited/logs" } });
  });

  it.each(["verify", "skip"] as const)("does not let an in-flight %s resolve newer edits in that module", async (action) => {
    let resolve!: (response: Response) => void;
    const fetchMock = vi.spyOn(window, "fetch")
      .mockReturnValueOnce(new Promise<Response>((done) => { resolve = done; }))
      .mockImplementation(() => jsonResponse(passedView()));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={passedView()} />);
    fireEvent.change(screen.getByLabelText("文件上传目录"), { target: { value: "/submitted/uploads" } });
    await user.click(screen.getByRole("button", { name: action === "verify" ? "开始验证" : "跳过该模块" }));
    fireEvent.change(screen.getByLabelText("文件上传目录"), { target: { value: "/newer/uploads" } });
    const response = passedView();
    if (action === "skip") response.modules[0].status = "SKIPPED";
    await act(async () => { resolve(await jsonResponse(response)); });
    expect(screen.getByRole("heading", { name: "工作目录" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /^1 工作目录 未验证$/ })).toBeEnabled();
    expect(screen.getByLabelText("文件上传目录")).toHaveValue("/newer/uploads");
    await user.click(screen.getByRole("button", { name: /^2 数据库/ }));
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^1 工作目录 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^12 数据库备份/ }));
    await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("button", { name: "保存验证结果" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: /^1 工作目录/ }));
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^1 工作目录 已通过$/ })).toBeEnabled();
    expect(JSON.parse(String(fetchMock.mock.calls[2][1]?.body))).toMatchObject({ paths: { uploadDirectory: "/newer/uploads" } });
  });

  it("preserves edits made in another module while verification is in flight", async () => {
    let resolve!: (response: Response) => void;
    vi.spyOn(window, "fetch").mockReturnValueOnce(new Promise<Response>((done) => { resolve = done; }));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={passedView()} />);
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    await user.click(screen.getByRole("button", { name: /^4 应用日志/ }));
    fireEvent.change(screen.getByLabelText("应用日志目录"), { target: { value: "/newer/logs" } });
    await act(async () => { resolve(await jsonResponse(passedView())); });
    expect(screen.getByRole("button", { name: /^1 工作目录 已通过$/ })).toBeEnabled();
    expect(screen.getByRole("button", { name: /^4 应用日志 未验证$/ })).toBeEnabled();
    expect(screen.getByLabelText("应用日志目录")).toHaveValue("/newer/logs");
  });

  it("keeps dirty values and their gate when the parent refreshes the server view", async () => {
    const user = userEvent.setup();
    const { rerender } = render(<InitializationPage csrfToken="csrf" mode="settings" initialView={passedView()} />);
    fireEvent.change(screen.getByLabelText("文件上传目录"), { target: { value: "/edited/uploads" } });
    rerender(<InitializationPage csrfToken="csrf" mode="settings" initialView={passedView()} />);
    expect(screen.getByLabelText("文件上传目录")).toHaveValue("/edited/uploads");
    expect(screen.getByRole("button", { name: /^1 工作目录 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^12 数据库备份/ }));
    await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("button", { name: "保存验证结果" })).toBeDisabled();
  });

  it("keeps another module dirty when skipping and accepts a current failed validation as failed", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation((url) => jsonResponse(view({ statuses: {
      ...Object.fromEntries(moduleKeys.map((key) => [key, "PASSED"])),
      ...(String(url).includes("/skip") ? { DATABASE: "SKIPPED" } : { WORKSPACE: "FAILED" }),
    } })));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={passedView()} />);
    fireEvent.change(screen.getByLabelText("文件上传目录"), { target: { value: "/bad/uploads" } });
    await user.click(screen.getByRole("button", { name: /^2 数据库/ }));
    await user.click(screen.getByRole("button", { name: "跳过该模块" }));
    expect(await screen.findByRole("button", { name: /^1 工作目录 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^1 工作目录/ }));
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^1 工作目录 验证失败$/ })).toBeEnabled();
    expect(screen.getByRole("button", { name: "重新验证" })).toBeEnabled();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it("loads the real draft, restores bound DB/Redis and backend directories", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation((url) => String(url).includes("/draft") ? jsonResponse(view()) : jsonResponse({ hostname: "hr3", currentUser: "appuser" }));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" />);
    expect(await screen.findByLabelText("文件上传目录")).toHaveValue("/actual/uploads");
    expect(fetchMock.mock.calls.some(([url]) => String(url).endsWith("/api/init/draft"))).toBe(true);
    await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("alert")).toHaveTextContent("请先验证");
    expect(screen.getByRole("button", { name: /^2 数据库 未验证$/ })).toBeDisabled();
  });

  it("lets settings return to binding and invalidates candidate detection on edits", async () => {
    vi.spyOn(window, "fetch").mockResolvedValue(await jsonResponse({ view: view({ bindingVerified: false }), detection }));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={view()} />);
    await user.click(screen.getByRole("button", { name: "更改绑定" }));
    expect(screen.getByRole("heading", { name: "绑定应用" })).toBeInTheDocument();
    await user.type(screen.getByLabelText("application.yml 路径"), "/app/application.yml");
    await user.click(screen.getByRole("button", { name: "绑定应用" }));
    expect(await screen.findByText("选择当前数据库")).toBeInTheDocument();
    await user.type(screen.getByLabelText("application.yml 路径"), ".new");
    expect(screen.queryByText("选择当前数据库")).not.toBeInTheDocument();
  });

  it("includes middleware paths and invalidates verification after editing", async () => {
    const draft = view({ statuses: { WORKSPACE: "PASSED", DATABASE: "PASSED", REDIS: "PASSED", LOGS: "PASSED" } });
    const fetchMock = vi.spyOn(window, "fetch").mockResolvedValue(await jsonResponse(view({ statuses: { ...Object.fromEntries(moduleKeys.map((key) => [key, "PASSED"])) } })));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" initialView={draft} />);
    for (let index = 0; index < 4; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("heading", { name: "中间件" })).toBeInTheDocument();
    expect(screen.getByLabelText("Tomcat 安装目录")).toHaveValue("/app/tomcat");
    expect(screen.getByLabelText("应用启动等待（秒）")).toHaveValue(900);
    await user.clear(screen.getByLabelText("应用启动等待（秒）"));
    await user.type(screen.getByLabelText("应用启动等待（秒）"), "1800");
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(JSON.parse(String(fetchMock.mock.calls[0][1]?.body))).toMatchObject({ middlewareType: "TOMCAT", paths: { tomcatHome: "/app/tomcat", tomcatStartupTimeoutSeconds: 1800 } });
    await user.type(screen.getByLabelText("Tomcat 安装目录"), "2");
    await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("alert")).toHaveTextContent("请先验证");
  });

  it("scopes LOGS and FILES fields to their module", async () => {
    const user = userEvent.setup();
    const draft = view({ statuses: { WORKSPACE: "PASSED", DATABASE: "PASSED", REDIS: "PASSED" } });
    render(<InitializationPage csrfToken="csrf" initialView={draft} />);
    for (let index = 0; index < 3; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("heading", { name: "应用日志" })).toBeInTheDocument();
    expect(screen.getByLabelText("应用日志目录")).toHaveValue("/app/hr/logs");
    expect(screen.queryByLabelText("文件上传目录")).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /1 工作目录/ }));
    expect(screen.getByRole("heading", { name: "工作目录" })).toBeInTheDocument();
    expect(screen.queryByLabelText("应用日志目录")).not.toBeInTheDocument();
  });

  it("requires Chinese-compatible security fields and confirmation before completing", async () => {
    const statuses = Object.fromEntries(moduleKeys.map((key) => [key, "PASSED"]));
    const ready = view({ statuses: { ...statuses, BACKUP: "SKIPPED" } });
    const onCompleted = vi.fn();
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(() => jsonResponse({ ...ready, state: "READY" }));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" initialView={ready} onCompleted={onCompleted} />);
    for (let index = 0; index < moduleKeys.length; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));
    await user.type(screen.getByLabelText("二级密码"), "test-password");
    await user.type(screen.getByLabelText("确认二级密码"), "test-password");
    await user.type(screen.getByLabelText("安全问题"), "我的家乡");
    await user.type(screen.getByLabelText("安全问题答案"), "四川成都");
    await user.click(screen.getByRole("button", { name: "完成初始化" }));
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes("/complete"))).toBe(false);
    await user.click(screen.getByRole("checkbox", { name: /我确认/ }));
    await user.click(screen.getByRole("button", { name: "完成初始化" }));
    const completeRequest = fetchMock.mock.calls.find(([url]) => String(url).includes("/complete"));
    expect(JSON.parse(String(completeRequest?.[1]?.body))).toMatchObject({ securityAnswer: "四川成都", acceptUnavailable: true });
    await waitFor(() => expect(onCompleted).toHaveBeenCalledOnce());
  });

  it("never treats an expired binding response as current after a field edit", async () => {
    let resolve!: (response: Response) => void;
    vi.spyOn(window, "fetch").mockReturnValue(new Promise<Response>((done) => { resolve = done; }));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" initialView={view({ bindingVerified: false })} />);
    await user.click(screen.getByRole("button", { name: "绑定应用" }));
    await user.type(screen.getByLabelText("application.yml 路径"), ".new");
    resolve(await jsonResponse({ view: view(), detection }));
    await waitFor(() => expect(screen.getByRole("button", { name: "绑定应用" })).not.toBeDisabled());
    expect(screen.getByRole("heading", { name: "绑定应用" })).toBeInTheDocument();
  });

  it("uses settings select and secondary unlock headers for all actions", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(() => jsonResponse(view()));
    await api.initializationSelect("mysql-1", "csrf", true, "window-a", "unlock-a");
    expect(fetchMock.mock.calls[0][0]).toContain("api/settings/initialization/select");
    expect(fetchMock.mock.calls[0][1]?.headers).toMatchObject({ "X-CSRF-Token": "csrf", "X-Browser-Window-Id": "window-a", "X-Unlock-Token": "unlock-a" });
  });
});
