import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type HostEnvironment } from "../api/client";
import { HostEnvironmentPage } from "./HostEnvironmentPage";
import { nodeHostEnvironment } from "../api/nodeHostEnvironment";

function environment(overrides: Partial<HostEnvironment> = {}): HostEnvironment {
  return {
    collectedAt: "2026-09-26T08:30:00Z",
    system: {
      hostname: "hr3", operatingSystem: "openEuler", operatingSystemVersion: "22.03 LTS",
      kernelVersion: "5.10.0", architecture: "aarch64", ipAddresses: ["10.0.0.8"], currentUser: "appuser", error: null,
    },
    hardware: {
      cpuModel: "Kunpeng-920", cpuCores: 8, memoryTotalBytes: 32_000_000_000,
      disks: [{ device: "/dev/vda1", mountPoint: "/", totalBytes: 100_000_000_000, usableBytes: 40_000_000_000 }], error: null,
    },
    javaRuntime: {
      version: "1.8.0_412", vendor: "BiSheng", home: "/usr/lib/jvm/java-8",
      virtualMachine: "OpenJDK 64-Bit Server VM", inputArguments: "-Xms256m -Xmx1024m", error: null,
    },
    commands: [
      { comment: "# 查看操作系统信息", command: "cat /etc/os-release" },
      { comment: "# 查看 Java 运行版本", command: "java -version" },
    ],
    ...overrides,
  };
}

function renderPage() {
  return render(
    <MemoryRouter initialEntries={["/server/environment"]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
      <HostEnvironmentPage csrfToken="csrf" />
    </MemoryRouter>,
  );
}

describe("HostEnvironmentPage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("renders a sparse center sample with unknown measurements instead of zero values or a crash", async () => {
    const value = nodeHostEnvironment({ nodeId: "node-a", collectedAt: "2026-11-11T00:00:00Z",
      system: { hostname: "server-a", ipAddresses: null }, hardware: { disks: null }, javaRuntime: { version: "1.8.0" } }, "node-a");
    const read = async () => value;
    render(<HostEnvironmentPage csrfToken="" source={{ load: read, refresh: read }} showTabs={false} showJvmArguments={false} />);
    expect(await screen.findByText("server-a")).toBeInTheDocument();
    expect(screen.getByText("物理内存").closest(".environment-fact")).toHaveTextContent("-");
    expect(screen.queryByText("0 B", { exact: true })).not.toBeInTheDocument();
    expect(screen.getByText("未采集到磁盘信息")).toBeInTheDocument();
  });

  it("isolates injected target changes from late responses and never invokes legacy endpoints", async () => {
    const legacy = vi.spyOn(api, "hostEnvironment");
    const legacyRefresh = vi.spyOn(api, "refreshHostEnvironment");
    let finishA!: (value: HostEnvironment) => void;
    const sourceA = { load: () => new Promise<HostEnvironment>(resolve => { finishA = resolve; }), refresh: async () => environment() };
    const sourceB = { load: async () => environment({ system: { ...environment().system, hostname: "target-B" } }), refresh: async () => environment() };
    const page = render(<HostEnvironmentPage csrfToken="" source={sourceA} showTabs={false} showJvmArguments={false} />);
    page.rerender(<HostEnvironmentPage csrfToken="" source={sourceB} showTabs={false} showJvmArguments={false} />);
    expect(await screen.findByText("target-B")).toBeInTheDocument();
    await act(async () => finishA(environment({ system: { ...environment().system, hostname: "late-A" } })));
    expect(screen.queryByText("late-A")).not.toBeInTheDocument();
    expect(legacy).not.toHaveBeenCalled(); expect(legacyRefresh).not.toHaveBeenCalled();
    expect(screen.queryByText("启动参数")).not.toBeInTheDocument();
  });

  it("shows full system hardware storage and java without collection commands", async () => {
    vi.spyOn(api, "hostEnvironment").mockResolvedValue(environment());
    renderPage();

    expect(await screen.findByText("openEuler")).toBeInTheDocument();
    expect(screen.getByText("aarch64")).toBeInTheDocument();
    expect(screen.getByText("Kunpeng-920")).toBeInTheDocument();
    expect(screen.getByText("8 核")).toBeInTheDocument();
    expect(screen.getByText("1.8.0_412")).toBeInTheDocument();
    expect(screen.queryByText("cat /etc/os-release")).not.toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "采集命令" })).not.toBeInTheDocument();
    expect(screen.getByText(/上次采集时间/)).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "存储空间" })).toBeInTheDocument();
    expect(screen.getByText("系统根目录 /")).toBeInTheDocument();
    expect(screen.getByRole("tab", { name: "主机环境" })).toHaveAttribute("aria-selected", "true");
  });

  it("keeps successful sections when hardware collection fails", async () => {
    vi.spyOn(api, "hostEnvironment").mockResolvedValue(environment({
      hardware: { cpuModel: null, cpuCores: 0, memoryTotalBytes: 0, disks: [], error: "硬件信息读取失败" },
    }));
    renderPage();

    expect(await screen.findByText("硬件信息读取失败")).toBeInTheDocument();
    expect(screen.getByText("openEuler")).toBeInTheDocument();
    expect(screen.getByText("1.8.0_412")).toBeInTheDocument();
  });

  it("clears stale content while refreshing and renders the new snapshot", async () => {
    vi.spyOn(api, "hostEnvironment").mockResolvedValue(environment());
    let resolveRefresh: (value: HostEnvironment) => void = () => undefined;
    vi.spyOn(api, "refreshHostEnvironment").mockImplementation(() => new Promise((resolve) => { resolveRefresh = resolve; }));
    const user = userEvent.setup();
    renderPage();

    expect(await screen.findByText("hr3")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "重新识别主机环境" }));
    expect(screen.queryByText("hr3")).not.toBeInTheDocument();
    expect(screen.getByText("正在识别主机环境")).toBeInTheDocument();

    resolveRefresh(environment({ system: { ...environment().system, hostname: "hr3-new" } }));
    expect(await screen.findByText("hr3-new")).toBeInTheDocument();
    await waitFor(() => expect(api.refreshHostEnvironment).toHaveBeenCalledWith("csrf"));
  });

  it("copies the environment summary when the secure clipboard api is unavailable", async () => {
    vi.spyOn(api, "hostEnvironment").mockResolvedValue(environment());
    const executeCopy = vi.fn(() => true);
    Object.defineProperty(document, "execCommand", { configurable: true, value: executeCopy });
    const user = userEvent.setup();
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: undefined });
    renderPage();

    await screen.findByText("hr3");
    await user.click(screen.getByRole("button", { name: "复制环境摘要" }));

    expect(executeCopy).toHaveBeenCalledWith("copy");
    expect(screen.getByRole("button", { name: "已复制" })).toBeInTheDocument();
  });

  it("shows zero remaining space as a measured value and uses the same decimal units as resource status", async () => {
    vi.spyOn(api, "hostEnvironment").mockResolvedValue(environment({ hardware: {
      ...environment().hardware,
      disks: [{ device: "/dev/vda1", mountPoint: "/", totalBytes: 100_000_000_000, usableBytes: 0 }],
    } }));
    renderPage();
    expect(await screen.findByText("0 B")).toBeInTheDocument();
    expect(screen.getByText("100 GB")).toBeInTheDocument();
    expect(screen.getByText("32 GB")).toBeInTheDocument();
  });

  it("reports clipboard rejection without claiming the summary was copied", async () => {
    vi.spyOn(api, "hostEnvironment").mockResolvedValue(environment());
    const user = userEvent.setup();
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText: vi.fn().mockRejectedValue(new Error("denied")) } });
    renderPage();
    await screen.findByText("hr3");
    await user.click(screen.getByRole("button", { name: "复制环境摘要" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("复制失败，请重试");
    expect(screen.queryByRole("button", { name: "已复制" })).not.toBeInTheDocument();
  });
});
