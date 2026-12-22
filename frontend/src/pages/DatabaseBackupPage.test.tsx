import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, expect, test, vi } from "vitest";
import * as scope from "../api/workspace-scope";
import { api } from "../api/client";
import { DatabaseBackupPage } from "./DatabaseBackupPage";

vi.mock("../api/client", async () => {
  const actual = await vi.importActual<typeof import("../api/client")>("../api/client");
  return { ...actual, api: { ...actual.api, databaseBackup: vi.fn(), startSchemaBackup: vi.fn(),
    startTableBackup: vi.fn(), databaseBackupSchedule: vi.fn(), scheduledBackupHistory: vi.fn(), saveDatabaseBackupSchedule: vi.fn(), deleteDatabaseBackup: vi.fn(),
    restoreTableBackup: vi.fn(), downloadDatabaseBackup: vi.fn(), downloadDatabaseBackupLog: vi.fn(), downloadScheduledBackupFile: vi.fn() } };
});

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(api.scheduledBackupHistory).mockResolvedValue({ records: [], limited: false, activeMarker: false });
  vi.mocked(api.downloadScheduledBackupFile).mockResolvedValue(new Blob(["日志"]));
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
    finishedAt: "2026-09-27T09:01:00Z", message: "数据库备份完成", command: "dexp ...", fileAvailable: true }] };

test("shows database-side backup records and their IDs alongside manual records", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.scheduledBackupHistory).mockResolvedValue({ limited: false, activeMarker: true, records: [
    { ...view.records[0], id: "automatic-id", kind: "SCHEMA_AUTO", fileName: "automatic.dmp", filePath: "", logPath: "" },
  ] });
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="grant" windowId="window" nodeScoped />);
  const details = await screen.findByRole("button", { name: "查看 automatic.dmp 详情" });
  expect(screen.getByText("数据库服务器上的自动备份正在执行或等待核查")).toBeVisible();
  expect(screen.getByRole("button", { name: "下载 hr3.dmp" })).toBeVisible();
  expect(screen.queryByRole("button", { name: "删除 automatic.dmp" })).toBeNull();
  await user.click(screen.getByRole("button", { name: "下载 automatic.dmp" }));
  expect(await screen.findByText("备份文件大小不一致，请刷新记录后重试")).toBeVisible();
  expect(api.downloadScheduledBackupFile).toHaveBeenCalledWith("automatic-id", false, "csrf", "window", "grant", expect.any(AbortSignal), expect.any(Function));
  await user.click(details);
  expect(screen.getByText("automatic-id")).toBeVisible();
});

test("opens the original history under the node grant and releases an interrupted download for retry", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue({ ...view, available: false });
  let interrupt!: (reason: Error) => void;
  vi.mocked(api.downloadDatabaseBackup).mockImplementation(() => new Promise((_, reject) => { interrupt = reject; }));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="grant" windowId="window" nodeScoped />);
  const button = await screen.findByRole("button", { name: "下载 hr3.dmp" });
  expect(api.databaseBackup).toHaveBeenCalledWith("window", "grant");
  expect(screen.getByRole("tab", { name: "备份记录" })).toHaveAttribute("aria-selected", "true");
  expect(screen.queryByRole("tab", { name: "模式备份" })).toBeNull();
  expect(screen.queryByRole("button", { name: "删除 hr3.dmp" })).toBeNull();
  await user.click(button);
  expect(screen.getByRole("status")).toHaveTextContent("正在连接下载服务");
  expect(screen.getByText(/请等待浏览器开始下载/)).toBeVisible();
  expect(button).toBeDisabled();
  await act(async () => interrupt(new TypeError("Failed to fetch")));
  expect(screen.getByRole("alert")).toHaveTextContent("下载中断，请重试");
  expect(button).toBeEnabled();
  await user.click(button);
  expect(api.downloadDatabaseBackup).toHaveBeenCalledTimes(2);
});

test("uses the original manual backup form on a configured node", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.startSchemaBackup).mockResolvedValue(view);
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="grant" windowId="window" nodeScoped />);
  await user.click(await screen.findByRole("tab", { name: "模式备份" }));
  expect(screen.getByRole("tab", { name: "单表备份" })).toBeVisible();
  expect(screen.getByRole("tab", { name: "自动备份" })).toBeVisible();
  await user.click(screen.getByRole("button", { name: "开始备份" }));
  expect(api.startSchemaBackup).toHaveBeenCalledWith(expect.objectContaining({ schema: "HR3" }), "csrf", "window", "grant");
});

test("reads and saves the automatic schedule from the selected node", async () => {
  const published = { ...view, settings: { ...view.settings, scheduleEnabled: true, hour: 9 } };
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.databaseBackupSchedule).mockResolvedValue(published);
  vi.mocked(api.saveDatabaseBackupSchedule).mockImplementation(async ({ publicationId }) =>
    ({ ...view, settings: { ...view.settings, schedulePublicationId: publicationId, scheduleConsistent: true } }));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="grant" windowId="window" nodeScoped />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  const toggle = await screen.findByRole("switch", { name: "自动备份计划" });
  await waitFor(() => expect(toggle).toBeChecked());
  expect(api.databaseBackupSchedule).toHaveBeenCalledWith("window", "grant");
  await user.click(toggle);
  await user.click(screen.getByRole("button", { name: "保存计划" }));
  expect(api.saveDatabaseBackupSchedule).toHaveBeenCalledWith(expect.objectContaining({ enabled: false, hour: 9 }),
    "csrf", "window", "grant");
  expect(await screen.findByText("已停止")).toBeInTheDocument();
});

test("shows a lost save as unconfirmed until the database returns its publication ID", async () => {
  const previous = { ...view, settings: { ...view.settings, scheduleEnabled: false, schedulePublicationId: null } };
  vi.mocked(api.databaseBackup).mockResolvedValue(previous);
  vi.mocked(api.databaseBackupSchedule).mockResolvedValue(previous);
  vi.mocked(api.saveDatabaseBackupSchedule).mockRejectedValue(new TypeError("响应连接已中断"));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="grant" windowId="window" nodeScoped />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  const toggle = screen.getByRole("switch", { name: "自动备份计划" });
  await waitFor(() => expect(toggle).toBeEnabled());
  await user.click(toggle);
  await user.click(screen.getByRole("button", { name: "保存计划" }));
  await screen.findByText("未确认");
  const submitted = vi.mocked(api.saveDatabaseBackupSchedule).mock.calls[0][0] as { publicationId?: string };
  expect(submitted.publicationId).toMatch(/^[0-9a-f]{32}$/);

  const refresh = screen.getByRole("button", { name: "刷新数据库备份状态" });
  await user.click(refresh);
  await waitFor(() => expect(api.databaseBackupSchedule).toHaveBeenCalledTimes(2));
  await waitFor(() => expect(toggle).toBeEnabled());
  expect(screen.getByText("未确认")).toBeInTheDocument();
  expect(screen.queryByText("计划已保存")).toBeNull();

  vi.mocked(api.databaseBackupSchedule).mockResolvedValue({
    ...previous, settings: { ...previous.settings, scheduleEnabled: true, schedulePublicationId: submitted.publicationId, scheduleConsistent: true },
  });
  await user.click(refresh);
  expect(await screen.findByText("已启用")).toBeInTheDocument();
  expect(screen.getByText("计划已保存")).toBeInTheDocument();
});

test("can stop the database schedule during backup review and displays its own time zone", async () => {
  const blocked = { ...view, available: false, running: true };
  const published = { ...blocked, settings: { ...view.settings, scheduleEnabled: true, scheduleTimezone: "Asia/Shanghai",
    nextRunAt: "2026-09-28T01:00:00Z", hour: 9, schedulePublicationId: "11111111111111111111111111111111", scheduleConsistent: true } };
  vi.mocked(api.databaseBackup).mockResolvedValue(blocked);
  vi.mocked(api.databaseBackupSchedule).mockResolvedValue(published);
  vi.mocked(api.saveDatabaseBackupSchedule).mockImplementation(async ({ publicationId }) => ({
    ...blocked, settings: { ...published.settings, scheduleEnabled: false, nextRunAt: null, schedulePublicationId: publicationId },
  }));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="grant" windowId="window" nodeScoped />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  const toggle = await screen.findByRole("switch", { name: "自动备份计划" });
  await waitFor(() => expect(toggle).toBeEnabled());
  expect(screen.getByText(/09:00:00.*Asia\/Shanghai/)).toBeVisible();
  expect(screen.getByLabelText("周期")).toBeDisabled();
  await user.click(toggle);
  await user.click(screen.getByRole("button", { name: "保存计划" }));
  expect(api.saveDatabaseBackupSchedule).toHaveBeenCalledWith(expect.objectContaining({
    enabled: false, previousPublicationId: published.settings.schedulePublicationId,
  }), "csrf", "window", "grant");
  expect(await screen.findByText("已停止")).toBeInTheDocument();
  expect(toggle).toBeDisabled();
});

test("only offers a stop when the published schedule belongs to the previous database", async () => {
  const published = { ...view, settings: { ...view.settings, scheduleEnabled: true,
    scheduleBindingChanged: true, scheduleDatabase: "原库/HR3", scheduleConsistent: true } };
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.databaseBackupSchedule).mockResolvedValue(published);
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="grant" windowId="window" nodeScoped />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  const toggle = await screen.findByRole("switch", { name: "自动备份计划" });
  await waitFor(() => expect(toggle).toBeEnabled());
  expect(screen.getByText(/原库\/HR3/)).toBeVisible();
  expect(screen.getByLabelText("周期")).toBeDisabled();
  await user.click(toggle);
  expect(screen.getByRole("button", { name: "保存计划" })).toBeEnabled();
});

test("allows confirmation of a stopped plan before changing an unresolved binding", async () => {
  const published = { ...view, settings: { ...view.settings, scheduleBindingChanged: true,
    scheduleDatabase: "原库/HR3", scheduleStopPending: true, scheduleConsistent: true } };
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.databaseBackupSchedule).mockResolvedValue(published);
  vi.mocked(api.saveDatabaseBackupSchedule).mockImplementation(async ({ publicationId }) =>
    ({ ...published, settings: { ...published.settings, scheduleStopPending: false, schedulePublicationId: publicationId } }));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="grant" windowId="window" nodeScoped />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  const confirm = screen.getByRole("button", { name: "保存计划" });
  await waitFor(() => expect(confirm).toBeEnabled());
  expect(screen.getByRole("switch", { name: "自动备份计划" })).toBeDisabled();
  await user.click(confirm);
  expect(api.saveDatabaseBackupSchedule).toHaveBeenCalledWith(expect.objectContaining({ enabled: false }), "csrf", "window", "grant");
  await waitFor(() => expect(confirm).toBeDisabled());
});

test("drops the draft when refresh reads a different backup destination", async () => {
  const oldTarget = { ...view, settings: { ...view.settings, scheduleTargetId: "old-target" } };
  vi.mocked(api.databaseBackup).mockResolvedValue(oldTarget);
  vi.mocked(api.databaseBackupSchedule).mockResolvedValue(oldTarget);
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="grant" windowId="window" nodeScoped />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  const toggle = screen.getByRole("switch", { name: "自动备份计划" });
  await waitFor(() => expect(toggle).toBeEnabled());
  await user.click(toggle);
  expect(toggle).toBeChecked();
  vi.mocked(api.databaseBackupSchedule).mockResolvedValue({
    ...oldTarget, settings: { ...oldTarget.settings, scheduleTargetId: "new-target", hour: 4 },
  });
  await user.click(screen.getByRole("button", { name: "刷新数据库备份状态" }));
  await waitFor(() => expect(toggle).not.toBeChecked());
  expect(screen.getByRole("button", { name: "保存计划" })).toBeDisabled();
});

test.each([false, true])("keeps the inline header badge on the saved state until an explicit save: enabled=%s", async (enabled) => {
  const initial = { ...view, settings: { ...view.settings, scheduleEnabled: enabled } };
  const saved = { ...view, settings: { ...view.settings, scheduleEnabled: !enabled } };
  let finishSave!: (value: Awaited<ReturnType<typeof api.saveDatabaseBackupSchedule>>) => void;
  vi.mocked(api.databaseBackup).mockReset().mockResolvedValue(initial);
  vi.mocked(api.saveDatabaseBackupSchedule).mockReset().mockImplementationOnce(() => new Promise((resolve) => { finishSave = resolve; }));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  const title = screen.getByRole("heading", { name: "自动模式备份" });
  const header = title.closest("header")!;
  const badge = title.nextElementSibling!;
  const toggle = within(header).getByRole("switch", { name: "自动备份计划" }) as HTMLInputElement;
  expect(title.parentElement).toHaveClass("schedule-heading");
  expect(badge).toHaveClass("schedule-saved-state", enabled ? "is-enabled" : "is-stopped");
  expect(badge).toHaveTextContent(enabled ? "已启用" : "已停止");
  expect(within(header).getByText("启用")).toBeVisible();
  expect(toggle.closest("label")).toHaveClass("schedule-switch-control");
  expect(title.parentElement).not.toContainElement(toggle);
  expect(toggle.checked).toBe(enabled);

  await user.click(toggle);
  expect(toggle.checked).toBe(!enabled);
  expect(badge).toHaveTextContent(enabled ? "已启用" : "已停止");
  expect(screen.getByText("有未保存修改")).toBeInTheDocument();
  expect(api.saveDatabaseBackupSchedule).not.toHaveBeenCalled();
  await user.click(screen.getByRole("button", { name: "保存计划" }));
  expect(toggle).toBeDisabled();
  expect(badge).toHaveTextContent(enabled ? "已启用" : "已停止");
  await act(async () => finishSave(saved));
  expect(badge).toHaveTextContent(enabled ? "已停止" : "已启用");
  expect(badge).toHaveClass(enabled ? "is-stopped" : "is-enabled");
  expect(toggle).toBeEnabled();
  expect(screen.getByText("计划已保存")).toBeInTheDocument();
  expect(screen.queryByText("有未保存修改")).not.toBeInTheDocument();
  expect(api.saveDatabaseBackupSchedule).toHaveBeenCalledTimes(1);
  expect(api.saveDatabaseBackupSchedule).toHaveBeenCalledWith(expect.objectContaining({ enabled: !enabled }), "csrf", "window", "unlock");
});

test("separates the saved schedule state from unsaved edits across refresh and failed saves", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  vi.mocked(api.saveDatabaseBackupSchedule).mockRejectedValueOnce(new Error("保存失败"))
    .mockResolvedValueOnce({ ...view, settings: { ...view.settings, scheduleEnabled: true, hour: 9 } });
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  expect(screen.getByText("已停止")).toBeInTheDocument();
  const toggle = screen.getByRole("switch", { name: "自动备份计划" });
  expect(toggle).not.toBeChecked();
  await user.click(toggle);
  await user.selectOptions(screen.getByLabelText("执行时间"), "9");
  expect(screen.getByText("已停止")).toBeInTheDocument();
  expect(screen.getByText("有未保存修改")).toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "刷新数据库备份状态" }));
  expect(toggle).toBeChecked();
  expect(screen.getByLabelText("执行时间")).toHaveValue("9");
  await user.click(screen.getByRole("button", { name: "保存计划" }));
  expect(await screen.findByRole("alert")).toHaveTextContent("保存失败");
  expect(screen.getByText("已停止")).toBeInTheDocument();
  expect(screen.getByText("有未保存修改")).toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "保存计划" }));
  expect(await screen.findByText("已启用")).toBeInTheDocument();
  expect(screen.queryByText("有未保存修改")).not.toBeInTheDocument();
  expect(api.saveDatabaseBackupSchedule).toHaveBeenLastCalledWith(expect.objectContaining({ enabled: true, hour: 9 }), "csrf", "window", "unlock");
  await user.click(toggle);
  expect(screen.getByText("已启用")).toBeInTheDocument();
  vi.mocked(api.saveDatabaseBackupSchedule).mockResolvedValueOnce({ ...view, settings: { ...view.settings, hour: 9 } });
  await user.click(screen.getByRole("button", { name: "保存计划" }));
  await waitFor(() => expect(screen.queryByText("有未保存修改")).not.toBeInTheDocument());
  expect(screen.getByText("已停止")).toBeInTheDocument();
});

test.each(["resolve", "reject"] as const)("ignores a pre-save GET that finishes with %s after schedule save", async (outcome) => {
  let resolveRead!: (value: Awaited<ReturnType<typeof api.databaseBackup>>) => void;
  let rejectRead!: (reason: Error) => void;
  const saved = { ...view, settings: { ...view.settings, scheduleEnabled: true, hour: 9 } };
  vi.mocked(api.databaseBackup).mockReset().mockResolvedValueOnce(view).mockImplementationOnce(() => new Promise((resolve, reject) => {
    resolveRead = resolve; rejectRead = reject;
  })).mockResolvedValue(saved);
  vi.mocked(api.saveDatabaseBackupSchedule).mockReset().mockResolvedValue(saved);
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window" />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  await user.click(screen.getByRole("switch", { name: "自动备份计划" }));
  await user.selectOptions(screen.getByLabelText("执行时间"), "9");
  await user.click(screen.getByRole("button", { name: "刷新数据库备份状态" }));
  await user.click(screen.getByRole("button", { name: "保存计划" }));
  expect(await screen.findByText("已启用")).toBeInTheDocument();
  await act(async () => {
    if (outcome === "resolve") resolveRead(view);
    else rejectRead(new Error("旧请求读取失败"));
  });
  expect(screen.getByText("已启用")).toBeInTheDocument();
  expect(screen.getByRole("switch", { name: "自动备份计划" })).toBeChecked();
  expect(screen.getByLabelText("执行时间")).toHaveValue("9");
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  expect(screen.queryByText("有未保存修改")).not.toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "刷新数据库备份状态" }));
  expect(screen.getByText("已启用")).toBeInTheDocument();
});

test("does not start another state GET while saving a schedule", async () => {
  const saved = { ...view, settings: { ...view.settings, scheduleEnabled: true } };
  let finishSave!: (value: Awaited<ReturnType<typeof api.saveDatabaseBackupSchedule>>) => void;
  vi.mocked(api.databaseBackup).mockReset().mockResolvedValue(view);
  vi.mocked(api.saveDatabaseBackupSchedule).mockReset().mockImplementationOnce(() => new Promise((resolve) => { finishSave = resolve; }));
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked />);
  await user.click(await screen.findByRole("tab", { name: "自动备份" }));
  await user.click(screen.getByRole("switch", { name: "自动备份计划" }));
  await user.click(screen.getByRole("button", { name: "保存计划" }));
  await user.click(screen.getByRole("button", { name: "刷新数据库备份状态" }));
  expect(api.databaseBackup).toHaveBeenCalledTimes(1);
  await act(async () => finishSave(saved));
  expect(await screen.findByText("已启用")).toBeInTheDocument();
});

test("shows automatic results and only counts confirmed existing backup files on the automatic tab", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue({ ...view, records: [
    { ...view.records[0], id: "deleted", fileName: "deleted.dmp", fileAvailable: false },
    { ...view.records[0], id: "unknown", fileName: "unknown.dmp", fileAvailable: undefined },
    { ...view.records[0], id: "failed", fileName: "failed.dmp", status: "FAILED", fileAvailable: false },
    view.records[0],
  ] });
  render(<DatabaseBackupPage csrfToken="csrf" />);
  await userEvent.click(await screen.findByRole("tab", { name: "自动备份" }));
  expect(await screen.findByText("当前备份总数 1 份")).toBeInTheDocument();
  expect(screen.getByText("上次自动备份")).toBeInTheDocument();
  expect(screen.getByText("下次执行")).toBeInTheDocument();
  expect(screen.getByRole("button", { name: "下载 hr3.dmp" })).toBeEnabled();
  expect(screen.queryByText("deleted.dmp")).not.toBeInTheDocument();
  expect(screen.queryByText("unknown.dmp")).not.toBeInTheDocument();
  expect(screen.queryByText("任务进度")).not.toBeInTheDocument();
});

test("keeps the last automatic result separate from newer manual and restore results", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue({ ...view, records: [
    { ...view.records[0], id: "restore", kind: "TABLE_RESTORE", fileName: "restore.dmp", finishedAt: "2026-09-27T12:01:00Z", message: "较新单表还原完成" },
    { ...view.records[0], id: "manual", kind: "SCHEMA_MANUAL", fileName: "manual.dmp", finishedAt: "2026-09-27T11:01:00Z", message: "较新手动备份完成" },
    { ...view.records[0], id: "auto", kind: "SCHEMA_AUTO", fileName: "auto.dmp", finishedAt: "2026-09-27T09:01:00Z", status: "FAILED", fileAvailable: false, message: "自动备份导出失败" },
  ] });
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" />);
  expect(await screen.findByRole("heading", { name: "任务进度" })).toBeInTheDocument();
  expect(screen.queryByRole("region", { name: "备份概况" })).not.toBeInTheDocument();
  await user.click(screen.getByRole("tab", { name: "自动备份" }));
  const automaticOverview = screen.getByRole("region", { name: "备份概况" });
  expect(within(automaticOverview).getByText("上次自动备份")).toBeInTheDocument();
  expect(within(automaticOverview).getByText("自动备份导出失败")).toBeInTheDocument();
  expect(within(automaticOverview).queryByText("较新单表还原完成", { exact: true })).not.toBeInTheDocument();
  expect(within(automaticOverview).getByText("当前备份总数 2 份")).toBeInTheDocument();
  expect(within(automaticOverview).getByRole("button", { name: "下载 manual.dmp" })).toBeInTheDocument();
  await user.click(screen.getByRole("tab", { name: "模式备份" }));
  expect(screen.getByRole("heading", { name: "任务进度" })).toBeInTheDocument();
  expect(screen.queryByRole("region", { name: "备份概况" })).not.toBeInTheDocument();
});

test("keeps the manual task panel visible before a backup starts", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  render(<DatabaseBackupPage csrfToken="csrf" />);
  const panel = await screen.findByRole("region", { name: "备份任务进度" });
  expect(within(panel).getByRole("heading", { name: "任务进度" })).toBeInTheDocument();
  expect(within(panel).getByText("开始备份后在此查看进度")).toBeInTheDocument();
  expect(screen.queryByText("现有备份")).not.toBeInTheDocument();
  expect(screen.queryByText("下次执行")).not.toBeInTheDocument();
});

test.each(["RUNNING", "SUCCEEDED", "FAILED"])("retains manual stages and native log when the task is %s", async (status) => {
  vi.mocked(api.databaseBackup).mockResolvedValue({ ...view, running: status === "RUNNING", activeJob: {
    id: "manual", kind: "SCHEMA_MANUAL", status, message: `手动任务 ${status}`,
    startedAt: view.polledAt, finishedAt: status === "RUNNING" ? null : view.polledAt,
    stages: [
      { key: "CHECK", label: "运行条件", status: "SUCCEEDED", message: "运行条件检查通过" },
      { key: "EXPORT", label: "远端导出", status, message: "原生导出状态" },
    ], log: "原生导出日志\nA01 导出记录",
  } } as never);
  const user = userEvent.setup();
  render(<DatabaseBackupPage csrfToken="csrf" unlocked />);
  const panel = await screen.findByRole("region", { name: "备份任务进度" });
  expect(within(panel).getByText(`手动任务 ${status}`)).toBeInTheDocument();
  expect(within(panel).getByText("运行条件检查通过")).toBeInTheDocument();
  expect(within(panel).getByText("原生导出状态").closest(".backup-stage")).toHaveClass(`is-${status.toLowerCase()}`);
  expect(within(panel).getByText(/A01 导出记录/).closest("details")).toHaveAttribute("open");
  await user.click(screen.getByRole("tab", { name: "自动备份" }));
  expect(screen.getByRole("region", { name: "备份概况" })).toBeInTheDocument();
  expect(screen.queryByRole("region", { name: "备份任务进度" })).not.toBeInTheDocument();
  await user.click(screen.getByRole("tab", { name: "模式备份" }));
  expect(within(screen.getByRole("region", { name: "备份任务进度" })).getByText(/A01 导出记录/)).toBeInTheDocument();
});

test("does not substitute a manual result when no automatic backup has completed", async () => {
  vi.mocked(api.databaseBackup).mockResolvedValue(view);
  render(<DatabaseBackupPage csrfToken="csrf" />);
  await userEvent.click(await screen.findByRole("tab", { name: "自动备份" }));
  const overview = screen.getByRole("region", { name: "备份概况" });
  expect(within(overview).getByText("上次自动备份")).toBeInTheDocument();
  expect(within(overview).getByText("暂无自动备份结果")).toBeInTheDocument();
  expect(within(overview).queryByText("数据库备份完成", { exact: true })).not.toBeInTheDocument();
});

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
  expect(api.downloadDatabaseBackupLog).toHaveBeenCalledWith("r1", "csrf", "window", "unlock", expect.any(AbortSignal));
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
test.each([false,true])("starts a native download before receiving the entire DMP (scheduled=%s)", async scheduled => {
  const ticket = "a".repeat(32);
  const record = {...view.records[0],sizeBytes:4294967300};
  vi.mocked(api.databaseBackup).mockResolvedValue({...view,records:scheduled?[]:[record]});
  const scoped = vi.spyOn(scope, "nodeScope").mockReturnValue("/nodes/00000000-0000-0000-0000-000000000001");
  vi.mocked(api.scheduledBackupHistory).mockResolvedValue({records:scheduled?[record]:[],limited:false,activeMarker:false});
  const anchor = vi.spyOn(HTMLAnchorElement.prototype,"click").mockImplementation(function(this:HTMLAnchorElement) {
    expect(this.download).toEqual("hr3.dmp");
    expect(this.href).toContain("/api/center/backup-downloads/"+ticket+"/file");
    expect(this.href).not.toContain("unlock");
  });
  const fetcher = vi.fn().mockResolvedValueOnce(Response.json({id:ticket}))
    .mockResolvedValueOnce(Response.json({phase:"READY",total:record.sizeBytes,sent:0}))
    .mockResolvedValueOnce(Response.json({phase:"TRANSFERRING",total:record.sizeBytes,sent:2147483650}))
    .mockResolvedValueOnce(Response.json({phase:"COMPLETE",total:record.sizeBytes,sent:record.sizeBytes}));
  vi.stubGlobal("fetch",fetcher);
  try {
    render(<DatabaseBackupPage csrfToken="csrf" unlocked nodeScoped windowId="w" unlockToken="unlock"/>);
    await userEvent.click(await screen.findByRole("tab",{name:"备份记录"}));
    const button=await screen.findByRole("button",{name:"下载 hr3.dmp"});
    await userEvent.click(button);
    await waitFor(()=>expect(anchor).toHaveBeenCalledTimes(1));
    expect(fetcher.mock.calls[0][0]).toContain("/backup/"+(scheduled?"automatic-records":"records")+"/r1/dmp/prepare");
    expect(fetcher.mock.calls[0][1].headers["X-Unlock-Token"]).toEqual("unlock");
    expect(button).toBeDisabled();
    expect(await screen.findByText("50%",{}, {timeout:2000})).toBeVisible();
    expect(await screen.findByText("已交给浏览器保存",{}, {timeout:2000})).toBeVisible();
    expect(button).toBeEnabled();
    expect(api.downloadDatabaseBackup).not.toHaveBeenCalled();
  } finally {
    anchor.mockRestore();
    scoped.mockRestore();
    vi.unstubAllGlobals();
  }
});
