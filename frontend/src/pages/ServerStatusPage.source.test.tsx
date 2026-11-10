import { act, fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { api, type ResourceMetrics } from "../api/client";
import { ServerStatusPage } from "./ServerStatusPage";

function metrics(range: ResourceMetrics["range"] = "60s", cpuPercent = 27): ResourceMetrics {
  return { range, startAt: 0, endAt: 60000, gapThresholdMillis: 15000, cpuCores: 8,
    current: { timestamp: 60000, cpuPercent, memoryPercent: null, memoryUsedBytes: null, memoryTotalBytes: null, cpuError: null, memoryError: null },
    cpuSeries: [], memorySeries: [], disks: [{ id: "dev@/", device: "dev", mountPoint: "/", totalBytes: 100, usedBytes: 60, usableBytes: 40, usedPercent: 60 }],
    selectedDiskId: "dev@/", diskError: null, logUsage: { bytes: null, sampledAt: null, error: null }, logSeries: [], historyError: null };
}
function deferred<T>() {
  let resolve!: (value: T) => void, reject!: (reason: unknown) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}
function page(source: { load(range: ResourceMetrics["range"]): Promise<ResourceMetrics>; refresh?(range: ResourceMetrics["range"]): Promise<ResourceMetrics> }, pollIntervalMs = 0) {
  return <MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
    <ServerStatusPage csrfToken="csrf" source={source} showTabs={false} navigation={<nav aria-label="节点页面">资源 日志</nav>}
      diskContextLabel="默认磁盘" logScopeLabel="已配置日志" pollIntervalMs={pollIntervalMs} />
  </MemoryRouter>;
}
async function settle() { await act(async () => { await Promise.resolve(); }); }

describe("ServerStatusPage node source", () => {
  beforeEach(() => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics());
    vi.spyOn(api, "refreshResourceMetrics").mockResolvedValue(undefined);
  });
  afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });

  it("uses only the injected load for initial/range/refresh and replaces tabs and scope labels", async () => {
    const source = { load: vi.fn(async (range: ResourceMetrics["range"]) => metrics(range)) };
    render(page(source)); await settle();
    expect(screen.getByText("27%")).toBeInTheDocument();
    expect(screen.getByRole("navigation", { name: "节点页面" })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "主机环境" })).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "默认磁盘" })).toBeInTheDocument();
    expect(screen.getByRole("region", { name: "已配置日志占用" })).toBeInTheDocument();
    expect(screen.queryByText(/应用所在磁盘/)).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "过去 1 小时" })); await settle();
    fireEvent.click(screen.getByRole("button", { name: "刷新资源数据" })); await settle();
    expect(source.load.mock.calls.map(([range]) => range)).toEqual(["60s", "1h", "1h"]);
    expect(api.resourceMetrics).not.toHaveBeenCalled(); expect(api.refreshResourceMetrics).not.toHaveBeenCalled();
  });
  it("uses optional source refresh results without another load or legacy mutation", async () => {
    const source = { load: vi.fn(async () => metrics()), refresh: vi.fn(async (range: ResourceMetrics["range"]) => metrics(range, 31)) };
    render(page(source)); await settle();
    fireEvent.click(screen.getByRole("button", { name: "刷新资源数据" })); await settle();
    expect(source.refresh).toHaveBeenCalledTimes(1); expect(source.refresh).toHaveBeenCalledWith("60s"); expect(source.load).toHaveBeenCalledTimes(1);
    expect(screen.getByText("31%")).toBeInTheDocument(); expect(api.refreshResourceMetrics).not.toHaveBeenCalled();
  });
  it("clears old range data while loading and ignores a late previous range", async () => {
    const previous = deferred<ResourceMetrics>(), next = deferred<ResourceMetrics>();
    const source = { load: vi.fn().mockResolvedValueOnce(metrics()).mockReturnValueOnce(previous.promise).mockReturnValueOnce(next.promise) };
    render(page(source)); await settle();
    fireEvent.click(screen.getByRole("button", { name: "过去 1 小时" }));
    expect(screen.queryByText("27%")).not.toBeInTheDocument();
    expect(screen.getByText("正在读取资源数据")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "过去 24 小时" }));
    expect(source.load).toHaveBeenLastCalledWith("24h");
    await act(async () => { next.resolve(metrics("24h", 42)); });
    await act(async () => { previous.resolve(metrics("1h", 99)); });
    expect(screen.getByText("42%")).toBeInTheDocument(); expect(screen.queryByText("99%")).not.toBeInTheDocument();
  });
  it.each(["resolve", "reject"])("ignores old source %s after changing node/source", async completion => {
    const old = deferred<ResourceMetrics>(), fresh = deferred<ResourceMetrics>();
    const oldSource = { load: vi.fn(() => old.promise) }, newSource = { load: vi.fn(() => fresh.promise) };
    const view = render(page(oldSource));
    view.rerender(page(newSource));
    expect(newSource.load).toHaveBeenCalledWith("60s");
    await act(async () => { fresh.resolve(metrics("60s", 42)); });
    await act(async () => { if (completion === "resolve") old.resolve(metrics("60s", 99)); else old.reject(new Error("旧服务器失败")); });
    expect(screen.getByText("42%")).toBeInTheDocument(); expect(screen.queryByText("99%")).not.toBeInTheDocument();
    expect(screen.queryByText("旧服务器失败")).not.toBeInTheDocument();
  });
  it("clears successful old source data until the new source responds", async () => {
    const fresh = deferred<ResourceMetrics>();
    const view = render(page({ load: vi.fn(async () => metrics()) })); await settle();
    view.rerender(page({ load: vi.fn(() => fresh.promise) }));
    expect(screen.queryByText("27%")).not.toBeInTheDocument();
    expect(screen.getByText("正在读取资源数据")).toBeInTheDocument();
    await act(async () => { fresh.resolve(metrics("60s", 42)); });
  });
  it("polls without overlapping pending load/refresh and stops after unmount", async () => {
    vi.useFakeTimers();
    const initial = deferred<ResourceMetrics>(), refresh = deferred<ResourceMetrics>(), poll = deferred<ResourceMetrics>();
    const source = { load: vi.fn().mockReturnValueOnce(initial.promise).mockReturnValueOnce(poll.promise), refresh: vi.fn(() => refresh.promise) };
    const view = render(page(source, 5000));
    await act(async () => { vi.advanceTimersByTime(15000); });
    fireEvent.click(screen.getByRole("button", { name: "刷新资源数据" }));
    expect(source.load).toHaveBeenCalledTimes(1); expect(source.refresh).not.toHaveBeenCalled();
    await act(async () => { initial.resolve(metrics()); });
    fireEvent.click(screen.getByRole("button", { name: "刷新资源数据" }));
    fireEvent.click(screen.getByRole("button", { name: "刷新资源数据" }));
    await act(async () => { vi.advanceTimersByTime(15000); });
    expect(source.refresh).toHaveBeenCalledTimes(1); expect(source.load).toHaveBeenCalledTimes(1);
    await act(async () => { refresh.resolve(metrics("60s", 31)); });
    await act(async () => { vi.advanceTimersByTime(5000); });
    expect(source.load).toHaveBeenCalledTimes(2);
    fireEvent.click(screen.getByRole("button", { name: "刷新资源数据" }));
    await act(async () => { vi.advanceTimersByTime(10000); });
    expect(source.refresh).toHaveBeenCalledTimes(1); expect(source.load).toHaveBeenCalledTimes(2);
    view.unmount();
    await act(async () => { poll.reject(new Error("已卸载请求")); vi.advanceTimersByTime(10000); });
    expect(source.load).toHaveBeenCalledTimes(2); expect(api.resourceMetrics).not.toHaveBeenCalled();
  });
  it("starts the new range immediately even while a previous refresh is pending", async () => {
    const previous = deferred<ResourceMetrics>();
    const source = { load: vi.fn(async (range: ResourceMetrics["range"]) => metrics(range, range === "1h" ? 42 : 27)), refresh: vi.fn(() => previous.promise) };
    render(page(source)); await settle();
    fireEvent.click(screen.getByRole("button", { name: "刷新资源数据" }));
    fireEvent.click(screen.getByRole("button", { name: "过去 1 小时" })); await settle();
    expect(screen.getByText("42%")).toBeInTheDocument();
    await act(async () => { previous.resolve(metrics("60s", 99)); });
    expect(screen.getByText("42%")).toBeInTheDocument(); expect(screen.queryByText("99%")).not.toBeInTheDocument();
  });
  it("shows provider failures and retries the same provider without fallback", async () => {
    const source = { load: vi.fn().mockRejectedValueOnce(new Error("节点不可用")).mockResolvedValueOnce(metrics()) };
    render(page(source)); await settle();
    expect(screen.getByRole("alert")).toHaveTextContent("节点不可用");
    fireEvent.click(screen.getByRole("button", { name: "刷新资源数据" })); await settle();
    expect(screen.getByText("27%")).toBeInTheDocument();
    expect(api.resourceMetrics).not.toHaveBeenCalled(); expect(api.refreshResourceMetrics).not.toHaveBeenCalled();
  });
});
