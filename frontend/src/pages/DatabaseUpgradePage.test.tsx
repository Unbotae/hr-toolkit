import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type DatabaseUpgradeView } from "../api/client";
import { DatabaseUpgradePage } from "./DatabaseUpgradePage";

const readyView: DatabaseUpgradeView = {
  file: { present: true, valid: true, name: "UpdTabSql.db", path: "/work/database-upgrade/data/UpdTabSql.db",
    sizeBytes: 7340032, sha256: "a".repeat(64), uploadedAt: "2026-09-27T10:00:00Z", scriptCount: 2996,
    minDate: "2024-01-01 00:00:00", maxDate: "2026-09-27 10:00:00",
    groups: [{ type: "dm", count: 2996, minDate: "2024-01-01 00:00:00", maxDate: "2026-09-27 10:00:00" }], error: null },
  database: { verified: true, type: "dm", host: "127.0.0.1", port: 5236, database: "DM8", username: "HR3" },
  job: null,
  polledAt: "2026-09-27T10:00:00Z",
};

describe("DatabaseUpgradePage", () => {
  afterEach(() => vi.restoreAllMocks());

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
      "EXECUTE", "", "", "csrf", "window-a", "unlock"));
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
