import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, expect, test, vi } from "vitest";
import { api } from "../api/client";
import { PackageUpgradePage } from "./PackageUpgradePage";
import packageStyles from "./package-upgrade.css?inline";

vi.mock("../api/client", async () => { const actual = await vi.importActual<typeof import("../api/client")>("../api/client");
  return { ...actual, api: { ...actual.api, packageUpgrade: vi.fn(), beginPackageUpload: vi.fn(), appendPackageUpload: vi.fn(), completePackageUpload: vi.fn(), acknowledgePackageUpload: vi.fn(),
    cancelPackageUpload: vi.fn(), downloadPackageLog: vi.fn(), deletePackageArtifact: vi.fn(), initializationDraft: vi.fn() } }; });

const view = { packages: { FRONTEND: { kind:"FRONTEND",label:"前端包升级",available:true,currentPath:"/webapp",currentVersion:"09271330",versionSource:"文件时间",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null },
  WAR: { kind:"WAR",label:"后端 WAR 升级",available:true,currentPath:"/tomcat/webapps/longshine.war",currentVersion:"09271320",versionSource:"文件时间",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null },
  INTERFACE: { kind:"INTERFACE",label:"接口 JAR 升级",available:false,currentPath:"",currentVersion:"-",versionSource:"未识别",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null },
  INJECT: { kind:"INJECT",label:"WAR 配置注入",available:true,currentPath:"/work/longshine.war",currentVersion:"-",versionSource:"未识别",uploadedName:null,uploadedVersion:null,uploadedAt:null,uploadedValid:false,error:null } }, activeJob:null,records:[],polledAt:"2026-09-27T13:30:00Z" } as const;

beforeEach(() => {
  vi.mocked(api.initializationDraft).mockResolvedValue({ project: { middlewareType: "TOMCAT" } } as never);
  vi.mocked(api.acknowledgePackageUpload).mockResolvedValue(view as never);
});

test("cancels a stranded upload discovered after refresh", async () => {
  const activeUpload = { id: "old-id", kind: "FRONTEND", name: "webapp.zip", state: "UPLOADING", message: "上传中", uploadedBytes: 10, totalBytes: 100 };
  vi.mocked(api.packageUpgrade).mockResolvedValueOnce({ ...view, activeUpload } as never).mockResolvedValue(view as never);
  vi.mocked(api.cancelPackageUpload).mockResolvedValue({ ...activeUpload, state: "CANCELED" } as never);
  const user = userEvent.setup();
  render(<PackageUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window"/>);
  await user.click(await screen.findByRole("button", { name: "取消旧上传" }));
  expect(api.cancelPackageUpload).toHaveBeenCalledWith("FRONTEND", "old-id", "csrf", "window", "unlock");
  await waitFor(() => expect(screen.queryByRole("button", { name: "取消旧上传" })).not.toBeInTheDocument());
  expect(screen.getByRole("button", { name: "选择程序包" })).toBeEnabled();
});

test("cancels on upload failure and restarts the next file from zero", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  vi.mocked(api.beginPackageUpload)
    .mockResolvedValueOnce({ id: "first", state: "UPLOADING" } as never)
    .mockResolvedValueOnce({ id: "second", state: "UPLOADING" } as never);
  vi.mocked(api.appendPackageUpload).mockRejectedValueOnce(new Error("网络断开")).mockResolvedValue({} as never);
  vi.mocked(api.cancelPackageUpload).mockResolvedValue({ state: "CANCELED" } as never);
  vi.mocked(api.completePackageUpload).mockResolvedValue(view as never);
  const user = userEvent.setup();
  const { container } = render(<PackageUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window"/>);
  await screen.findByRole("button", { name: "选择程序包" });
  const input = container.querySelector<HTMLInputElement>('input[type="file"]')!;
  const file = new File(["package content"], "webapp.zip", { type: "application/zip" });
  await user.upload(input, file);
  await waitFor(() => expect(api.cancelPackageUpload).toHaveBeenCalledWith("FRONTEND", "first", "csrf", "window", "unlock"));
  await screen.findByText(/重新上传/);
  await user.upload(input, file);
  await waitFor(() => expect(api.completePackageUpload).toHaveBeenCalled());
  const calls = vi.mocked(api.appendPackageUpload).mock.calls;
  expect(calls[calls.length - 1]?.slice(0, 3)).toEqual(["FRONTEND", "second", 0]);
});


test.each(["pagehide", "offline", "cancel"])("aborts the active request and cancels its upload on %s", async (event) => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  vi.mocked(api.beginPackageUpload).mockResolvedValue({ id: "leaving-upload", state: "UPLOADING" } as never);
  vi.mocked(api.appendPackageUpload).mockImplementation((_kind, _id, _offset, _chunk, _csrf, _window, _unlock, signal) =>
    new Promise((_resolve, reject) => signal?.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")), { once: true })));
  vi.mocked(api.cancelPackageUpload).mockResolvedValue({ state: "CANCELED" } as never);
  const user = userEvent.setup();
  const { container } = render(<PackageUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window"/>);
  await screen.findByRole("button", { name: "选择程序包" });
  await user.upload(container.querySelector<HTMLInputElement>('input[type="file"]')!,
    new File(["package"], "webapp.zip", { type: "application/zip" }));
  await waitFor(() => expect(screen.getByRole("button", { name: "取消上传" })).toBeEnabled());
  if (event === "cancel") await user.click(screen.getByRole("button", { name: "取消上传" }));
  else act(() => window.dispatchEvent(new Event(event)));
  await waitFor(() => expect(api.cancelPackageUpload).toHaveBeenCalledWith("FRONTEND", "leaving-upload", "csrf", "window", "unlock"));
  expect(await screen.findByRole("alert")).toHaveTextContent("重新上传");
  expect(screen.getByRole("button", { name: "选择程序包" })).toBeEnabled();
});

test("cleans up a known upload ID even if the initialization response is lost", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  vi.mocked(api.beginPackageUpload).mockRejectedValueOnce(new Error("响应丢失"));
  vi.mocked(api.cancelPackageUpload).mockResolvedValue({ state: "CANCELED" } as never);
  const user = userEvent.setup();
  const { container } = render(<PackageUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window"/>);
  await screen.findByRole("button", { name: "选择程序包" });
  await user.upload(container.querySelector<HTMLInputElement>('input[type="file"]')!,
    new File(["package"], "webapp.zip", { type: "application/zip" }));
  expect(await screen.findByRole("alert")).toHaveTextContent("重新上传");
  const beginCalls = vi.mocked(api.beginPackageUpload).mock.calls;
  const id = beginCalls[beginCalls.length - 1][6]?.uploadId;
  expect(id).toMatch(/^[0-9a-f-]{36}$/);
  expect(api.cancelPackageUpload).toHaveBeenCalledWith("FRONTEND", id, "csrf", "window", "unlock");
});
