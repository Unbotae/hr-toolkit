import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { CenterApp } from "./CenterApp";
import type { BootstrapState } from "../../api/client";
import type { AccountFeature } from "../../pages/admin/contracts";

const ids = { a: "11111111-1111-4111-8111-111111111111", b: "22222222-2222-4222-8222-222222222222" };
function mockReads() {
  return vi.spyOn(window, "fetch").mockImplementation(async input => {
    const url = new URL(String(input)), parts = url.pathname.split("/"), id = parts[3] as "a" | "b";
    let data: unknown;
    if (url.pathname === "/api/nodes") data = ["a", "b"].map(id => ({ id, name: `服务器${id.toUpperCase()}`, lifecycle: "PAIRED", online: true, lastSeenAt: null }));
    else if (url.pathname.endsWith("/logs/catalog")) data = { nodeId: id, roots: [{ id: "application", available: true }], sources: [{ id: ids[id], rootId: "application", name: `${id}.log`, size: 5, modifiedAt: 1000 }], truncated: false, nextCursor: null };
    else if (url.pathname.includes("/logs/")) data = { nodeId: id, sourceId: ids[id], startOffset: 0, nextOffset: 5, size: 5, eof: true, truncated: false, dataBase64: btoa(`LOG_${id.toUpperCase()}`) };
    else if (url.pathname.endsWith("/metrics")) data = { nodeId: id, range: url.searchParams.get("range"), startAt: 0, endAt: 60000, gapThresholdMillis: 15000, cpuCores: 2,
      current: { timestamp: 1000, cpuPercent: 20, memoryPercent: null, memoryUsedBytes: null, memoryTotalBytes: null, cpuError: null, memoryError: "未采集" },
      cpuSeries: [{ timestamp: 1000, value: 20 }], memorySeries: [], disks: [{ id: "dev@/", device: "dev", mountPoint: "/", totalBytes: 1000, usableBytes: 400, usedBytes: 600, usedPercent: 60 }],
      selectedDiskId: "dev@/", diskError: null, logUsage: { bytes: null, sampledAt: null, error: "未配置" }, logSeries: [], historyError: null };
    else if (url.pathname.endsWith("/host-environment")) data = { nodeId: id, collectedAt: "2026-11-11T00:00:00Z", system: { hostname: `host-${id}` }, hardware: { cpuCores: 2 }, javaRuntime: { version: "1.8" } };
    else throw new Error("Unexpected route: "+url.pathname);
    return new Response(JSON.stringify(data), { status: 200 });
  });
}
function mount(features: AccountFeature[], initial = "/") {
  const state: BootstrapState = { runtimeRole: "CENTER", runtimeEdition: "REGULAR", initializationState: "READY", authenticated: true, csrfToken: "csrf", role: "OPERATOR", username: "reader",
    account: { id: "reader", username: "reader", displayName: "实施", role: "OPERATOR", state: "ACTIVE", nodeIds: ["a", "b"], features, loginResetRequired: false, secondaryResetRequired: false } };
  render(<MemoryRouter initialEntries={[initial]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><CenterApp bootstrap={state} onRefresh={vi.fn()} onLoggedOut={vi.fn()} /></MemoryRouter>);
}
afterEach(() => vi.restoreAllMocks());
describe("regular node read pages", () => {
  it("opens the available logs directly and keeps server selection scoped to the content", async () => {
    const calls = mockReads(); mount(["logs.read"]);
    expect(await screen.findByRole("heading", { name: "日志中心", level: 1 })).toBeInTheDocument();
    expect(await screen.findByText("LOG_A")).toBeInTheDocument();
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "服务器" }), "b");
    expect(await screen.findByText("LOG_B")).toBeInTheDocument(); expect(screen.queryByText("LOG_A")).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "运维工作区" })).not.toBeInTheDocument();
    expect(calls.mock.calls.every(([url]) => new URL(String(url)).pathname.startsWith("/api/nodes"))).toBe(true);
  });
  it("opens actual resource usage without a host grant or legacy refresh route", async () => {
    const calls = mockReads(); mount(["metrics.read"]);
    expect(await screen.findByRole("heading", { name: "资源使用", level: 1 })).toBeInTheDocument();
    expect(await screen.findByRole("heading", { name: "默认磁盘" })).toBeInTheDocument();
    expect(screen.queryByRole("tab", { name: "主机环境" })).not.toBeInTheDocument();
    expect(screen.queryByText("应用所在磁盘", { exact: true })).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "刷新资源数据" }));
    await waitFor(() => expect(calls.mock.calls.filter(([url]) => new URL(String(url)).pathname.endsWith("/metrics")).length).toBeGreaterThan(1));
    expect(calls.mock.calls.every(([url]) => new URL(String(url)).pathname.startsWith("/api/nodes"))).toBe(true);
  });
  it("allows only granted server tabs while preserving the selected node", async () => {
    mockReads(); mount(["host.read", "metrics.read"]);
    await screen.findByRole("heading", { name: "资源使用", level: 1 });
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "服务器" }), "b");
    await userEvent.click(screen.getByRole("tab", { name: "主机环境" }));
    expect(await screen.findByText("host-b")).toBeInTheDocument();
    expect(screen.getByRole("combobox", { name: "服务器" })).toHaveValue("b");
    expect(screen.queryByRole("tab", { name: "应用组件" })).not.toBeInTheDocument();
  });
});
