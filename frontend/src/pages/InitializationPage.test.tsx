import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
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
const labels = ["工作台内部目录", "数据库", "Redis", "应用日志", "中间件", "前端包", "后端WAR包", "接口包", "配置文件注入WAR包", "文件传输", "终端", "数据库备份"];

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

function savedConfigurationView() {
  const base = passedView();
  return { ...base, project: { ...base.project, interfaceEnabled: true },
    interfacePackage: { jarPath: "/app/integration/custom.jar", configPath: "/app/integration/application.yml",
      startCommand: "java -Xmx512m -jar /app/integration/custom.jar", port: 19095,
      healthUrl: "http://127.0.0.1:19095/health", startupTimeoutSeconds: 600 },
    backup: { host: "db-backup.internal", sshPort: 2240, username: "hrtoolkitbackup",
      installationDirectory: "/opt/dmdbms", dexpPath: "/opt/dmdbms/bin/dexp", dimpPath: "/opt/dmdbms/bin/dimp",
      remoteDirectory: "/srv/dm-backups", localDirectory: "/srv/app-backups" },
  };
}

describe("InitializationPage", () => {
  afterEach(() => vi.restoreAllMocks());

  it.each(["initialization", "settings"] as const)("restores saved interface and SSH settings on reopening %s without rebuilding defaults", async (mode) => {
    const saved = savedConfigurationView();
    vi.spyOn(api, "initializationDraft").mockResolvedValue(saved);
    vi.spyOn(api, "hostSnapshot").mockRejectedValue(new Error("unused fixture probe"));
    const verify = vi.spyOn(api, "initializationVerify").mockResolvedValue(saved);
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode={mode}
      {...(mode === "settings" ? { initialView: { ...saved, state: "READY" } } : {})} />);
    await screen.findByLabelText("文件上传目录");
    if (mode === "settings") await user.click(screen.getByRole("button", { name: /^8 接口包/ }));
    else for (let index = 0; index < 7; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByLabelText("启用接口包")).toBeChecked();
    for (const [label, value] of [["接口JAR路径", saved.interfacePackage.jarPath],
      ["接口配置文件application.yml路径", saved.interfacePackage.configPath], ["启动命令", saved.interfacePackage.startCommand],
      ["端口", String(saved.interfacePackage.port)], ["健康检查地址", saved.interfacePackage.healthUrl]])
      expect(screen.getByLabelText(label)).toHaveValue(label === "端口" ? Number(value) : value);
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(verify).toHaveBeenLastCalledWith("INTERFACE", { interfacePackage: { ...saved.interfacePackage, enabled: true } },
      "csrf", mode === "settings", "", "");
    if (mode === "settings") await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    else for (let index = 0; index < 4; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));
    for (const [label, value] of [["数据库服务器地址", saved.backup.host], ["数据库服务器SSH端口", String(saved.backup.sshPort)],
      ["数据库服务器系统用户名", saved.backup.username], ["数据库服务器DM安装目录", saved.backup.installationDirectory],
      ["数据库服务器备份暂存目录", saved.backup.remoteDirectory], ["工具箱服务器数据库备份保存目录", saved.backup.localDirectory]])
      expect(screen.getByLabelText(label)).toHaveValue(label === "数据库服务器SSH端口" ? Number(value) : value);
    expect(screen.getByLabelText("数据库服务器系统用户密码")).toHaveValue("");
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(verify).toHaveBeenLastCalledWith("BACKUP", { backup: { ...saved.backup, password: "" } },
      "csrf", mode === "settings", "", "");
  });

  it("keeps the project interface switch authoritative and retains legacy explicit backup tools", async () => {
    const base = savedConfigurationView();
    const saved = { ...base, project: { ...base.project, interfaceEnabled: false },
      backup: { ...base.backup, installationDirectory: undefined } };
    const verify = vi.spyOn(api, "initializationVerify").mockResolvedValue(saved);
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={saved} />);
    await user.click(screen.getByRole("button", { name: /^8 接口包/ }));
    expect(screen.getByLabelText("启用接口包")).not.toBeChecked();
    expect(screen.queryByLabelText("接口JAR路径")).not.toBeInTheDocument();
    await user.click(screen.getByLabelText("启用接口包"));
    expect(screen.getByLabelText("接口JAR路径")).toHaveValue(base.interfacePackage.jarPath);
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    expect(screen.getByLabelText("数据库服务器DM安装目录")).toHaveValue("");
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(verify).toHaveBeenCalledWith("BACKUP", { backup: { ...saved.backup, installationDirectory: "", password: "" } },
      "csrf", true, "", "");
  });

  it("never overwrites newer interface and backup edits with saved snapshots in verification or parent refresh responses", async () => {
    const saved = savedConfigurationView();
    let resolve!: (value: typeof saved) => void;
    vi.spyOn(api, "initializationVerify").mockReturnValueOnce(new Promise((done) => { resolve = done; }))
      .mockResolvedValue(saved);
    const user = userEvent.setup();
    const { rerender } = render(<InitializationPage csrfToken="csrf" mode="settings" initialView={saved} />);
    await user.click(screen.getByRole("button", { name: /^8 接口包/ }));
    fireEvent.change(screen.getByLabelText("接口JAR路径"), { target: { value: "/submitted.jar" } });
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    fireEvent.change(screen.getByLabelText("接口JAR路径"), { target: { value: "/newer.jar" } });
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    fireEvent.change(screen.getByLabelText("数据库服务器系统用户名"), { target: { value: "edited-user" } });
    fireEvent.change(screen.getByLabelText("数据库服务器系统用户密码"), { target: { value: "typed-only-secret" } });
    await act(async () => { resolve(saved); });
    expect(screen.getByLabelText("数据库服务器系统用户名")).toHaveValue("edited-user");
    expect(screen.getByLabelText("数据库服务器系统用户密码")).toHaveValue("typed-only-secret");
    expect(screen.getByRole("button", { name: /^8 接口包 未验证/ })).toBeEnabled();
    expect(screen.getByRole("button", { name: /^12 数据库备份环境 未验证/ })).toBeEnabled();
    rerender(<InitializationPage csrfToken="csrf" mode="settings" initialView={{ ...saved }} />);
    await user.click(screen.getByRole("button", { name: /^8 接口包/ }));
    expect(screen.getByLabelText("接口JAR路径")).toHaveValue("/newer.jar");
    await user.click(screen.getByRole("button", { name: /^2 数据库/ }));
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    expect(screen.getByLabelText("数据库服务器系统用户名")).toHaveValue("edited-user");
    expect(screen.getByLabelText("数据库服务器系统用户密码")).toHaveValue("typed-only-secret");
  });

  it("requires only application.yml path before binding and shows the bound summary", async () => {
    const bound = view();
    const fetchMock = vi.spyOn(window, "fetch").mockReturnValueOnce(jsonResponse({ view: bound, detection }));
    const user = userEvent.setup();

    render(<InitializationPage csrfToken="csrf-token" initialView={view({ bindingVerified: false })} />);

    expect(screen.getByRole("heading", { name: "绑定应用" })).toBeInTheDocument();
    expect(screen.queryByRole("checkbox", { name: /Redis/ })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "绑定应用" })).toBeDisabled();
    await user.type(screen.getByLabelText("系统配置文件application.yml路径"), "/app/hr/application.yml");
    await user.click(screen.getByRole("button", { name: "绑定应用" }));

    expect(await screen.findByRole("heading", { name: "工作台内部目录" })).toBeInTheDocument();
    expect(screen.getByText("/app/hr/application.yml")).toBeInTheDocument();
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
    await user.type(screen.getByLabelText("系统配置文件application.yml路径"), "/app/application.yml");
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
      .mockReturnValueOnce(jsonResponse(failed));
    const user = userEvent.setup();

    render(<InitializationPage csrfToken="csrf-token" initialView={view({ bindingVerified: false })} />);
    await user.type(screen.getByLabelText("系统配置文件application.yml路径"), "/app/application.yml");
    await user.click(screen.getByRole("button", { name: "绑定应用" }));
    await user.click(await screen.findByRole("button", { name: "开始验证" }));

    expect(await screen.findByRole("button", { name: "重新验证" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "跳过该模块，下一步" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "工作台内部目录" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "跳过该模块，下一步" }));
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(screen.getByRole("button", { name: /^1 工作台内部目录 验证失败/ })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "数据库" })).toBeInTheDocument();
  });

  it("enters settings mode on bound modules and completes without a security password", async () => {
    const complete = { ...view(), state: "READY" };
    const onCompleted = vi.fn();
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation((url) => String(url).includes("/complete") ? jsonResponse(complete) : jsonResponse({ hostname: "hr3", currentUser: "appuser" }));
    const user = userEvent.setup();

    render(<InitializationPage csrfToken="csrf-token" mode="settings" onCompleted={onCompleted} initialView={{ ...view(), modules: view().modules.map((module) => ({ ...module, status: "PASSED" as const, message: "已通过" })) }} />);
    expect(screen.getByRole("heading", { name: "工作台内部目录" })).toBeInTheDocument();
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
    const middleware = screen.getByRole("button", { name: "5 应用中间件 未验证" });
    expect(middleware).toBeEnabled();
    await user.click(middleware);
    expect(screen.getByLabelText("Tomcat安装目录")).toHaveValue("/app/tomcat");
  });

  it.each(["initialization", "settings"] as const)("only shows enabled interface fields and retains them across toggles in %s mode", async (mode) => {
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode={mode} initialView={passedView()} />);
    if (mode === "settings") await user.click(screen.getByRole("button", { name: /^8 接口包/ }));
    else for (let index = 0; index < 7; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));

    const fields = [
      ["接口JAR路径", "/app/interface.jar"],
      ["接口配置文件application.yml路径", "/app/interface.yml"],
      ["启动命令", "java -jar /app/interface.jar"],
      ["端口", "19100"],
      ["健康检查地址", "http://127.0.0.1:19100/health"],
    ];
    const toggle = screen.getByRole("checkbox", { name: "启用接口包" });
    expect(toggle).not.toBeChecked();
    for (const [label] of fields) expect(screen.queryByLabelText(label)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "跳过该模块" })).toBeEnabled();

    await user.click(toggle);
    for (const [label, value] of fields) fireEvent.change(screen.getByLabelText(label), { target: { value } });
    await user.click(toggle);
    expect(toggle).not.toBeChecked();
    for (const [label] of fields) expect(screen.queryByLabelText(label)).not.toBeInTheDocument();
    await user.click(toggle);
    for (const [label, value] of fields) expect(screen.getByLabelText(label)).toHaveValue(label === "端口" ? Number(value) : value);
  });

  it("shows interface fields immediately when the bound project enables the interface package", async () => {
    const draft = passedView();
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings"
      initialView={{ ...draft, project: { ...draft.project, interfaceEnabled: true } }} />);
    await user.click(screen.getByRole("button", { name: /^8 接口包/ }));
    expect(screen.getByRole("checkbox", { name: "启用接口包" })).toBeChecked();
    for (const label of ["接口JAR路径", "接口配置文件application.yml路径", "启动命令", "端口", "健康检查地址"])
      expect(screen.getByLabelText(label)).toBeInTheDocument();
  });

  it.each([
    ["initialization", "UNVERIFIED"], ["settings", "UNVERIFIED"], ["settings", "FAILED"],
  ] as const)("hides DM backup inputs and prevents verification for MySQL in %s mode (%s)", async (mode, status) => {
    const base = passedView();
    const draft = { ...base, project: { ...base.project, databaseType: "MYSQL" as const },
      applicationConfig: { ...base.applicationConfig, databaseType: "MYSQL", databaseUsername: "mysql-user" },
      modules: base.modules.map((module) => module.key === "BACKUP" ? { ...module, status } : module) };
    vi.spyOn(api, "hostSnapshot").mockRejectedValue(new Error("unused fixture probe"));
    const verify = vi.spyOn(api, "initializationVerify");
    const skip = vi.spyOn(api, "initializationSkip").mockResolvedValue({ ...draft,
      modules: draft.modules.map((module) => module.key === "BACKUP" ? { ...module, status: "SKIPPED" as const } : module) });
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode={mode} initialView={draft} windowId="window-a" unlockToken="unlock" />);
    if (mode === "settings") await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    else for (let index = 0; index < 11; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));

    for (const label of ["数据库服务器地址", "数据库服务器SSH端口", "数据库服务器系统用户名", "数据库服务器系统用户密码", "数据库服务器DM安装目录", "数据库服务器备份暂存目录", "工具箱服务器数据库备份保存目录"])
      expect(screen.queryByLabelText(label)).not.toBeInTheDocument();
    expect(screen.getByText("当前数据库类型不支持达梦备份")).toBeInTheDocument();
    const verifyButton = screen.getByRole("button", { name: status === "FAILED" ? "重新验证" : "开始验证" });
    expect(verifyButton).toBeDisabled();
    await user.click(verifyButton);
    expect(verify).not.toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: /^跳过该模块/ }));
    expect(skip).toHaveBeenCalledWith("BACKUP", "csrf", mode === "settings", "window-a", "unlock");
    expect(await screen.findByRole("heading", { name: "验证摘要" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: mode === "settings" ? "保存验证结果" : "完成初始化" })).toBeEnabled();
  });

  it.each(["initialization", "settings"] as const)("keeps the DM backup form and verification unchanged in %s mode", async (mode) => {
    const draft = passedView();
    vi.spyOn(api, "hostSnapshot").mockRejectedValue(new Error("unused fixture probe"));
    const verify = vi.spyOn(api, "initializationVerify").mockResolvedValue(draft);
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode={mode} initialView={draft} windowId="window-a" unlockToken="unlock" />);
    if (mode === "settings") await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    else for (let index = 0; index < 11; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));

    expect(screen.queryByText("当前数据库类型不支持达梦备份")).not.toBeInTheDocument();
    for (const label of ["数据库服务器地址", "数据库服务器SSH端口", "数据库服务器系统用户名", "数据库服务器系统用户密码", "数据库服务器DM安装目录", "数据库服务器备份暂存目录", "工具箱服务器数据库备份保存目录"])
      expect(screen.getByLabelText(label)).toBeInTheDocument();
    expect(screen.getByLabelText("数据库服务器系统用户密码")).toHaveAttribute("type", "password");
    fireEvent.change(screen.getByLabelText("数据库服务器DM安装目录"), { target: { value: "/opt/dm" } });
    const button = screen.getByRole("button", { name: "开始验证" });
    expect(button).toBeEnabled();
    await user.click(button);
    expect(verify).toHaveBeenCalledWith("BACKUP", expect.objectContaining({
      backup: expect.objectContaining({ installationDirectory: "/opt/dm", username: "dmdba" }),
    }), "csrf", mode === "settings", "window-a", "unlock");
  });

  it("defaults backup storage to the validated workspace and never uses the database login as the SSH login", async () => {
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={passedView()} />);
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    expect(screen.getByLabelText("工具箱服务器数据库备份保存目录")).toHaveValue("/actual/backups");
    expect(screen.getByLabelText("数据库服务器系统用户名")).toHaveValue("dmdba");
    expect(screen.getByLabelText("数据库服务器备份暂存目录")).toHaveValue("/tmp/hr-toolkit-backups");
  });

  it.each(["initialization", "settings"] as const)("retains a terminal failure and its reason in the summary when moving past it in %s mode", async (mode) => {
    const base = passedView(), reason = "PTY 无法执行：挂载点 noexec";
    const draft = { ...base, modules: base.modules.map((module) => module.key === "TERMINAL"
      ? { ...module, status: "FAILED" as const, message: reason, detail: reason } : module) };
    vi.spyOn(api, "hostSnapshot").mockRejectedValue(new Error("unused fixture probe"));
    const skip = vi.spyOn(api, "initializationSkip");
    const verify = vi.spyOn(api, "initializationVerify").mockResolvedValue(base);
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode={mode} initialView={draft} windowId="window-a" unlockToken="unlock" />);
    if (mode === "settings") await user.click(screen.getByRole("button", { name: /^11 命令行终端/ }));
    else for (let index = 0; index < 10; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));
    await user.click(screen.getByRole("button", { name: "跳过该模块，下一步" }));
    expect(skip).not.toHaveBeenCalled();
    expect(screen.getByRole("heading", { name: "数据库备份环境" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "下一步" }));
    const row = screen.getByText(reason).closest(".summary-status-row") as HTMLElement;
    expect(within(row).getByText("验证失败")).toHaveClass("status-failed");
    await user.click(within(row).getByRole("button", { name: "重试" }));
    expect(screen.getByRole("heading", { name: "命令行终端" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "重新验证" }));
    expect(verify).toHaveBeenCalledWith("TERMINAL", {}, "csrf", mode === "settings", "window-a", "unlock");
  });

  it("still calls skip for newly edited values in a previously failed module", async () => {
    const base = passedView();
    const draft = { ...base, modules: base.modules.map((module) => module.key === "MIDDLEWARE"
      ? { ...module, status: "FAILED" as const } : module) };
    const skip = vi.spyOn(api, "initializationSkip").mockResolvedValue(base);
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={draft} />);
    await user.click(screen.getByRole("button", { name: /^5 应用中间件/ }));
    fireEvent.change(screen.getByLabelText("Tomcat安装目录"), { target: { value: "/new/tomcat" } });
    await user.click(screen.getByRole("button", { name: "跳过该模块" }));
    expect(skip).toHaveBeenCalledWith("MIDDLEWARE", "csrf", true, "", "");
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
    expect(await screen.findByRole("button", { name: /^1 工作台内部目录 未验证$/ })).toBeEnabled();
    expect(screen.getByRole("button", { name: /^4 应用日志 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("button", { name: "保存验证结果" })).toBeDisabled();
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes("/complete"))).toBe(false);

    await user.click(screen.getByRole("button", { name: /^1 工作台内部目录/ }));
    expect(screen.getByLabelText("文件上传目录")).toHaveValue("/edited/uploads");
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^1 工作台内部目录 已通过$/ })).toBeEnabled();
    expect(screen.getByRole("button", { name: /^4 应用日志 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^4 应用日志/ }));
    expect(screen.getByLabelText("应用日志目录")).toHaveValue("/edited/logs");
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^4 应用日志 已通过$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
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
    expect(screen.getByRole("heading", { name: "工作台内部目录" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /^1 工作台内部目录 未验证$/ })).toBeEnabled();
    expect(screen.getByLabelText("文件上传目录")).toHaveValue("/newer/uploads");
    await user.click(screen.getByRole("button", { name: /^2 数据库/ }));
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^1 工作台内部目录 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("button", { name: "保存验证结果" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: /^1 工作台内部目录/ }));
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^1 工作台内部目录 已通过$/ })).toBeEnabled();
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
    expect(screen.getByRole("button", { name: /^1 工作台内部目录 已通过$/ })).toBeEnabled();
    expect(screen.getByRole("button", { name: /^4 应用日志 未验证$/ })).toBeEnabled();
    expect(screen.getByLabelText("应用日志目录")).toHaveValue("/newer/logs");
  });

  it("keeps dirty values and their gate when the parent refreshes the server view", async () => {
    const user = userEvent.setup();
    const { rerender } = render(<InitializationPage csrfToken="csrf" mode="settings" initialView={passedView()} />);
    fireEvent.change(screen.getByLabelText("文件上传目录"), { target: { value: "/edited/uploads" } });
    rerender(<InitializationPage csrfToken="csrf" mode="settings" initialView={passedView()} />);
    expect(screen.getByLabelText("文件上传目录")).toHaveValue("/edited/uploads");
    expect(screen.getByRole("button", { name: /^1 工作台内部目录 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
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
    expect(await screen.findByRole("button", { name: /^1 工作台内部目录 未验证$/ })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: /^1 工作台内部目录/ }));
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(await screen.findByRole("button", { name: /^1 工作台内部目录 验证失败$/ })).toBeEnabled();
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
    await user.type(screen.getByLabelText("系统配置文件application.yml路径"), "/app/application.yml");
    await user.click(screen.getByRole("button", { name: "绑定应用" }));
    expect(await screen.findByText("选择当前数据库")).toBeInTheDocument();
    await user.type(screen.getByLabelText("系统配置文件application.yml路径"), ".new");
    expect(screen.queryByText("选择当前数据库")).not.toBeInTheDocument();
  });

  it("includes middleware paths and invalidates verification after editing", async () => {
    const draft = view({ statuses: { WORKSPACE: "PASSED", DATABASE: "PASSED", REDIS: "PASSED", LOGS: "PASSED" } });
    const fetchMock = vi.spyOn(window, "fetch").mockResolvedValue(await jsonResponse(view({ statuses: { ...Object.fromEntries(moduleKeys.map((key) => [key, "PASSED"])) } })));
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" initialView={draft} />);
    for (let index = 0; index < 4; index += 1) await user.click(screen.getByRole("button", { name: "下一步" }));
    expect(screen.getByRole("heading", { name: "应用中间件" })).toBeInTheDocument();
    expect(screen.getByLabelText("Tomcat安装目录")).toHaveValue("/app/tomcat");
    expect(screen.getByLabelText("应用启动等待（秒）")).toHaveValue(900);
    await user.clear(screen.getByLabelText("应用启动等待（秒）"));
    await user.type(screen.getByLabelText("应用启动等待（秒）"), "1800");
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(JSON.parse(String(fetchMock.mock.calls[0][1]?.body))).toMatchObject({ middlewareType: "TOMCAT", paths: { tomcatHome: "/app/tomcat", tomcatStartupTimeoutSeconds: 1800 } });
    await user.type(screen.getByLabelText("Tomcat安装目录"), "2");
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
    await user.click(screen.getByRole("button", { name: /1 工作台内部目录/ }));
    expect(screen.getByRole("heading", { name: "工作台内部目录" })).toBeInTheDocument();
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
    await user.type(screen.getByLabelText("系统配置文件application.yml路径"), ".new");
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
