import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, expect, test, vi } from "vitest";
import { api } from "../api/client";
import { PackageUpgradePage } from "./PackageUpgradePage";
import packageStyles from "./package-upgrade.css?inline";

vi.mock("../api/client", async () => { const actual = await vi.importActual<typeof import("../api/client")>("../api/client");
  return { ...actual, api: { ...actual.api, packageUpgrade: vi.fn(), downloadPackageLog: vi.fn(), initializationDraft: vi.fn() } }; });

const view = { packages: { FRONTEND: { kind:"FRONTEND",label:"前端包升级",available:true,currentPath:"/webapp",currentVersion:"09271330",versionSource:"文件时间",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null },
  WAR: { kind:"WAR",label:"后端 WAR 升级",available:true,currentPath:"/tomcat/webapps/longshine.war",currentVersion:"09271320",versionSource:"文件时间",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null },
  INTERFACE: { kind:"INTERFACE",label:"接口 JAR 升级",available:false,currentPath:"",currentVersion:"-",versionSource:"未识别",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null },
  INJECT: { kind:"INJECT",label:"WAR 配置注入",available:true,currentPath:"/work/longshine.war",currentVersion:"-",versionSource:"未识别",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null } }, activeJob:null,records:[],polledAt:"2026-09-27T13:30:00Z" } as const;

beforeEach(() => { vi.mocked(api.initializationDraft).mockResolvedValue({ project: { middlewareType: "TOMCAT" } } as never); });

test("renders compact bordered tabs with readable versions and explicit selection", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  render(<><style>{packageStyles}</style><PackageUpgradePage csrfToken="csrf" /></>);
  await screen.findByRole("tab", { name: /后端 WAR 升级/ });
  const tablist = screen.getByRole("tablist", { name: "程序包类型" });
  const tabs = within(tablist).getAllByRole("tab");
  expect(tabs).toHaveLength(3);
  const current = within(tablist).getByRole("tab", { name: /前端包升级/, selected: true });
  expect(current).toHaveTextContent("当前 09月27日 13:30");
  expect(current).toHaveAttribute("title", expect.stringContaining("来源：文件时间"));
  expect(screen.getByRole("tabpanel")).toHaveAttribute("aria-labelledby", current.id);
  for (const tab of tabs) {
    const style = getComputedStyle(tab);
    expect(style.borderTopWidth).toBe("1px");
    expect(style.borderTopStyle).toBe("solid");
    expect(style.borderRadius).toBe("4px");
    expect(style.flexGrow).toBe("0");
    expect(style.height).toBe("56px");
  }
});

test("moves tab selection and focus with arrow keys, Home and End", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  const user = userEvent.setup();
  render(<PackageUpgradePage csrfToken="csrf" />);
  const war = await screen.findByRole("tab", { name: /后端 WAR 升级/ });
  const frontend = screen.getByRole("tab", { name: /前端包升级/ });
  const apiTab = screen.getByRole("tab", { name: /接口 JAR 升级/ });
  await user.click(frontend);
  await user.keyboard("{ArrowRight}");
  expect(war).toHaveFocus();
  expect(war).toHaveAttribute("aria-selected", "true");
  expect(frontend).toHaveAttribute("tabindex", "-1");
  await user.keyboard("{End}");
  expect(apiTab).toHaveFocus();
  expect(screen.getByText("当前不可用")).toBeInTheDocument();
  await user.keyboard("{ArrowRight}");
  expect(frontend).toHaveFocus();
  await user.keyboard("{ArrowLeft}");
  expect(apiTab).toHaveFocus();
  await user.keyboard("{Home}");
  expect(frontend).toHaveFocus();
  expect(frontend).toHaveAttribute("tabindex", "0");
});

test("switches package workspaces and keeps unavailable packages visible", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  render(<PackageUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window"/>);
  expect((await screen.findAllByText("09月27日 13:30")).length).toBeGreaterThan(0);
  await userEvent.click(screen.getByText("接口 JAR 升级"));
  await waitFor(() => expect(screen.getByText("当前不可用")).toBeInTheDocument());
  expect(screen.getByRole("button", { name: "选择程序包" })).toBeDisabled();
});

test("exposes supplied version time and source without inventing missing timestamp fields", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  render(<PackageUpgradePage csrfToken="csrf" />);
  await screen.findByText("版本详情");
  await userEvent.click(screen.getByText("版本详情"));
  expect(screen.getByText("09月27日 13:30（接口未提供年份与秒） · 来源：文件时间")).toBeVisible();
  expect(screen.getByText("/webapp", { selector: "dd" })).toBeInTheDocument();
});

test.each(["TOMCAT", "TONGWEB", "BES", "OTHER"] as const)("shows only the middleware-safe WAR tab for %s", async (middlewareType) => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  vi.mocked(api.initializationDraft).mockResolvedValue({ project: { middlewareType } } as never);
  render(<PackageUpgradePage csrfToken="csrf" />);
  const visible = middlewareType === "TOMCAT" ? "后端 WAR 升级" : "WAR 配置注入";
  const hidden = middlewareType === "TOMCAT" ? "WAR 配置注入" : "后端 WAR 升级";
  expect(await screen.findByRole("tab", { name: new RegExp(visible) })).toBeInTheDocument();
  await waitFor(() => expect(screen.queryByRole("tab", { name: new RegExp(hidden) })).not.toBeInTheDocument());
  expect(screen.getByRole("tab", { name: /前端包升级/ })).toBeInTheDocument();
  expect(screen.getByRole("tab", { name: /接口 JAR 升级/ })).toBeInTheDocument();
});

test("does not briefly expose a middleware-specific action before its type is known", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  let resolve!: (value: Awaited<ReturnType<typeof api.initializationDraft>>) => void;
  vi.mocked(api.initializationDraft).mockImplementation(() => new Promise((done) => { resolve = done; }));
  render(<PackageUpgradePage csrfToken="csrf" />);
  await screen.findByRole("button", { name: "选择程序包" });
  expect(screen.queryByRole("tab", { name: /后端 WAR 升级|WAR 配置注入/ })).not.toBeInTheDocument();
  await act(async () => resolve({ project: { middlewareType: "TOMCAT" } } as never));
  expect(await screen.findByRole("tab", { name: /后端 WAR 升级/ })).toBeInTheDocument();
  expect(screen.queryByRole("tab", { name: /WAR 配置注入/ })).not.toBeInTheDocument();
});

test("keeps failed discovery distinct from non-Tomcat and retries it on refresh", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  vi.mocked(api.initializationDraft).mockRejectedValueOnce(new Error("配置读取失败"))
    .mockResolvedValueOnce({ project: { middlewareType: "TOMCAT" } } as never);
  const user = userEvent.setup();
  render(<PackageUpgradePage csrfToken="csrf" />);
  expect(await screen.findByRole("alert")).toHaveTextContent("中间件识别失败：配置读取失败");
  expect(screen.queryByRole("tab", { name: /后端 WAR 升级|WAR 配置注入/ })).not.toBeInTheDocument();
  expect(screen.getByRole("button", { name: "选择程序包" })).toBeEnabled();
  await user.click(screen.getByRole("button", { name: "刷新程序包状态" }));
  expect(await screen.findByRole("tab", { name: /后端 WAR 升级/ })).toBeInTheDocument();
  expect(screen.queryByRole("tab", { name: /WAR 配置注入/ })).not.toBeInTheDocument();
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
});

test.each([null, undefined, "UNRECOGNIZED"])("does not treat unknown middleware %s as OTHER", async (middlewareType) => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  vi.mocked(api.initializationDraft).mockResolvedValueOnce({ project: { middlewareType } } as never)
    .mockResolvedValueOnce({ project: { middlewareType: "BES" } } as never);
  const user = userEvent.setup();
  render(<PackageUpgradePage csrfToken="csrf" />);
  expect(await screen.findByText("中间件类型未识别")).toHaveAttribute("role", "status");
  expect(screen.queryByRole("tab", { name: /后端 WAR 升级|WAR 配置注入/ })).not.toBeInTheDocument();
  expect(screen.getByRole("tab", { name: /前端包升级/ })).toBeInTheDocument();
  expect(screen.getByRole("tab", { name: /接口 JAR 升级/ })).toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "刷新程序包状态" }));
  expect(await screen.findByRole("tab", { name: /WAR 配置注入/ })).toBeInTheDocument();
  expect(screen.queryByRole("tab", { name: /后端 WAR 升级/ })).not.toBeInTheDocument();
  expect(screen.queryByText("中间件类型未识别")).not.toBeInTheDocument();
});

test("removes an existing injection workspace when refreshed discovery fails", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  vi.mocked(api.initializationDraft).mockResolvedValueOnce({ project: { middlewareType: "TONGWEB" } } as never)
    .mockRejectedValueOnce(new Error("连接中断"));
  const user = userEvent.setup();
  render(<PackageUpgradePage csrfToken="csrf" />);
  await user.click(await screen.findByRole("tab", { name: /WAR 配置注入/ }));
  expect(screen.getByRole("button", { name: "注入配置文件" })).toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "刷新程序包状态" }));
  expect(await screen.findByRole("alert")).toHaveTextContent("中间件识别失败：连接中断");
  expect(screen.queryByRole("tab", { name: /WAR 配置注入/ })).not.toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "注入配置文件" })).not.toBeInTheDocument();
  expect(screen.getByRole("heading", { name: "前端包升级" })).toBeInTheDocument();
});

test("ignores stale middleware discovery after refresh has identified Tomcat", async () => {
  let finishOld!: (value: Awaited<ReturnType<typeof api.initializationDraft>>) => void;
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  vi.mocked(api.initializationDraft).mockReset().mockImplementationOnce(() => new Promise((resolve) => { finishOld = resolve; }))
    .mockResolvedValueOnce({ project: { middlewareType: "TOMCAT" } } as never);
  const user = userEvent.setup();
  render(<PackageUpgradePage csrfToken="csrf" />);
  await screen.findByRole("button", { name: "选择程序包" });
  await user.click(screen.getByRole("button", { name: "刷新程序包状态" }));
  expect(await screen.findByRole("tab", { name: /后端 WAR 升级/ })).toBeInTheDocument();
  await act(async () => finishOld({ project: { middlewareType: "TONGWEB" } } as never));
  expect(screen.getByRole("tab", { name: /后端 WAR 升级/ })).toBeInTheDocument();
  expect(screen.queryByRole("tab", { name: /WAR 配置注入/ })).not.toBeInTheDocument();
});

test("opens an upgrade record detail drawer and reads its operation log", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue({ ...view, records: [{
    id: "record-1", kind: "FRONTEND", operation: "UPGRADE", status: "SUCCEEDED", version: "09271330",
    packagePath: "/work/package-upgrade/versions/frontend/frontend_20260927133000.zip.bak",
    logPath: "/work/package-upgrade/jobs/record-1.log", sizeBytes: 2048,
    startedAt: "2026-09-27T13:30:00Z", finishedAt: "2026-09-27T13:31:20Z", message: "前端包升级完成",
  }] } as never);
  vi.mocked(api.downloadPackageLog).mockResolvedValue({ text: async () => "上传校验通过\n部署完成" } as Blob);
  render(<PackageUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window"/>);

  await userEvent.click(await screen.findByRole("button", { name: "查看 09月27日 13:30 详情" }));

  expect(await screen.findByRole("dialog", { name: "升级记录详情" })).toBeInTheDocument();
  expect(screen.getAllByText("前端包升级完成")).toHaveLength(2);
  expect(screen.getByText("/work/package-upgrade/jobs/record-1.log")).toBeInTheDocument();
  expect(await screen.findByText(/上传校验通过/)).toBeInTheDocument();
});

test("shows operation-log download failures inside the active detail drawer", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue({ ...view, records: [{
    id: "record-1", kind: "FRONTEND", operation: "UPGRADE", status: "SUCCEEDED", version: "09271330",
    packagePath: "/work/frontend.zip.bak", logPath: "/work/record-1.log", sizeBytes: 2048,
    startedAt: "2026-09-27T13:30:00Z", finishedAt: "2026-09-27T13:31:20Z", message: "前端包升级完成",
  }] } as never);
  vi.mocked(api.downloadPackageLog)
    .mockResolvedValueOnce({ text: async () => "部署完成" } as Blob)
    .mockRejectedValueOnce(new Error("操作日志不存在"));
  render(<PackageUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window"/>);

  await userEvent.click(await screen.findByRole("button", { name: "查看 09月27日 13:30 详情" }));
  const dialog = await screen.findByRole("dialog", { name: "升级记录详情" });
  await userEvent.click(within(dialog).getByRole("button", { name: "下载" }));

  expect(await within(dialog).findByRole("alert")).toHaveTextContent("操作日志不存在");
});
