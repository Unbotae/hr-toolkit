import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type ResourceMetrics } from "../api/client";
import { ServerStatusPage } from "./ServerStatusPage";

const now = Date.UTC(2026, 8, 24, 10, 0, 0);

function metrics(overrides: Partial<ResourceMetrics> = {}): ResourceMetrics {
  return {
    range: "60s",
    startAt: now - 60_000,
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
    const resourceMetrics = vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics());
    const user = userEvent.setup();
    renderPage();

    expect(await screen.findByText("27%")).toBeInTheDocument();
    expect(screen.getByText("8 核")).toBeInTheDocument();
    expect(screen.getByText(/10\.2 GB \/ 16 GB/)).toBeInTheDocument();
    expect(screen.getByText("尚无历史趋势")).toBeInTheDocument();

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
    await user.click(screen.getByRole("button", { name: /\/dev\/vdb1/ }));
    expect(screen.getAllByText("41%")).toHaveLength(2);

    await user.click(screen.getByRole("button", { name: "刷新资源数据" }));
    await waitFor(() => expect(refreshResourceMetrics).toHaveBeenCalledWith("csrf"));
    await waitFor(() => expect(resourceMetrics).toHaveBeenCalledTimes(2));
    expect(await screen.findByText("31%")).toBeInTheDocument();
  });

  it("uses warning styling when the selected disk is critically full", async () => {
    vi.spyOn(api, "resourceMetrics").mockResolvedValue(metrics({
      disks: [{ id: "/dev/vda1@/", device: "/dev/vda1", mountPoint: "/", totalBytes: 100,
        usedBytes: 92, usableBytes: 8, usedPercent: 92 }],
    }));
    renderPage();

    const warning = await screen.findByText("警告");
    expect(warning).toHaveClass("status-chip--warning");
  });
});
