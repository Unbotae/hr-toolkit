import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type DatabaseUpgradeView } from "../api/client";
import { DatabaseUpgradePage } from "./DatabaseUpgradePage";

const readyView: DatabaseUpgradeView = {
  file: { present: true, valid: true, name: "UpdTabSql.db", path: "/work/database-upgrade/data/UpdTabSql.db",
    sizeBytes: 7340032, sha256: "a".repeat(64), uploadedAt: "2026-09-27T10:00:00Z", scriptCount: 2996,
    minDate: "2024-01-01 00:00:00", maxDate: "2026-09-27 10:00:00",
    groups: [{ type: "dm", count: 2996, minDate: "2024-01-01 00:00:00", maxDate: "2026-09-27 10:00:00" }], error: null },
  database: { bindingRevision: "binding-a", verified: true, type: "dm", host: "127.0.0.1", port: 5236, database: "DM8", username: "HR3" },
  job: null,
  polledAt: "2026-09-27T10:00:00Z",
};

describe("DatabaseUpgradePage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("names the node responsible for the shared database upgrade", async()=>{
    vi.spyOn(api,"databaseUpgrade").mockResolvedValue({...readyView,sharedResult:{nodeId:"a",nodeName:"PC 系统 A",id:"x",mode:"EXECUTE",status:"SUCCEEDED",startedAt:"2026-12-01T12:00:00Z",finishedAt:"2026-12-01T12:01:00Z",okCount:2,skippedCount:1,failedCount:0,total:3}});
    render(<DatabaseUpgradePage csrfToken="csrf" unlocked/>);
    expect(await screen.findByText("PC 系统 A")).toBeInTheDocument();
  });

  it("sends date-only bounds for backend normalization and hides file hashes and date ranges", async () => {
    vi.spyOn(api, "databaseUpgrade").mockResolvedValue(readyView);
    const start = vi.spyOn(api, "startDatabaseUpgrade").mockResolvedValue(readyView);
    render(<DatabaseUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);
    await screen.findByText("2996 条脚本");
    expect(screen.queryByText("SHA256")).not.toBeInTheDocument();
    expect(screen.queryByText(readyView.file.sha256)).not.toBeInTheDocument();
    expect(screen.queryByText("日期范围")).not.toBeInTheDocument();
    const begin = screen.getByLabelText("开始日期");
    const end = screen.getByLabelText("结束日期（含当天）");
    expect(begin).toHaveAttribute("type", "date");
    expect(end).toHaveAttribute("type", "date");
    fireEvent.change(begin, { target: { value: "2026-10-28" } });
    fireEvent.change(end, { target: { value: "2026-10-28" } });
    await userEvent.click(screen.getByRole("button", { name: "脚本预检" }));
    expect(start).toHaveBeenCalledWith("PREFLIGHT", "2026-10-28", "2026-10-28", "csrf", "window-a", "unlock", expect.stringMatching(/^[a-f0-9-]{36}$/), "binding-a");
    await userEvent.click(screen.getByRole("button", { name: "执行升级" }));
    await userEvent.click(screen.getByRole("button", { name: "确认执行" }));
    expect(start).toHaveBeenLastCalledWith("EXECUTE", "2026-10-28", "2026-10-28", "csrf", "window-a", "unlock", expect.stringMatching(/^[a-f0-9-]{36}$/), "binding-a");
  });

  const completedJob: NonNullable<DatabaseUpgradeView["job"]> = {
    id: "done", mode: "EXECUTE", status: "FAILED", message: "存在执行失败的升级脚本", begin: "", end: "",
    startedAt: readyView.polledAt, finishedAt: readyView.polledAt, currentScript: "A01", errorCategory: "SCRIPT",
    log: "done: ok=7, skipped=1, failed=2", strategy: "continue-on-error", candidateScripts: 10, currentIndex: 10,
    total: 10, okCount: 7, skippedCount: 1, failedCount: 2, failures: ["SQL failed"],
    stages: [{ key: "SUMMARY", status: "FAILED", message: "存在执行失败的升级脚本", updatedAt: readyView.polledAt }],
    fullLogAvailable: true, failureLogAvailable: true,
  };

  it("presents a completed runner with script errors as a warning without changing its result", async () => {
    vi.spyOn(api, "databaseUpgrade").mockResolvedValue({ ...readyView, job: completedJob });
    render(<DatabaseUpgradePage csrfToken="csrf" />);
    expect(await screen.findByRole("status")).toHaveClass("is-warning");
    expect(screen.getByRole("status")).toHaveTextContent("执行结束 · 2 条失败");
    expect(screen.getByLabelText("脚本结果统计")).toHaveTextContent("成功 7跳过 1失败 2");
    expect(screen.queryByText(/^后端结果：/)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "失败清单" })).toBeEnabled();
    expect(completedJob.status).toBe("FAILED");
    expect(completedJob.stages[0].status).toBe("FAILED");
  });

  it("keeps an 89-error result concise at each level and preserves the native log and counters", async () => {
    const job = { ...completedJob, total: 100, candidateScripts: 100, currentIndex: 100,
      okCount: 10, failedCount: 89, log: "failed: 原生数据库错误 -2007\ndone: ok=10, skipped=1, failed=89",
      stages: ["EXECUTE", "SUMMARY"].map((key) => ({ key, status: "FAILED", message: completedJob.message, updatedAt: readyView.polledAt })) };
    vi.spyOn(api, "databaseUpgrade").mockResolvedValue({ ...readyView, job });
    render(<DatabaseUpgradePage csrfToken="csrf" />);
    expect(await screen.findByRole("status")).toHaveTextContent("执行结束 · 89 条失败");
    expect(screen.getByRole("status")).toHaveClass("is-warning");
    expect(screen.getAllByText("执行结束 · 89 条失败")).toHaveLength(1);
    expect(screen.getByText("脚本执行结束", { selector: ".db-stage small" })).toBeInTheDocument();
    expect(screen.getByText("89 条脚本未通过", { selector: ".db-stage small" })).toBeInTheDocument();
    expect(screen.getByLabelText("脚本结果统计")).toHaveTextContent("成功 10跳过 1失败 89");
    expect(screen.getByText(/原生数据库错误 -2007/, { selector: "pre" })).toHaveTextContent(job.log.replace("\n", " "));
    expect(screen.getByRole("button", { name: "失败清单" })).toBeEnabled();
    expect(job.status).toBe("FAILED");
    expect(job.errorCategory).toBe("SCRIPT");
    expect(job.stages.every((stage) => stage.status === "FAILED")).toBe(true);
  });

  it("does not claim an upgrade or script execution when preflight ends with script failures", async () => {
    const job = { ...completedJob, mode: "PREFLIGHT" as const,
      stages: ["EXECUTE", "SUMMARY"].map((key) => ({ key, status: "FAILED", message: completedJob.message, updatedAt: readyView.polledAt })) };
    vi.spyOn(api, "databaseUpgrade").mockResolvedValue({ ...readyView, job });
    render(<DatabaseUpgradePage csrfToken="csrf" />);
    expect(await screen.findByRole("status")).toHaveTextContent("预检结束 · 2 条失败");
    expect(screen.getByRole("status")).toHaveClass("is-warning");
    expect(screen.getByText("脚本预检结束", { selector: ".db-stage small" })).toBeInTheDocument();
    expect(screen.getByText("脚本执行", {selector:".db-stage b"}).closest(".db-stage")).toHaveClass("is-waiting");
    expect(screen.getByText("结果汇总", {selector:".db-stage b"}).closest(".db-stage")).toHaveClass("is-waiting");
    expect(screen.queryByText(/升级完成|脚本执行结束/)).not.toBeInTheDocument();
    expect(screen.getByLabelText("脚本结果统计")).toHaveTextContent("预检通过 7跳过 1失败 2");
    expect(job.status).toBe("FAILED");
    expect(job.mode).toBe("PREFLIGHT");
  });

  it.each(["TOOL", null] as const)("keeps runner failures red even with script errors (%s)", async (category) => {
    vi.spyOn(api, "databaseUpgrade").mockResolvedValue({ ...readyView, job: { ...completedJob, errorCategory: category, message: "运行时异常" } });
    render(<DatabaseUpgradePage csrfToken="csrf" />);
    expect(await screen.findByText("运行时异常", { selector: ".db-job-status" })).toHaveClass("is-failed");
    expect(screen.queryByText(/执行结束 ·/)).not.toBeInTheDocument();
  });

  it("shows the verified target and inspected upgrade file without configuration secrets", async () => {
    vi.spyOn(api, "databaseUpgrade").mockResolvedValue(readyView);
    render(<DatabaseUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    expect(await screen.findByText("2996 条脚本")).toBeInTheDocument();
    expect(screen.getByText("HR3@127.0.0.1:5236")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "脚本预检" })).toBeEnabled();
    expect(screen.queryByText(/password/i)).not.toBeInTheDocument();
  });

  it("requires unlock before starting and confirms actual execution", async () => {
    vi.spyOn(api, "databaseUpgrade").mockResolvedValue(readyView);
    vi.spyOn(api, "startDatabaseUpgrade").mockResolvedValue({ ...readyView, job: {
      id: "job-1", mode: "EXECUTE", status: "RUNNING", message: "正在执行", begin: "", end: "",
      startedAt: "2026-09-27T10:01:00Z", finishedAt: null, currentScript: "A01", errorCategory: null,
      log: "candidate scripts=20", strategy: "continue-on-error", candidateScripts: 20, currentIndex: 1,
      total: 20, okCount: 1, skippedCount: 0, failedCount: 0, failures: [],
      stages: [{ key: "FILE", status: "SUCCEEDED", message: "升级文件检查通过", updatedAt: "2026-09-27T10:01:00Z" }],
      fullLogAvailable: false, failureLogAvailable: false,
    } });
    const requireUnlock = vi.fn();
    const user = userEvent.setup();
    const { rerender } = render(<DatabaseUpgradePage csrfToken="csrf" unlocked={false} unlockToken="" windowId="window-a"
      onRequireUnlock={requireUnlock} />);

    await user.click(await screen.findByRole("button", { name: "执行升级" }));
    expect(requireUnlock).toHaveBeenCalledOnce();
    rerender(<DatabaseUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a"
      onRequireUnlock={requireUnlock} />);
    await user.click(screen.getByRole("button", { name: "执行升级" }));
    expect(screen.getByRole("dialog", { name: "确认执行数据库升级" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "确认执行" }));
    await waitFor(() => expect(api.startDatabaseUpgrade).toHaveBeenCalledWith(
      "EXECUTE", "", "", "csrf", "window-a", "unlock", expect.stringMatching(/^[a-f0-9-]{36}$/), "binding-a"));
  });

  it("cancels the server upload session when a chunk fails", async () => {
    vi.spyOn(api, "databaseUpgrade").mockResolvedValue(readyView);
    vi.spyOn(api, "beginDatabaseUpgradeUpload").mockResolvedValue({
      id: "upload-1", state: "UPLOADING", message: "正在上传", uploadedBytes: 0, totalBytes: 4,
    });
    vi.spyOn(api, "appendDatabaseUpgradeUpload").mockRejectedValue(new Error("网络中断"));
    const cancel = vi.spyOn(api, "cancelDatabaseUpgradeUpload").mockResolvedValue({
      id: "upload-1", state: "CANCELED", message: "已取消", uploadedBytes: 0, totalBytes: 4,
    });
    render(<DatabaseUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    await userEvent.upload(await screen.findByLabelText("选择升级文件"), new File(["data"], "UpdTabSql.db"));

    await waitFor(() => expect(cancel).toHaveBeenCalledWith("upload-1", "csrf", "window-a", "unlock"));
    expect(screen.getByRole("alert")).toHaveTextContent("网络中断");
  });

  it("shows execution failure inside the active confirmation dialog", async () => {
    vi.spyOn(api, "databaseUpgrade").mockResolvedValue(readyView);
    vi.spyOn(api, "startDatabaseUpgrade").mockRejectedValue(new Error("数据库连接已失效"));
    render(<DatabaseUpgradePage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    await userEvent.click(await screen.findByRole("button", { name: "执行升级" }));
    await userEvent.click(screen.getByRole("button", { name: "确认执行" }));

    const dialog = screen.getByRole("dialog", { name: "确认执行数据库升级" });
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("数据库连接已失效");
  });
});
