import { fireEvent, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { InitializationPage } from "./InitializationPage";
import { api, type InitializationView, type InitializationModuleKey } from "../api/client";

const keys: InitializationModuleKey[] = ["WORKSPACE", "DATABASE", "REDIS", "LOGS", "MIDDLEWARE", "FRONTEND", "WAR", "INTERFACE", "INJECTION", "FILES", "TERMINAL", "BACKUP"];
function draft(): InitializationView {
  return { state: "DRAFT", bindingVerified: true,
    project: { applicationName: "客户HR", middlewareType: "TOMCAT", databaseType: "DM", redisEnabled: true, interfaceEnabled: false },
    applicationConfig: { path: "/srv/customer/config/application.yml", logDirectory: "/srv/detected/logs", databaseHost: "db.internal", databasePort: 5236, databaseName: "HR", databaseUsername: "HR", databaseType: "DM" },
    paths: { uploadDirectory: "/tool/work/uploads", backupDirectory: "/tool/work/backups", packageDirectory: "/tool/work/packages", injectionDirectory: "/tool/work/injection", tomcatHome: "/srv/tomcat", applicationLogDirectory: "/srv/custom/logs" },
    modules: keys.map(key => ({ key, label: key, status: "PASSED", message: "已验证", detail: null, verifiedAt: null, features: [] })),
  };
}

describe("confirmed initialization experience", () => {
  it("prioritizes Chinese validation guidance and folds distinct technical details", async () => {
    const value=draft(); value.modules![1]={...value.modules![1],status:"FAILED",message:"数据库认证失败，请检查数据库账号和密码",detail:"SQLState=28000: invalid user or password"};
    const user=userEvent.setup();render(<InitializationPage csrfToken="csrf" mode="settings" initialView={value}/>);
    await user.click(screen.getByRole("button",{name:/^2 数据库 验证失败/}));
    const alert=screen.getByRole("alert");expect(within(alert).getByText("数据库认证失败，请检查数据库账号和密码")).toBeInTheDocument();
    const details=alert.querySelector("details");expect(details).not.toHaveAttribute("open");expect(within(alert).getByText("技术详情")).toBeInTheDocument();
  });
  afterEach(() => vi.restoreAllMocks());

  it("uses the company brand and grouped sidebar instead of a top module grid", async () => {
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={draft()} />);
    expect(await screen.findByAltText("新人力")).toBeInTheDocument();
    const navigation = screen.getByRole("navigation", { name: "初始化模块" });
    expect(within(navigation).getByText("基础设置")).toBeInTheDocument();
    expect(within(navigation).getByText("应用部署")).toBeInTheDocument();
    expect(within(navigation).getByText("运维能力")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "工作台内部目录" })).toBeInTheDocument();
    expect(screen.queryByText(/验证结果会保留在当前模块/)).not.toBeInTheDocument();
  });

  it("changes the help with the focused backup field and can hide it", async () => {
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={draft()} />);
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    expect(screen.getByLabelText("数据库服务器SSH端口")).toHaveValue(22);
    expect(screen.getByLabelText("工具箱服务器数据库备份保存目录")).toHaveValue("/tool/work/backups");
    fireEvent.focus(screen.getByLabelText("数据库服务器DM安装目录"));
    const help = screen.getByRole("complementary", { name: "填写说明" });
    expect(help).toHaveTextContent("/home/dmdba/dmdbms/bin");
    expect(help).toHaveTextContent("不要只填/home/dmdba");
    expect(screen.getByLabelText("数据库服务器系统用户密码")).toHaveAttribute("type", "password");
    await user.click(screen.getByRole("button", { name: "收起填写说明" }));
    expect(screen.queryByRole("complementary", { name: "填写说明" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "展开填写说明" }));
    expect(screen.getByRole("complementary", { name: "填写说明" })).toBeInTheDocument();
  });

  it("keeps an explicitly saved log override rather than replacing it with detection", async () => {
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={draft()} />);
    await user.click(screen.getByRole("button", { name: /^4 应用日志/ }));
    expect(screen.getByLabelText("应用日志目录")).toHaveValue("/srv/custom/logs");
    expect(screen.getAllByText("可修改为应用实际使用的日志目录。", { exact: false }).length).toBeGreaterThan(0);
  });

  it("suggests a remote directory beside DM but never overwrites a manual choice", async () => {
    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={draft()} />);
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    fireEvent.change(screen.getByLabelText("数据库服务器DM安装目录"), { target: { value: "/home/dmdba/dmdbms" } });
    expect(screen.getByLabelText("数据库服务器备份暂存目录")).toHaveValue("/home/dmdba/hr-toolkit/backups");
    fireEvent.change(screen.getByLabelText("数据库服务器备份暂存目录"), { target: { value: "/custom/backups" } });
    fireEvent.change(screen.getByLabelText("数据库服务器DM安装目录"), { target: { value: "/opt/dmdbms" } });
    expect(screen.getByLabelText("数据库服务器备份暂存目录")).toHaveValue("/custom/backups");
  });

  it("stops suggesting a new directory once backup verification has saved the current one", async () => {
    const user = userEvent.setup();
    const value = draft();
    const verify = vi.spyOn(api, "initializationVerify").mockResolvedValue({ ...value, backup: { installationDirectory: "/home/dmdba/dmdbms", remoteDirectory: "/home/dmdba/hr-toolkit/backups" } });
    render(<InitializationPage csrfToken="csrf" mode="settings" initialView={value} />);
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境/ }));
    fireEvent.change(screen.getByLabelText("数据库服务器DM安装目录"), { target: { value: "/home/dmdba/dmdbms" } });
    await user.click(screen.getByRole("button", { name: "开始验证" }));
    expect(verify).toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText("数据库服务器DM安装目录"), { target: { value: "/opt/dmdbms" } });
    expect(screen.getByLabelText("数据库服务器备份暂存目录")).toHaveValue("/home/dmdba/hr-toolkit/backups");
  });

  it("shows the binding file label and a neutral example without prefilling a test-server path", async () => {
    const value = { ...draft(), bindingVerified: false, applicationConfig: {} };
    vi.spyOn(api, "initializationDraft").mockResolvedValue(value);
    render(<InitializationPage csrfToken="csrf" />);
    const field = await screen.findByLabelText("系统配置文件application.yml路径");
    expect(field).toHaveValue("");
    expect(field).toHaveAttribute("placeholder", "例：/app/tomcat/config/application.yml");
    expect(screen.getByRole("button", { name: "绑定应用" })).toBeDisabled();
    expect(screen.getByRole("complementary", { name: "填写说明" })).toHaveTextContent("末尾要包含文件名");
  });

  it("allows summary review only after each module is resolved and gives Chinese-answer requirements", async () => {
    const user = userEvent.setup();
    const value = draft(); value.modules![11].status = "UNVERIFIED";
    const { rerender } = render(<InitializationPage csrfToken="csrf" initialView={value} />);
    expect(screen.getByRole("button", { name: "验证摘要" })).toBeDisabled();
    rerender(<InitializationPage csrfToken="csrf" initialView={draft()} />);
    await user.click(screen.getByRole("button", { name: "验证摘要" }));
    expect(screen.getByText("至少2个字符，支持中文。", { exact: true })).toBeInTheDocument();
    expect(screen.getByText(/安全问题用于重置登录密码和二级密码/)).toBeInTheDocument();
  });

  it("lets a returning user reopen previously failed modules without repeating earlier steps", async () => {
    const user = userEvent.setup(), value = draft();
    value.modules![11].status = "FAILED";
    render(<InitializationPage csrfToken="csrf" initialView={value} />);
    await user.click(screen.getByRole("button", { name: /^12 数据库备份环境 验证失败/ }));
    expect(screen.getByRole("heading", { name: "数据库备份环境" })).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("数据库服务器DM安装目录"), { target: { value: "/new/dmdbms" } });
    await user.click(screen.getByRole("button", { name: /^2 数据库/ }));
    const backup = screen.getByRole("button", { name: /^12 数据库备份环境 未验证/ });
    expect(backup).toBeEnabled();
    await user.click(backup);
    expect(screen.getByLabelText("数据库服务器DM安装目录")).toHaveValue("/new/dmdbms");
  });
});
