import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { api } from "../api/client";
import { DatabaseBackupPage } from "./DatabaseBackupPage";

vi.mock("../api/client", async () => {
  const actual = await vi.importActual<typeof import("../api/client")>("../api/client");
  return { ...actual, api: { ...actual.api, databaseBackup: vi.fn(), startSchemaBackup: vi.fn(),
    startTableBackup: vi.fn(), saveDatabaseBackupSchedule: vi.fn(), deleteDatabaseBackup: vi.fn(),
    restoreTableBackup: vi.fn(), downloadDatabaseBackup: vi.fn(), downloadDatabaseBackupLog: vi.fn() } };
});

const view = { available: true, configured: true, running: false, unavailableReason: null,
  database: "HR3", schema: "HR3", databaseHost: "127.0.0.1", databasePort: 5236,
  databaseUsername: "HR3", polledAt: "2026-09-27T10:00:00Z",
  settings: { verified: true, host: "10.0.0.8", sshPort: 22, username: "dmdba", dexpPath: "/dm/bin/dexp",
    remoteDirectory: "/home/dmdba/bak", localDirectory: "/home/hr-toolkit/backups", verifiedAt: "2026-09-27T09:00:00Z",
    scheduleEnabled: false, cycle: "DAILY", weekday: 1, hour: 0, retentionCopies: 7, retentionDays: 30,
    fileVersion: "", nextRunAt: null, lastRunAt: null }, activeJob: null,
  records: [{ id: "r1", kind: "SCHEMA_MANUAL", status: "SUCCEEDED", fileName: "hr3.dmp",
    filePath: "/backup/hr3.dmp", logPath: "/backup/hr3.log", sizeBytes: 2048, startedAt: "2026-09-27T09:00:00Z",
    finishedAt: "2026-09-27T09:01:00Z", message: "数据库备份完成", command: "dexp ..." }] };

test("renders four practical backup work areas and starts schema backup", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.startSchemaBackup).mockResolvedValue(view);
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);
  expect(await screen.findByRole("heading", { name: "数据库备份" })).toBeInTheDocument();
  expect(screen.getByRole("tab", { name: "模式备份" })).toBeInTheDocument();
  expect(screen.getByRole("tab", { name: "自动备份" })).toBeInTheDocument();
  expect(screen.getByRole("tab", { name: "单表备份" })).toBeInTheDocument();
  expect(screen.getByRole("tab", { name: "备份记录" })).toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "开始备份" }));
  expect(api.startSchemaBackup).toHaveBeenCalledWith({ databaseHost: "127.0.0.1", databasePort: 5236,
    databaseUsername: "HR3", databasePassword: "", schema: "HR3", fileName: "",
    localDirectory: "/home/hr-toolkit/backups", remoteDirectory: "/home/dmdba/bak", fileVersion: "" },
  "csrf", "window", "unlock");
});

test("shows native output while a backup is still running", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue({ ...view, running: true, activeJob: {
    id: "live", kind: "SCHEMA_AUTO", status: "RUNNING", message: "正在远端导出",
    startedAt: view.polledAt, finishedAt: null, stages: [], log: "正在导出模式 HR3\n已导出表 A01",
  } } as never);
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);
  expect(await screen.findByText("执行日志")).toBeInTheDocument();
  expect(screen.getByText(/已导出表 A01/)).toBeInTheDocument();
  await userEvent.setup().click(screen.getByRole("tab", { name: "自动备份" }));
  expect(screen.getByText(/已导出表 A01/)).toBeInTheDocument();
});

test("keeps history and logs but disables file actions after backup retention cleanup", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue({ ...view, records: [{ ...view.records[0], fileAvailable: false }] } as never);
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);
  await userEvent.setup().click(await screen.findByRole("tab", { name: "备份记录" }));
  expect(screen.getByRole("button", { name: "下载 hr3.dmp" })).toBeDisabled();
  expect(screen.getByRole("button", { name: "删除 hr3.dmp" })).toBeDisabled();
  expect(screen.getByRole("button", { name: "下载 hr3.dmp 日志" })).toBeEnabled();
  expect(screen.getByText("备份文件不可用")).toBeInTheDocument();
});

test("opens a backup detail drawer with paths command and the original log", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.downloadDatabaseBackupLog).mockResolvedValue(new Blob(["成功终止导出过程"], { type: "text/plain" }));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);

  await user.click(await screen.findByRole("tab", { name: "备份记录" }));
  await user.click(screen.getByRole("button", { name: "查看 hr3.dmp 详情" }));

  expect(await screen.findByRole("dialog", { name: "备份详情" })).toBeInTheDocument();
  expect(screen.getByText("/backup/hr3.dmp")).toBeInTheDocument();
  expect(screen.getByText("dexp ...")).toBeInTheDocument();
  expect(await screen.findByText("成功终止导出过程")).toBeInTheDocument();
  expect(api.downloadDatabaseBackupLog).toHaveBeenCalledWith("r1", "csrf", "window", "unlock");
});

test("shows a distinct error when the backup log cannot be loaded", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.downloadDatabaseBackupLog).mockRejectedValue(new Error("数据库配置已变化，请在设置中重新验证"));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);

  await user.click(await screen.findByRole("tab", { name: "备份记录" }));
  await user.click(screen.getByRole("button", { name: "查看 hr3.dmp 详情" }));

  expect(await screen.findByRole("alert")).toHaveTextContent("日志读取失败：数据库配置已变化，请在设置中重新验证");
  expect(screen.queryByText("数据库配置已变化，请在设置中重新验证", { selector: "pre" })).not.toBeInTheDocument();
});

test("reports a failed backup download instead of leaving an unhandled rejection", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.downloadDatabaseBackup).mockRejectedValue(new Error("备份文件不存在"));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);

  await user.click(await screen.findByRole("tab", { name: "备份记录" }));
  await user.click(screen.getByRole("button", { name: "下载 hr3.dmp" }));

  expect(await screen.findByRole("alert")).toHaveTextContent("备份文件不存在");
});
