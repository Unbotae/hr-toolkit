import { fireEvent, render, screen } from "@testing-library/react";
import { beforeEach, expect, test, vi } from "vitest";
import { api } from "../api/client";
import { SettingsPage } from "./SettingsPage";

vi.mock("../api/client", async () => {
  const actual = await vi.importActual<typeof import("../api/client")>("../api/client");
  return { ...actual, api: { ...actual.api, databaseBackup: vi.fn(), packageUpgrade: vi.fn(),
    verifyDatabaseBackup: vi.fn(), platformSettings: vi.fn(), configurationDrift: vi.fn(),
    checkConfigurationDrift: vi.fn(), revalidateConfiguration: vi.fn(), saveResourceThresholds: vi.fn(),
    saveRetentionSettings: vi.fn(), initializationDraft: vi.fn(), initializationVerify: vi.fn() } };
});

beforeEach(() => {
  vi.mocked(api.initializationDraft).mockRejectedValue(new Error("初始化详情不可用"));
  vi.mocked(api.databaseBackup).mockResolvedValue({ available: false, configured: false, running: false,
    unavailableReason: "请先验证数据库服务器 SSH 和备份目录", database: "HR3", schema: "HR3",
    databaseHost: "127.0.0.1", databasePort: 5236, databaseUsername: "HR3", polledAt: "now",
    settings: { verified: false, host: "10.0.0.8", sshPort: 22, username: "dmdba", dexpPath: "/dm/bin/dexp",
      remoteDirectory: "/home/dmdba/bak", localDirectory: "/home/hr-toolkit/backups", verifiedAt: null,
      scheduleEnabled: false, cycle: "DAILY", weekday: 1, hour: 0, retentionCopies: 7, retentionDays: 30,
      fileVersion: "", nextRunAt: null, lastRunAt: null }, activeJob: null, records: [] });
  vi.mocked(api.packageUpgrade).mockResolvedValue({ packages: {} as never, activeJob: null, records: [],
    interfaceSettings: { enabled: false, verified: false, jarPath: "", configPath: "", startCommand: "",
      port: null, healthUrl: "" }, polledAt: "now" });
  vi.mocked(api.platformSettings).mockResolvedValue({
    thresholds: { cpuReminder: 80, cpuWarning: 95, memoryReminder: 80, memoryWarning: 95,
      diskReminder: 80, diskWarning: 90 },
    retention: { executionRecordDays: 180, notificationDays: 180 },
  });
  vi.mocked(api.configurationDrift).mockResolvedValue({ status: "CHANGED", checkedAt: "2026-09-27T12:00:00Z",
    applicationConfigPath: "/app/hr3/config/application.yml", components: [
      { key: "DATABASE", label: "数据库", status: "CHANGED", message: "数据库连接配置已变化",
        savedSummary: "DM · 127.0.0.1:5236 / HR3 / HR3", currentSummary: "DM · 127.0.0.1:5237 / HR3 / HR3" },
      { key: "REDIS", label: "Redis", status: "MATCHED", message: "与已验证配置一致",
        savedSummary: "127.0.0.1:6379 / DB 2", currentSummary: "127.0.0.1:6379 / DB 2" },
      { key: "LOGS", label: "应用日志", status: "MATCHED", message: "与已验证配置一致",
        savedSummary: "/app/hr3/logs", currentSummary: "/app/hr3/logs" },
    ] });
});

test("shows component-level configuration drift without exposing secrets", async () => {
  render(<SettingsPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);

  expect(await screen.findByText("/app/hr3/config/application.yml")).toBeInTheDocument();
  expect(screen.getByText("数据库连接配置已变化")).toBeInTheDocument();
  expect(screen.getByText("DM · 127.0.0.1:5237 / HR3 / HR3")).toBeInTheDocument();
  expect(document.body.textContent).not.toContain("db-pass");
});

test("keeps resource thresholds and retention in dedicated settings sections", async () => {
  render(<SettingsPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);
  await screen.findByText("/app/hr3/config/application.yml");

  fireEvent.click(screen.getByRole("button", { name: "资源阈值" }));
  expect(screen.getByLabelText("CPU 提醒阈值")).toHaveValue(80);
  expect(screen.getByLabelText("磁盘警告阈值")).toHaveValue(90);

  fireEvent.click(screen.getByRole("button", { name: "记录保留" }));
  expect(screen.getByLabelText("执行记录保留天数")).toHaveValue(180);
  expect(screen.getByLabelText("提醒记录保留天数")).toHaveValue(180);
});

test("keeps the server password transient in database backup settings", async () => {
  render(<SettingsPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);
  await screen.findByText("/app/hr3/config/application.yml");
  fireEvent.click(screen.getByRole("button", { name: "数据库备份" }));
  expect(await screen.findByLabelText("SSH 密码")).toHaveValue("");
  expect(screen.getByText("密码仅用于本次验证，不保存")).toBeInTheDocument();
});

test("offers a bounded startup timeout for slow interface packages", async () => {
  render(<SettingsPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);
  await screen.findByText("/app/hr3/config/application.yml");
  fireEvent.click(screen.getByRole("button", { name: "接口包" }));
  const timeout = await screen.findByLabelText("启动等待时间（秒）");
  expect(timeout).toHaveValue(600);
  expect(timeout).toBeDisabled();
  fireEvent.click(screen.getByLabelText("启用接口包升级"));
  expect(timeout).toBeEnabled();
  expect(timeout).toHaveAttribute("min", "30");
  expect(timeout).toHaveAttribute("max", "1800");
});

test("verifies the database host from the original settings under the node grant", async () => {
  const view = await api.databaseBackup();
  vi.mocked(api.databaseBackup).mockClear();
  vi.mocked(api.packageUpgrade).mockClear();
  vi.mocked(api.verifyDatabaseBackup).mockResolvedValue({ ...view, settings: { ...view.settings, verified: true } });
  render(<SettingsPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" nodeScoped />);

  const fingerprint = await screen.findByLabelText("SSH 主机指纹");
  expect(api.databaseBackup).toHaveBeenCalledWith("window", "unlock");
  expect(api.packageUpgrade).not.toHaveBeenCalled();
  const pin = "SHA256:9N8/RNaOSf6pNZMk2SaVsuHVwY8JQFGUl8qZTy1B46k";
  fireEvent.change(fingerprint, { target: { value: pin } });
  fireEvent.change(screen.getByLabelText("SSH 密码"), { target: { value: "test-only" } });
  fireEvent.click(screen.getByRole("button", { name: "验证并保存" }));

  expect(await screen.findByText("数据库备份环境验证通过")).toBeInTheDocument();
  expect(api.verifyDatabaseBackup).toHaveBeenCalledWith(expect.objectContaining({ sshHostFingerprint: pin,
    host: "10.0.0.8", username: "dmdba", password: "test-only", dexpPath: "/dm/bin/dexp" }), "csrf", "window", "unlock");
  expect(screen.getByLabelText("SSH 密码")).toHaveValue("");
});

test("revalidates a skipped node database separately from backup SSH", async () => {
  const draft = {
    state: "READY", bindingVerified: true,
    project: { applicationName: "HR2", middlewareType: "TOMCAT", databaseType: "DM", redisEnabled: false, interfaceEnabled: false },
    applicationConfig: { path: "/app/hr2/application.yml", databaseHost: "127.0.0.1", databasePort: 5236, databaseUsername: "HR2" },
    paths: { uploadDirectory: "", backupDirectory: "", packageDirectory: "", injectionDirectory: "" },
  } as const;
  const module = { key: "DATABASE", label: "数据库", detail: null, verifiedAt: null, features: [] } as const;
  const databaseModule = { ...module, features: [] };
  vi.mocked(api.initializationDraft).mockResolvedValue({ ...draft,
    modules: [{ ...databaseModule, status: "SKIPPED", message: "已跳过此模块" }] });
  vi.mocked(api.initializationVerify).mockResolvedValue({ ...draft,
    modules: [{ ...databaseModule, status: "PASSED", message: "数据库连接已验证" }] });
  const changed = vi.fn();
  render(<SettingsPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" nodeScoped onCapabilitiesChanged={changed} />);

  expect(await screen.findByText("业务数据库已跳过")).toBeInTheDocument();
  fireEvent.click(screen.getByRole("button", { name: "验证业务数据库" }));
  expect(await screen.findByText("业务数据库已验证")).toBeInTheDocument();
  expect(api.initializationVerify).toHaveBeenCalledWith("DATABASE", {}, "csrf", true, "window", "unlock");
  expect(changed).toHaveBeenCalled();
});
