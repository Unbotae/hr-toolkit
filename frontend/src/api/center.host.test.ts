import { afterEach, describe, expect, it, vi } from "vitest";
import { createCenterApi } from "./center";

const sample = () => ({ nodeId: "node-a", collectedAt: "2026-11-11T00:00:00Z",
  system: { hostname: "server-a", ipAddresses: null },
  hardware: { cpuModel: "sample", disks: null }, javaRuntime: { version: "1.8.0" } });
function reply(body: unknown) { vi.spyOn(window, "fetch").mockResolvedValue(new Response(JSON.stringify(body), { status: 200 })); }

describe("node host response boundary", () => {
  afterEach(() => vi.restoreAllMocks());
  it("normalizes absent optional collections and scalar values without inventing hardware measurements", async () => {
    reply(sample());
    const result = await createCenterApi("csrf").hostEnvironment("node-a");
    expect(result.system.ipAddresses).toEqual([]);
    expect(result.system.operatingSystem).toBeNull();
    expect(result.hardware.disks).toEqual([]);
    expect(result.hardware.cpuCores).toBeNull();
    expect(result.hardware.memoryTotalBytes).toBeNull();
    expect(result.javaRuntime.vendor).toBeNull();
  });
  it("rejects a response belonging to a different server", async () => {
    reply({ ...sample(), nodeId: "node-b" });
    const result = createCenterApi("csrf").hostEnvironment("node-a");
    await expect(result).rejects.toThrow(/服务器|节点/);
    await expect(result).rejects.toMatchObject({ code: "NODE_IDENTITY_MISMATCH" });
  });
  it("treats zero total capacity as unavailable but retains a legitimate zero free-space value", async () => {
    reply({ ...sample(), hardware: { cpuCores: 0, memoryTotalBytes: 0,
      disks: [{ device: "/dev/vda", mountPoint: "/", totalBytes: 0, usableBytes: 0 }] } });
    const result = await createCenterApi("csrf").hostEnvironment("node-a");
    expect(result.hardware.cpuCores).toBeNull();
    expect(result.hardware.memoryTotalBytes).toBeNull();
    expect(result.hardware.disks[0].totalBytes).toBeNull();
    expect(result.hardware.disks[0].usableBytes).toBe(0);
  });
  it.each([{}, { ...sample(), collectedAt: "invalid" }, { ...sample(), system: null },
    { ...sample(), system: { ipAddresses: "127.0.0.1" } },
    { ...sample(), hardware: { cpuCores: "8", disks: [] } },
    { ...sample(), hardware: { cpuCores: -3, disks: [] } },
    { ...sample(), hardware: { disks: [{ device: "/dev/vda", mountPoint: {} }] } }])(
    "rejects malformed node metadata instead of passing it to the renderer: %#", async value => {
      reply(value);
      await expect(createCenterApi("csrf").hostEnvironment("node-a")).rejects.toThrow();
    });
  it("projects only display metadata and never forwards unexpected environment or command fields", async () => {
    reply({ ...sample(), commands: [{ command: "unused" }], password: "synthetic-secret",
      javaRuntime: { version: "1.8.0", inputArguments: "-Dsecret=synthetic-secret", environment: { SECRET: "synthetic-secret" } } });
    const result = await createCenterApi("csrf").hostEnvironment("node-a");
    expect(JSON.stringify(result)).not.toContain("synthetic-secret");
    expect(result).not.toHaveProperty("commands");
    expect(result.javaRuntime).not.toHaveProperty("inputArguments");
  });
});
