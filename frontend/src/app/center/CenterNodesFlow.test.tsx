import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { createCenterApi } from "../../api/center";
import { CenterApp } from "./CenterApp";
import type { BootstrapState } from "../../api/client";
import type { Account } from "../../pages/admin/contracts";
import { StrictMode } from "react";

const admin: Account = { id: "admin", username: "Administrator", displayName: "管理员", role: "ADMINISTRATOR", state: "ACTIVE", nodeIds: [], features: [], loginResetRequired: false, secondaryResetRequired: false };
const node = (id: string, name = id, lifecycle = "PAIRED", online = true) => ({ id, name, lifecycle, online, lastSeenAt: "2026-11-02T01:00:00Z", configurationStatus: "UNVERIFIED" });
const sample = (id: string) => ({ nodeId: id, collectedAt: "2026-11-02T01:00:00Z", system: { hostname: `host-${id}`, ipAddresses: [] }, hardware: { disks: [], cpuCores: 2 }, javaRuntime: { version: "1.8" } });
const response = (body: unknown, status = 200) => Promise.resolve(new Response(status === 204 ? null : JSON.stringify(body), { status }));
function mount(account = admin, path = "/admin/nodes", strict = false) {
  const state: BootstrapState = { runtimeRole: "CENTER", runtimeEdition: "MAINTENANCE", initializationState: "READY", authenticated: true, csrfToken: "csrf", role: account.role, username: account.username, account };
  const app = <MemoryRouter initialEntries={[path]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><CenterApp bootstrap={state} onRefresh={vi.fn()} onLoggedOut={vi.fn()} /></MemoryRouter>;
  return render(strict ? <StrictMode>{app}</StrictMode> : app);
}
const operator = (features: Account["features"] = ["host.read"]) => ({ ...admin, id: "alice", role: "OPERATOR" as const, nodeIds: ["obsolete-bootstrap"], features });

describe("real center server flow", () => {
  afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals(); });

  it("keeps revoked inventory history but excludes it from grants and sends only management input fields", async () => {
    const fetch = vi.spyOn(window, "fetch").mockImplementation((input) => response(String(input).endsWith("api/admin/nodes") ? [node("old", "旧节点", "REVOKED"), node("pending", "待配对", "PENDING")] : { nodeId: "pending", code: "ephemeral-secret", expiresAt: "2099-01-01T00:00:00Z", fingerprint: "sha256" }));
    const api = createCenterApi("csrf");
    expect(await api.accounts.listNodes()).toEqual([node("pending", "待配对", "PENDING")]);
    expect(await api.nodes.list()).toHaveLength(2);
    await api.nodes.invite("应用服务器");
    await api.nodes.enrollment("n /", "https://10.0.0.8:9443", "ephemeral-secret");
    await api.nodes.revoke("n /");
    const posts = fetch.mock.calls.filter(([, init]) => init?.method === "POST");
    expect(posts.map(([, init]) => JSON.parse(String(init?.body)))).toEqual([{ name: "应用服务器" }, { centerUrl: "https://10.0.0.8:9443", code: "ephemeral-secret" }, {}]);
    expect(posts.map(([url]) => new URL(String(url)).pathname)).toEqual(["/api/admin/nodes/invitations", "/api/admin/nodes/n%20%2F/enrollment", "/api/admin/nodes/n%20%2F/revoke"]);
    expect(posts.every(([, init]) => init?.credentials === "same-origin" && (init.headers as Record<string, string>)["X-CSRF-Token"] === "csrf")).toBe(true);
    expect(fetch.mock.calls.every(([url]) => !String(url).includes("ephemeral-secret"))).toBe(true);
  });

  it("creates and downloads enrollment, preserves invitation on page navigation and confirms revoke with actual refetch", async () => {
    let revoked = false;
    const enrollment = { centerUrl: "https://10.0.0.8:9443", centerFingerprint: "sha256", nodeId: "n", pairingCode: "ephemeral-secret" };
    const fetch = vi.spyOn(window, "fetch").mockImplementation((input) => {
      const path = new URL(String(input)).pathname;
      if (path.endsWith("/invitations")) return response({ nodeId: "n", code: "ephemeral-secret", expiresAt: "2099-01-01T00:00:00Z", fingerprint: "sha256" }, 201);
      if (path.endsWith("/enrollment")) return response(enrollment);
      if (path.endsWith("/revoke")) { revoked = true; return response(null, 204); }
      return response(path.endsWith("/accounts") ? [] : [node("n", "应用服务器", revoked ? "REVOKED" : "PENDING", false)]);
    });
    const createUrl = vi.fn((_blob: Blob) => "blob:fixture"), revokeUrl = vi.fn();
    Object.defineProperty(URL, "createObjectURL", { configurable: true, value: createUrl });
    Object.defineProperty(URL, "revokeObjectURL", { configurable: true, value: revokeUrl });
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => undefined);
    const storage = vi.spyOn(Storage.prototype, "setItem");
    const user = userEvent.setup(); mount();
    await user.type(await screen.findByLabelText("服务器名称"), "应用服务器");
    await user.type(screen.getByLabelText("中控内网HTTPS连接地址"), "https://10.0.0.8:9443");
    await user.click(screen.getByRole("button", { name: "创建配对邀请" }));
    expect(await screen.findByText("sha256")).toBeInTheDocument();
    await user.click(screen.getByRole("link", { name: "账号" }));
    await user.click(screen.getByRole("link", { name: "服务器" }));
    expect(await screen.findByLabelText("服务器名称")).toHaveValue("应用服务器");
    await user.click(screen.getByRole("button", { name: "下载节点连接配置" }));
    await waitFor(() => expect(createUrl).toHaveBeenCalledTimes(1));
    expect(createUrl.mock.calls[0][0]).toBeInstanceOf(Blob);
    const text = await new Promise<string>(resolve => { const reader = new FileReader(); reader.onload = () => resolve(String(reader.result)); reader.readAsText(createUrl.mock.calls[0][0]); });
    expect(JSON.parse(text)).toEqual({ ...enrollment, edition: "maintenance" });
    await waitFor(() => expect(revokeUrl).toHaveBeenCalledWith("blob:fixture"));
    expect(storage).not.toHaveBeenCalled();
    expect(fetch.mock.calls.every(([url]) => !String(url).includes("ephemeral-secret"))).toBe(true);
    await user.click(screen.getByRole("button", { name: "撤销应用服务器" }));
    const confirm = screen.getByRole("dialog", { name: "撤销服务器" });
    expect(confirm).toHaveTextContent("应用服务器");
    await user.click(within(confirm).getByRole("button", { name: "取消" }));
    expect(revoked).toBe(false);
    await user.click(screen.getByRole("button", { name: "撤销应用服务器" }));
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "确认撤销" }));
    expect(await screen.findByText("已撤销")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "下载节点连接配置" })).toBeDisabled();
  });

  it("requires a machine HTTPS root and does not create for credentials, paths, queries or fragments", async () => {
    const fetch = vi.spyOn(window, "fetch").mockImplementation(() => response([]));
    const user = userEvent.setup(); mount();
    await user.type(await screen.findByLabelText("服务器名称"), "服务器");
    for (const address of ["http://10.0.0.8", "https://user:pass@10.0.0.8", "https://10.0.0.8/app", "https://10.0.0.8?key=value", "https://10.0.0.8/#x"]) {
      await user.clear(screen.getByLabelText("中控内网HTTPS连接地址"));
      await user.type(screen.getByLabelText("中控内网HTTPS连接地址"), address);
      await user.click(screen.getByRole("button", { name: "创建配对邀请" }));
      expect(await screen.findByRole("alert")).toHaveTextContent("HTTPS");
    }
    expect(fetch.mock.calls.every(([, init]) => !init?.method)).toBe(true);
  });

  it("shows actual assigned names, reads the selected node only and discards late A after switching to B", async () => {
    let finishA!: (value: Response) => void;
    const fetch = vi.spyOn(window, "fetch").mockImplementation(input => {
      const path = new URL(String(input)).pathname;
      if (path === "/api/nodes") return response([node("A", "应用甲"), node("B", "应用乙")]);
      if (path === "/api/nodes/A/host-environment") return new Promise(resolve => { finishA = resolve; });
      return response(sample("B"));
    });
    const user = userEvent.setup(); mount(operator(), "/workspace");
    await user.click(await screen.findByRole("link", { name: "服务器状态" }));
    await waitFor(() => expect(fetch.mock.calls.some(([url]) => String(url).endsWith("/A/host-environment"))).toBe(true));
    await user.selectOptions(screen.getByRole("combobox", { name: "服务器" }), "B");
    expect(await screen.findByText("host-B")).toBeInTheDocument();
    await act(async () => finishA(new Response(JSON.stringify(sample("A")), { status: 200 })));
    expect(screen.queryByText("host-A")).not.toBeInTheDocument();
    expect(screen.queryByText("启动参数")).not.toBeInTheDocument();
    expect(screen.queryByRole("tab")).not.toBeInTheDocument();
    expect(fetch.mock.calls.every(([url]) => !String(url).includes("api/host/environment"))).toBe(true);
    await user.click(screen.getByRole("link", { name: "Linux 语句速查" }));
    await user.click(screen.getByRole("link", { name: "服务器状态" }));
    expect(await screen.findByRole("combobox", { name: "服务器" })).toHaveValue("B");
  });

  it("permits zero-feature node inventory but no host request and updates scope from fresh inventory", async () => {
    let current = [node("A", "应用甲")];
    const fetch = vi.spyOn(window, "fetch").mockImplementation(() => response(current));
    const user = userEvent.setup(); mount(operator([]), "/workspace");
    expect(await screen.findByRole("option", { name: /应用甲/ })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "服务器状态" })).not.toBeInTheDocument();
    current = [node("B", "新授权服务器")];
    await user.click(screen.getByRole("button", { name: "刷新服务器" }));
    expect(await screen.findByRole("option", { name: /新授权服务器/ })).toBeInTheDocument();
    expect(screen.getByRole("combobox", { name: "服务器" })).toHaveValue("B");
    expect(fetch.mock.calls.every(([url]) => new URL(String(url)).pathname === "/api/nodes")).toBe(true);
  });

  it("rejects a mismatched successful sample identity and offers timeout retry without raw errors", async () => {
    let mode = "wrong";
    vi.spyOn(window, "fetch").mockImplementation(input => String(input).endsWith("api/nodes") ? response([node("A")]) : mode === "wrong" ? response(sample("unknown")) : mode === "timeout" ? response({ error: { code: "NODE_PROBE_TIMEOUT", message: "private raw detail" } }, 504) : response(sample("A")));
    const user = userEvent.setup(); mount(operator(), "/server/environment");
    expect(await screen.findByRole("alert")).toHaveTextContent("采集结果与当前服务器不一致");
    expect(screen.queryByText("host-unknown")).not.toBeInTheDocument();
    mode = "timeout"; await user.click(screen.getByRole("button", { name: "重试" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("采集超时");
    expect(screen.queryByText("private raw detail")).not.toBeInTheDocument();
    mode = "okay"; await user.click(screen.getByRole("button", { name: "重试" }));
    expect(await screen.findByText("host-A")).toBeInTheDocument();
  });

  it("keeps a pending invitation creation result when navigation changes before its response", async () => {
    let finish!: (value: Response) => void;
    vi.spyOn(window, "fetch").mockImplementation(input => String(input).endsWith("/invitations") ? new Promise(resolve => { finish = resolve; }) : response(String(input).endsWith("/accounts") ? [] : [node("n", "应用甲", "PENDING", false)]));
    const user = userEvent.setup(); mount();
    await user.type(await screen.findByLabelText("服务器名称"), "应用甲");
    await user.type(screen.getByLabelText("中控内网HTTPS连接地址"), "https://10.0.0.8:9443");
    await user.click(screen.getByRole("button", { name: "创建配对邀请" }));
    await user.click(screen.getByRole("link", { name: "账号" }));
    await act(async () => finish(new Response(JSON.stringify({ nodeId: "n", code: "ephemeral-secret", fingerprint: "pending-fingerprint", expiresAt: new Date(Date.now() + 60_000).toISOString() }), { status: 201 })));
    await user.click(screen.getByRole("link", { name: "服务器" }));
    expect(await screen.findByText("pending-fingerprint")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "下载节点连接配置" })).toBeEnabled();
  });

  it("refetches the newly registered node after returning while invitation creation is still pending", async () => {
    let finish!: (value: Response) => void, registered = false;
    vi.spyOn(window, "fetch").mockImplementation(input => String(input).endsWith("/invitations") ? new Promise(resolve => { finish = resolve; }) : response(String(input).endsWith("/accounts") || !registered ? [] : [node("n", "应用甲", "PENDING", false)]));
    const user = userEvent.setup(); mount();
    await user.type(await screen.findByLabelText("服务器名称"), "应用甲");
    await user.type(screen.getByLabelText("中控内网HTTPS连接地址"), "https://10.0.0.8:9443");
    await user.click(screen.getByRole("button", { name: "创建配对邀请" }));
    await user.click(screen.getByRole("link", { name: "账号" }));
    await user.click(screen.getByRole("link", { name: "服务器" }));
    expect(screen.getByRole("button", { name: "正在创建配对邀请" })).toBeDisabled();
    registered = true;
    await act(async () => finish(new Response(JSON.stringify({ nodeId: "n", code: "ephemeral-secret", fingerprint: "new-node", expiresAt: new Date(Date.now() + 60_000).toISOString() }), { status: 201 })));
    await waitFor(() => expect(screen.getByRole("button", { name: "下载节点连接配置" })).toBeEnabled());
  });

  it("expires an invitation visibly and keeps failed refresh data honestly marked", async () => {
    let fail = false;
    vi.spyOn(window, "fetch").mockImplementation(input => String(input).endsWith("/invitations") ? response({ nodeId: "n", code: "ephemeral-secret", fingerprint: "sha256", expiresAt: new Date(Date.now() + 400).toISOString() }, 201) : fail ? response({ error: { code: "INTERNAL_ERROR", message: "private detail" } }, 503) : response([node("n", "应用甲", "PENDING", false)]));
    const user = userEvent.setup(); mount();
    await user.type(await screen.findByLabelText("服务器名称"), "应用甲");
    await user.type(screen.getByLabelText("中控内网HTTPS连接地址"), "https://10.0.0.8:9443");
    await user.click(screen.getByRole("button", { name: "创建配对邀请" }));
    expect(await screen.findByText("配对邀请已过期，请重新创建")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "下载节点连接配置" })).toBeDisabled();
    fail = true; await user.click(screen.getByRole("button", { name: "刷新服务器" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("清单未更新");
    expect(screen.getByRole("rowheader", { name: /应用甲/ })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "撤销应用甲" })).toBeDisabled();
    expect(screen.queryByText("private detail")).not.toBeInTheDocument();
  });

  it("shows offline and busy states without falling back to legacy sampling", async () => {
    let online = false;
    const fetch = vi.spyOn(window, "fetch").mockImplementation(input => String(input).endsWith("api/nodes") ? response([node("A", "应用甲", "PAIRED", online)]) : response({ error: { code: "NODE_PROBE_BUSY", message: "raw" } }, 503));
    const user = userEvent.setup(); mount(operator(), "/server/environment");
    expect(await screen.findByText(/暂不能读取节点数据/)).toHaveTextContent("离线");
    expect(fetch.mock.calls).toHaveLength(1);
    online = true; await user.click(screen.getByRole("button", { name: "刷新服务器" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("采集繁忙");
    expect(screen.queryByText("raw")).not.toBeInTheDocument();
    expect(fetch.mock.calls.every(([url]) => !String(url).includes("api/host/environment"))).toBe(true);
  });

  it("opens metrics-only status without reading host environment data", async () => {
    const fetch = vi.spyOn(window, "fetch").mockImplementation(() => response([node("A")]));
    mount(operator(["metrics.read"]), "/server/environment");
    expect(await screen.findByRole("heading", { name: "资源使用" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "服务器状态" })).toHaveAttribute("href", "/server/status");
    expect(fetch.mock.calls.every(([url]) => new URL(String(url)).pathname === "/api/nodes" || new URL(String(url)).pathname === "/api/nodes/A/metrics")).toBe(true);
  });

  it("does not restore an invitation from a late creation response after successful logout", async () => {
    let finish!: (value: Response) => void;
    vi.spyOn(window, "fetch").mockImplementation(input => String(input).endsWith("/invitations") ? new Promise(resolve => { finish = resolve; }) : String(input).endsWith("/logout") ? response(null, 204) : response([]));
    const user = userEvent.setup(); mount();
    await user.type(await screen.findByLabelText("服务器名称"), "应用甲");
    await user.type(screen.getByLabelText("中控内网HTTPS连接地址"), "https://10.0.0.8:9443");
    await user.click(screen.getByRole("button", { name: "创建配对邀请" }));
    await user.click(screen.getByRole("button", { name: "退出登录" }));
    await act(async () => finish(new Response(JSON.stringify({ nodeId: "n", code: "ephemeral-secret", fingerprint: "late-fingerprint", expiresAt: new Date(Date.now() + 60_000).toISOString() }), { status: 201 })));
    expect(screen.queryByText("late-fingerprint")).not.toBeInTheDocument();
    expect(screen.getByLabelText("服务器名称")).toHaveValue("");
  });

  it("creates an invitation in the actual StrictMode application lifecycle", async () => {
    vi.spyOn(window, "fetch").mockImplementation(input => String(input).endsWith("/invitations") ? response({ nodeId: "n", code: "ephemeral-secret", fingerprint: "strict-fingerprint", expiresAt: new Date(Date.now() + 60_000).toISOString() }, 201) : response([node("n", "应用甲", "PENDING", false)]));
    const user = userEvent.setup(); mount(admin, "/admin/nodes", true);
    await user.type(await screen.findByLabelText("服务器名称"), "应用甲");
    await user.type(screen.getByLabelText("中控内网HTTPS连接地址"), "https://10.0.0.8:9443");
    await user.click(screen.getByRole("button", { name: "创建配对邀请" }));
    expect(await screen.findByText("strict-fingerprint")).toBeInTheDocument();
  });

  it("keeps failed invite, download and unknown revoke as errors without fabricating success", async () => {
    let inviteFailed = true;
    const fetch = vi.spyOn(window, "fetch").mockImplementation(input => {
      const path = new URL(String(input)).pathname;
      if (path.endsWith("/invitations")) return inviteFailed ? response({ error: { code: "NODE_SERVICE_UNAVAILABLE", message: "raw-secret-detail" } }, 503) : response({ nodeId: "n", code: "ephemeral-secret", fingerprint: "sha256", expiresAt: new Date(Date.now() + 60_000).toISOString() }, 201);
      if (path.endsWith("/enrollment")) return response({ error: { code: "NODE_NOT_FOUND", message: "raw-secret-detail" } }, 404);
      if (path.endsWith("/revoke")) return response({ error: { code: "NODE_NOT_FOUND", message: "raw-secret-detail" } }, 404);
      return response([node("n", "应用甲", "PENDING", false)]);
    });
    const createUrl = vi.fn(); Object.defineProperty(URL, "createObjectURL", { configurable: true, value: createUrl });
    const user = userEvent.setup(); mount();
    await user.type(await screen.findByLabelText("服务器名称"), "应用甲");
    await user.type(screen.getByLabelText("中控内网HTTPS连接地址"), "https://10.0.0.8:9443");
    await user.click(screen.getByRole("button", { name: "创建配对邀请" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("配对邀请创建失败");
    expect(screen.queryByRole("button", { name: "下载节点连接配置" })).not.toBeInTheDocument();
    inviteFailed = false; await user.click(screen.getByRole("button", { name: "创建配对邀请" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "下载节点连接配置" })).toBeEnabled());
    await user.click(screen.getByRole("button", { name: "下载节点连接配置" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("连接配置下载失败");
    expect(createUrl).not.toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: "撤销应用甲" }));
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "确认撤销" }));
    expect(await within(screen.getByRole("dialog")).findByRole("alert")).toHaveTextContent("撤销失败");
    expect(screen.queryByText("已撤销", { exact: true })).not.toBeInTheDocument();
    expect(screen.queryByText("raw-secret-detail")).not.toBeInTheDocument();
    expect(fetch.mock.calls.filter(([url]) => String(url).endsWith("/revoke"))).toHaveLength(1);
  });
});
