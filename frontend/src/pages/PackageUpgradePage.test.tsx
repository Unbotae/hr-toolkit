import { act, render, screen, waitFor, within } from "@testing-library/react";
import { BrowserRouter } from "react-router-dom";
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

function renderPage() {
  return render(<BrowserRouter><PackageUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window"/></BrowserRouter>);
}

beforeEach(() => {
  window.history.replaceState(null, "", "/packages");
  vi.mocked(api.initializationDraft).mockResolvedValue({ project: { middlewareType: "TOMCAT" } } as never);
  vi.mocked(api.acknowledgePackageUpload).mockResolvedValue(view as never);
});

test("shows the original version name and only offers the saved files for download", async () => {
  const current = {id:"current", kind:"FRONTEND", operation:"UPGRADE", status:"SUCCEEDED", version:"202612071130",
    packageName:"webapp.zip", sha256:"internal-content-hash", startedAt:"2026-12-07T11:00:00", finishedAt:"2026-12-07T11:30:00",
    downloadable:true, applicationName:"人力系统", targetPath:"/webapp", message:"升级成功"};
  vi.mocked(api.packageUpgrade).mockResolvedValue({...view, records:[current, {...current,id:"removed",downloadable:false}]} as never);
  render(<BrowserRouter><PackageUpgradePage csrfToken="csrf" unlocked windowId="w" unlockToken="t" nodeHost="10.0.0.12"/></BrowserRouter>);
  const button = await screen.findByRole("button", {name:"下载程序包"});
  const article = button.closest("article")!;
  expect([...article.querySelectorAll("button")].map(action => action.textContent)).toEqual(["详情","下载日志","下载程序包"]);
  expect(within(article).getByText("升级系统：人力系统")).toBeInTheDocument();
  expect(within(article).getByText("节点连接地址：10.0.0.12")).toBeInTheDocument();
  expect(screen.getByText("2026/12/07")).toBeInTheDocument();
  expect(screen.queryByText("internal-content-hash")).not.toBeInTheDocument();
});

test("cancels a stranded upload discovered after refresh", async () => {
  const activeUpload = { id: "old-id", kind: "FRONTEND", name: "webapp.zip", state: "UPLOADING", message: "上传中", uploadedBytes: 10, totalBytes: 100 };
  vi.mocked(api.packageUpgrade).mockResolvedValueOnce({ ...view, activeUpload } as never).mockResolvedValue(view as never);
  vi.mocked(api.cancelPackageUpload).mockResolvedValue({ ...activeUpload, state: "CANCELED" } as never);
  const user = userEvent.setup();
  renderPage();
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
  const { container } = renderPage();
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
  const { container } = renderPage();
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
  const { container } = renderPage();
  await screen.findByRole("button", { name: "选择程序包" });
  await user.upload(container.querySelector<HTMLInputElement>('input[type="file"]')!,
    new File(["package"], "webapp.zip", { type: "application/zip" }));
  expect(await screen.findByRole("alert")).toHaveTextContent("重新上传");
  const beginCalls = vi.mocked(api.beginPackageUpload).mock.calls;
  const id = beginCalls[beginCalls.length - 1][6]?.uploadId;
  expect(id).toMatch(/^[0-9a-f-]{36}$/);
  expect(api.cancelPackageUpload).toHaveBeenCalledWith("FRONTEND", id, "csrf", "window", "unlock");
});

test("restores the node's tab after a refresh, a new menu visit, and delayed middleware discovery", async () => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  const entry = "/site/nodes/node-a/packages";
  window.history.replaceState(null, "", entry + "?from=tools");
  const mounted = renderPage();
  const user = userEvent.setup();
  await user.click(await screen.findByRole("tab", {name: /后端 WAR 升级/}));
  const link = new URL(window.location.href);
  expect(link.searchParams.get("kind")).toBe("WAR");
  expect(link.searchParams.get("from")).toBe("tools");
  expect(link.pathname).toBe(entry);
  mounted.unmount();
  let finish!: (draft: never) => void;
  vi.mocked(api.initializationDraft).mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  const refreshed = renderPage();
  await act(async () => finish({project: {middlewareType: "TOMCAT"}} as never));
  expect(await screen.findByRole("tab", {name: /后端 WAR 升级/, selected: true})).toBeInTheDocument();
  refreshed.unmount();
  window.history.replaceState(null, "", entry);
  const returned = renderPage();
  expect(await screen.findByRole("tab", {name: /后端 WAR 升级/, selected: true})).toBeInTheDocument();
  returned.unmount();
  window.history.replaceState(null, "", "/site/nodes/node-b/packages");
  renderPage();
  await screen.findByRole("tab", {name: /后端 WAR 升级/});
  expect(screen.getByRole("tab", {name: /前端包升级/, selected: true})).toBeInTheDocument();
});

test.each(["invalid", "INJECT"])("opens the frontend panel for unavailable or invalid kind %s", async (kind) => {
  vi.mocked(api.packageUpgrade).mockResolvedValue(view as never);
  window.history.replaceState(null, "", "/packages?kind=" + kind);
  renderPage();
  await screen.findByRole("tab", {name: /后端 WAR 升级/});
  expect(screen.getByRole("tab", {name: /前端包升级/, selected: true})).toBeInTheDocument();
});