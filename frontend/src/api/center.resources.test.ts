import { afterEach, describe, expect, it, vi } from "vitest";
import { createCenterApi } from "./center";

const nodeId = "node-a";
const disk = () => ({ id: "dev@/", device: "dev", mountPoint: "/", totalBytes: 100, usedBytes: 60, usableBytes: 40, usedPercent: 60 });
const current = () => ({ timestamp: 1000, cpuPercent: 0, memoryPercent: null, memoryUsedBytes: null,
  memoryTotalBytes: null, cpuError: null, memoryError: null });
const metrics = () => ({ nodeId, range: "60s", startAt: 0, endAt: 1000, gapThresholdMillis: 15000,
  cpuCores: 8, current: current(), cpuSeries: [{ timestamp: 1000, value: 0 }], memorySeries: [],
  disks: [disk()], selectedDiskId: disk().id, diskError: null,
  logUsage: { bytes: null, sampledAt: null, error: "不可用" }, logSeries: [], historyError: null });
function reply(body: unknown) {
  return vi.spyOn(window, "fetch").mockResolvedValue(new Response(JSON.stringify(body), { status: 200 }));
}
afterEach(() => { vi.restoreAllMocks(); document.querySelector("base")?.remove(); });

describe("center complete node resources", () => {
  it("requests the authenticated base-relative GET with encoded node and range", async () => {
    const base = document.createElement("base"); base.href = "/console/"; document.head.append(base);
    const fetch = reply({ ...metrics(), nodeId: "a/b" });
    expect(await createCenterApi("csrf").metricsView("a/b", "60s")).toEqual({ ...metrics(), nodeId: "a/b" });
    const [url, init] = fetch.mock.calls[0];
    expect(new URL(String(url)).pathname + new URL(String(url)).search).toBe("/console/api/nodes/a%2Fb/metrics?range=60s");
    expect(init?.credentials).toBe("same-origin"); expect(init?.body).toBeUndefined();
    expect(!init?.method || init.method === "GET").toBe(true);
  });
  it.each(["bad", "", null, undefined, 60])("rejects range %s before fetching", async range => {
    const fetch = reply(metrics());
    await expect(createCenterApi("csrf").metricsView(nodeId, range as "60s")).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
    expect(fetch).not.toHaveBeenCalled();
  });
  it.each([{ nodeId: "node-b" }, { range: "1h" }])("rejects mismatched identity/range %#", async patch => {
    reply({ ...metrics(), ...patch });
    await expect(createCenterApi("csrf").metricsView(nodeId, "60s")).rejects.toMatchObject({ code: "NODE_IDENTITY_MISMATCH" });
  });
  it("propagates server errors without legacy fallback", async () => {
    const fetch = vi.spyOn(window, "fetch").mockResolvedValue(new Response(JSON.stringify({ error: { code: "DENIED", message: "拒绝" } }), { status: 403 }));
    await expect(createCenterApi("csrf").metricsView(nodeId, "60s")).rejects.toMatchObject({ code: "DENIED" });
    expect(fetch).toHaveBeenCalledTimes(1);
  });
  it("projects only known root/current/point/disk/log fields", async () => {
    const value = metrics();
    reply({ ...value, secret: "private", current: { ...value.current, secret: 1 },
      cpuSeries: [{ ...value.cpuSeries[0], secret: 1 }], disks: [{ ...disk(), secret: 1 }], logUsage: { ...value.logUsage, secret: 1 } });
    expect(await createCenterApi("csrf").metricsView(nodeId, "60s")).toEqual(value);
  });
  it("normalizes missing optional scalar measurements to null", async () => {
    reply({ ...metrics(), current: { timestamp: 1000 }, logUsage: {} });
    expect(await createCenterApi("csrf").metricsView(nodeId, "60s")).toEqual({ ...metrics(), current: { ...current(), cpuPercent: null }, logUsage: { bytes: null, sampledAt: null, error: null } });
  });
  it("preserves every real 24h aggregate boundary point", async () => {
    const points = Array.from({ length: 289 }, (_, index) => ({ timestamp: index * 300000, value: index % 101 }));
    reply({ ...metrics(), range: "24h", endAt: 86400000, cpuSeries: points, memorySeries: points, logSeries: points });
    const result = await createCenterApi("csrf").metricsView(nodeId, "24h");
    expect(result.cpuSeries).toEqual(points); expect(result.memorySeries).toEqual(points); expect(result.logSeries).toEqual(points);
  });
  it("supports full-length device and mount paths and disk identities", async () => {
    const longDisk = { ...disk(), id: "x".repeat(8193), device: "d".repeat(4096), mountPoint: "/" + "m".repeat(4095) };
    reply({ ...metrics(), disks: [longDisk], selectedDiskId: longDisk.id });
    expect((await createCenterApi("csrf").metricsView(nodeId, "60s")).disks).toEqual([longDisk]);
  });
  it.each([
    { startAt: -1 }, { endAt: 0.5 }, { startAt: 1001 }, { gapThresholdMillis: 0 }, { cpuCores: "8" },
    { cpuCores: Number.MAX_SAFE_INTEGER + 1 }, { current: null }, { current: { ...current(), timestamp: "1000" } },
    { current: { ...current(), cpuPercent: 101 } }, { current: { ...current(), memoryPercent: -1 } },
    { current: { ...current(), memoryUsedBytes: 2, memoryTotalBytes: 1 } },
    { current: { ...current(), cpuError: {} } }, { current: { ...current(), memoryUsedBytes: 0.5 } },
    { cpuSeries: null }, { memorySeries: [{ timestamp: 100, value: "1" }] },
    { cpuSeries: [{ timestamp: -1, value: 0 }] }, { cpuSeries: [{ timestamp: 1, value: 101 }] },
    { logSeries: [{ timestamp: 1, value: -1 }] }, { logSeries: [{ timestamp: 1, value: 0.5 }] },
    { logSeries: [{ timestamp: Number.MAX_SAFE_INTEGER + 1, value: 1 }] },
    { cpuSeries: Array.from({ length: 513 }, () => ({ timestamp: 1, value: 1 })) },
    { memorySeries: Array.from({ length: 513 }, () => ({ timestamp: 1, value: 1 })) },
    { logSeries: Array.from({ length: 513 }, () => ({ timestamp: 1, value: 1 })) },
    { disks: Array.from({ length: 513 }, (_, i) => ({ ...disk(), id: `${i}` })) },
    { disks: [disk(), disk()] }, { selectedDiskId: "missing" }, { disks: null }, { diskError: {} },
    { logUsage: null }, { logUsage: { bytes: -1 } }, { logUsage: { bytes: Number.MAX_SAFE_INTEGER + 1 } },
    { logUsage: { sampledAt: 0.5 } }, { logUsage: { error: {} } }, { historyError: [] },
  ])("rejects malformed complete resources %#", async patch => {
    reply({ ...metrics(), ...patch });
    await expect(createCenterApi("csrf").metricsView(nodeId, "60s")).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it.each([
    { totalBytes: 0 }, { totalBytes: 101 }, { usableBytes: 39 }, { usedBytes: -1 }, { usedBytes: 60.5 },
    { usedPercent: 101 }, { totalBytes: Number.MAX_SAFE_INTEGER + 1 }, { device: {} }, { mountPoint: 1 },
    { id: "" }, { id: "x".repeat(8194) }, { device: "x".repeat(4097) }, { mountPoint: "x".repeat(4097) },
  ])("rejects invalid disk metadata %#", async patch => {
    const changed = { ...disk(), ...patch };
    reply({ ...metrics(), disks: [changed], selectedDiskId: changed.id });
    await expect(createCenterApi("csrf").metricsView(nodeId, "60s")).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it("accepts an empty disk set and null preference", async () => {
    const value = { ...metrics(), disks: [], selectedDiskId: null };
    reply(value); expect(await createCenterApi("csrf").metricsView(nodeId, "60s")).toEqual(value);
  });
  it("rejects used memory above total in the existing current endpoint too", async () => {
    reply({ nodeId, ...current(), memoryUsedBytes: 2, memoryTotalBytes: 1 });
    await expect(createCenterApi("csrf").metricsCurrent(nodeId)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
});
