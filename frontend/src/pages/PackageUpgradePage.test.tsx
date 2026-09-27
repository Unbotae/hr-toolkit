import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { api } from "../api/client";
import { PackageUpgradePage } from "./PackageUpgradePage";

vi.mock("../api/client", async () => { const actual = await vi.importActual<typeof import("../api/client")>("../api/client");
  return { ...actual, api: { ...actual.api, packageUpgrade: vi.fn(), downloadPackageLog: vi.fn() } }; });

const view = { packages: { FRONTEND: { kind:"FRONTEND",label:"前端包升级",available:true,currentPath:"/webapp",currentVersion:"09271330",versionSource:"文件时间",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null },
  WAR: { kind:"WAR",label:"后端 WAR 升级",available:true,currentPath:"/tomcat/webapps/longshine.war",currentVersion:"09271320",versionSource:"文件时间",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null },
  INTERFACE: { kind:"INTERFACE",label:"接口 JAR 升级",available:false,currentPath:"",currentVersion:"-",versionSource:"未识别",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null },
  INJECT: { kind:"INJECT",label:"WAR 配置注入",available:true,currentPath:"/work/longshine.war",currentVersion:"-",versionSource:"未识别",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null } }, activeJob:null,records:[],polledAt:"2026-09-27T13:30:00Z" } as const;

test("switches package workspaces and keeps unavailable packages visible", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  render(<PackageUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window"/>);
  expect(await screen.findByText("09271330")).toBeInTheDocument();
  await userEvent.click(screen.getByText("接口 JAR 升级"));
  await waitFor(() => expect(screen.getByText("当前不可用")).toBeInTheDocument());
  expect(screen.getByRole("button", { name: "选择程序包" })).toBeDisabled();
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

  await userEvent.click(await screen.findByRole("button", { name: "查看 09271330 详情" }));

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

  await userEvent.click(await screen.findByRole("button", { name: "查看 09271330 详情" }));
  const dialog = await screen.findByRole("dialog", { name: "升级记录详情" });
  await userEvent.click(within(dialog).getByRole("button", { name: "下载" }));

  expect(await within(dialog).findByRole("alert")).toHaveTextContent("操作日志不存在");
});
