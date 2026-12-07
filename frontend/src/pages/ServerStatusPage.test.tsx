import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type ResourceMetrics } from "../api/client";
import { ServerStatusPage } from "./ServerStatusPage";

const now = Date.UTC(2026, 8, 24, 10, 0, 0);

function metrics(overrides: Partial<ResourceMetrics> = {}): ResourceMetrics {
  return {
    range: "10m",
    startAt: now - 600_000,
    endAt: now,
    gapThresholdMillis: 15_000,
    cpuCores: 8,
    current: {
      timestamp: now,
      cpuPercent: 27,
      memoryPercent: 64,
      memoryUsedBytes: 10_200_000_000,
      memoryTotalBytes: 16_000_000_000,
      cpuError: null,
      memoryError: null,
    },
    cpuSeries: [{ timestamp: now - 5_000, value: 27 }],
    memorySeries: [{ timestamp: now - 5_000, value: 64 }],
    disks: [
      { id: "/dev/vda1@/", device: "/dev/vda1", mountPoint: "/", totalBytes: 200_000_000_000, usedBytes: 144_000_000_000, usableBytes: 56_000_000_000, usedPercent: 72 },
      { id: "/dev/vdb1@/data", device: "/dev/vdb1", mountPoint: "/data", totalBytes: 100_000_000_000, usedBytes: 41_000_000_000, usableBytes: 59_000_000_000, usedPercent: 41 },
    ],
    selectedDiskId: "/dev/vda1@/",
    diskError: null,
    logUsage: { bytes: 5_200_000_000, sampledAt: now, error: null },
    logSeries: [],
    historyError: null,
    ...overrides,
  };
}

function renderPage() {
  return render(
    <MemoryRouter initialEntries={["/server/status"]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
      <ServerStatusPage csrfToken="csrf" />
    </MemoryRouter>,
  );
}

describe("ServerStatusPage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("loads real values and requests strict ranges", async () => {
    const resourceMetrics = vi.spyOn(api, "resourceMetrics").mockImplementation(async (range) => metrics({ range }));
    const user = userEvent.setup();
    renderPage();

    expect(await screen.findByText("27%")).toBeInTheDocument();
    expect(resourceMetrics).toHaveBeenCalledWith("10m");
    expect(screen.getByText("8 核")).toBeInTheDocument();
    expect(screen.getByText(/10\.2 GB \/ 16 GB/)).toBeInTheDocument();
    expect(screen.getByText("暂无历史数据")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "过去 1 小时" }));
    await waitFor(() => expect(resourceMetrics).toHaveBeenLastCalledWith("1h"));
    await user.click(screen.getByRole("button", { name: "过去 24 小时" }));
    await waitFor(() => expect(resourceMetrics).toHaveBeenLastCalledWith("24h"));
  });

  it("keeps successful metrics visible when cpu fails", async () => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics({
      current: { ...metrics().current, cpuPercent: null, cpuError: "CPU 数据读取失败" },
      cpuSeries: [],
    }));
    renderPage();

    expect(await screen.findByText("CPU 数据读取失败")).toBeInTheDocument();
    expect(screen.getByText("64%")).toBeInTheDocument();
  });

  it("switches file systems and refreshes the current range", async () => {
    const resourceMetrics = vi.spyOn(api, "resourceMetrics")
      .mockResolvedValueOnce(metrics())
      .mockResolvedValueOnce(metrics({ current: { ...metrics().current, cpuPercent: 31 } }));
    const refreshResourceMetrics = vi.spyOn(api, "refreshResourceMetrics").mockResolvedValue(undefined);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("27%");
    await user.selectOptions(screen.getByRole("combobox", { name: "查看磁盘" }), "/dev/vdb1@/data");
    expect(screen.getByRole("progressbar", { name: "磁盘已用容量" })).toHaveAttribute("aria-valuenow", "41");

    await user.click(screen.getByRole("button", { name: "刷新资源数据" }));
    await waitFor(() => expect(refreshResourceMetrics).toHaveBeenCalledWith("csrf"));
    await waitFor(() => expect(resourceMetrics).toHaveBeenCalledTimes(2));
    expect(await screen.findByText("31%")).toBeInTheDocument();
    expect(screen.getByRole("combobox", { name: "查看磁盘" })).toHaveValue("/dev/vdb1@/data");
  });

  it("uses warning styling when the selected disk is critically full", async () => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics({
      disks: [{ id: "/dev/vda1@/", device: "/dev/vda1", mountPoint: "/", totalBytes: 100,
        usedBytes: 92, usableBytes: 8, usedPercent: 92 }],
    }));
    renderPage();

    const warning = await screen.findByText("警告");
    expect(warning).toHaveClass("status-chip--warning");
    expect(screen.getByRole("progressbar", { name: "磁盘已用容量" })).toHaveClass("disk-capacity--warning");
  });

  it("uses the backend application disk preference and labels capacity and mount metadata", async () => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics({ selectedDiskId: "/dev/vdb1@/data" }));
    renderPage();

    expect(await screen.findByRole("heading", { name: "应用所在磁盘" })).toBeInTheDocument();
    expect(screen.getByRole("combobox", { name: "查看磁盘" })).toHaveValue("/dev/vdb1@/data");
    const disk = screen.getByRole("region", { name: "应用所在磁盘" });
    expect(within(disk).getByText("剩余空间")).toBeInTheDocument();
    expect(within(disk).getByText("59 GB")).toBeInTheDocument();
    expect(within(disk).getByText("已用")).toBeInTheDocument();
    expect(within(disk).getByText("总容量")).toBeInTheDocument();
    expect(within(disk).getByText("数据目录 /data")).toBeInTheDocument();
  });

  it("does not call a fallback disk the application disk or hide history failures", async () => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics({ selectedDiskId: null, historyError: "历史趋势读取失败" }));
    renderPage();
    await screen.findByText("27%");
    expect(screen.queryByRole("heading", { name: "应用所在磁盘" })).not.toBeInTheDocument();
    expect(screen.getByText("历史趋势读取失败")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "应用日志占用" })).toBeInTheDocument();
  });

  it("keeps small daily log values legible and orders unsorted history by time", async () => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics({ logSeries: [
      { timestamp: now, value: 2_000_000 },
      { timestamp: now - 86_400_000, value: 1_000_000 },
    ] }));
    renderPage();
    await screen.findByText("27%");
    const log = screen.getByRole("region", { name: "应用日志占用" });
    expect(within(log).getByRole("img", { name: "趋势图，当前 2 MB" })).toBeInTheDocument();
    expect(within(log).getByText("3 MB")).toBeInTheDocument();
  });

  it("falls back safely when the backend preference does not match a collected disk", async () => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics({ selectedDiskId: "missing-disk" }));
    renderPage();
    expect(await screen.findByRole("combobox", { name: "查看磁盘" })).toHaveValue("/dev/vda1@/");
    expect(screen.queryByRole("heading", { name: "应用所在磁盘" })).not.toBeInTheDocument();
  });

  it("follows an updated backend application preference until the user explicitly chooses another disk", async () => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValueOnce(metrics())
      .mockResolvedValueOnce(metrics({ selectedDiskId: "/dev/vdb1@/data" }));
    vi.spyOn(api, "refreshResourceMetrics").mockResolvedValue(undefined);
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("27%");
    await user.click(screen.getByRole("button", { name: "刷新资源数据" }));
    await waitFor(() => expect(screen.getByRole("combobox", { name: "查看磁盘" })).toHaveValue("/dev/vdb1@/data"));
  });

  it.each([false, true])("keeps log title and current usage in one compact header (history: %s)", async (hasHistory) => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics({ logSeries: hasHistory ? [
      { timestamp: now - 86_400_000, value: 5_000_000_000 },
      { timestamp: now, value: 5_200_000_000 },
    ] : [] }));
    renderPage();
    const heading = await screen.findByRole("heading", { name: "应用日志占用" });
    const header = heading.closest("header");
    expect(header).not.toBeNull();
    expect(within(header!).getByText("5.2 GB")).toHaveAttribute("aria-label", "当前占用 5.2 GB");
    const panel = screen.getByRole("region", { name: "应用日志占用" });
    expect(within(panel).queryByText("当前占用")).not.toBeInTheDocument();
    if (hasHistory) expect(within(panel).getByRole("img", { name: "趋势图，当前 5.2 GB" })).toBeInTheDocument();
    else {
      expect(within(panel).getByText("暂无历史数据")).toBeInTheDocument();
      expect(within(panel).queryByText("后续每日采集后显示")).not.toBeInTheDocument();
    }
  });
});
