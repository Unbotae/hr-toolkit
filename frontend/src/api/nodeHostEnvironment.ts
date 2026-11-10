import type { HostEnvironment } from "./client";

export type HostDisplayEnvironment = Omit<HostEnvironment, "commands" | "hardware" | "javaRuntime"> & {
  hardware: Omit<HostEnvironment["hardware"], "cpuCores" | "memoryTotalBytes" | "disks"> & {
    cpuCores: number | null; memoryTotalBytes: number | null;
    disks: Array<{ device: string; mountPoint: string; totalBytes: number | null; usableBytes: number | null }>;
  };
  javaRuntime: Omit<HostEnvironment["javaRuntime"], "inputArguments"> & { inputArguments?: string | null };
};
export type NodeHostEnvironment = HostDisplayEnvironment & { nodeId: string };

const invalid = () => Object.assign(new Error("节点采集结果格式无效，请检查节点版本后重试"), { code: "INVALID_NODE_METADATA" });
function object(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw invalid();
  return value as Record<string, unknown>;
}
function text(value: unknown): string | null {
  if (value == null) return null;
  if (typeof value !== "string") throw invalid();
  return value;
}
function measurement(value: unknown): number | null {
  if (value == null) return null;
  if (typeof value !== "number" || !Number.isFinite(value) || value < 0) throw invalid();
  return value;
}
function totalMeasurement(value: unknown): number | null {
  const measured = measurement(value);
  return measured === 0 ? null : measured;
}
function list(value: unknown): unknown[] {
  if (value == null) return [];
  if (!Array.isArray(value)) throw invalid();
  return value;
}

/** Project the wire DTO instead of trusting a compile-time cast or forwarding unknown fields. */
export function nodeHostEnvironment(value: unknown, expectedNodeId: string): NodeHostEnvironment {
  const root = object(value);
  if (root.nodeId !== expectedNodeId) throw Object.assign(new Error("采集结果与当前服务器不一致，请重新读取"), { code: "NODE_IDENTITY_MISMATCH" });
  if (typeof root.collectedAt !== "string" || !Number.isFinite(Date.parse(root.collectedAt))) throw invalid();
  const system = object(root.system), hardware = object(root.hardware), java = object(root.javaRuntime);
  return {
    nodeId: expectedNodeId, collectedAt: root.collectedAt,
    system: {
      hostname: text(system.hostname), operatingSystem: text(system.operatingSystem),
      operatingSystemVersion: text(system.operatingSystemVersion), kernelVersion: text(system.kernelVersion),
      architecture: text(system.architecture), currentUser: text(system.currentUser), error: text(system.error),
      ipAddresses: list(system.ipAddresses).map(address => {
        if (typeof address !== "string") throw invalid();
        return address;
      }),
    },
    hardware: {
      cpuModel: text(hardware.cpuModel), cpuCores: totalMeasurement(hardware.cpuCores),
      memoryTotalBytes: totalMeasurement(hardware.memoryTotalBytes), error: text(hardware.error),
      disks: list(hardware.disks).map(value => {
        const disk = object(value);
        if (typeof disk.device !== "string" || typeof disk.mountPoint !== "string") throw invalid();
        return { device: disk.device, mountPoint: disk.mountPoint,
          totalBytes: totalMeasurement(disk.totalBytes), usableBytes: measurement(disk.usableBytes) };
      }),
    },
    javaRuntime: { version: text(java.version), vendor: text(java.vendor), home: text(java.home),
      virtualMachine: text(java.virtualMachine), error: text(java.error) },
  };
}
