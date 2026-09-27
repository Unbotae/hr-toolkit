import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type ExecutionRecord } from "../api/client";
import { ExecutionRecordsPage } from "./ExecutionRecordsPage";

const cleanupRecord: ExecutionRecord = {
  id: "record-cleanup-001", startedAt: "2026-09-27T01:00:00Z", finishedAt: "2026-09-27T01:00:02Z",
  module: "LOGS", feature: "日志清理", operation: "立即清理", target: "应用日志", executor: "admin",
  result: "SUCCEEDED", durationMillis: 2000, summary: "删除 2 个文件，释放 4 KB", errorCategory: null,
  parameters: { retentionDays: "60" }, targetSnapshot: { root: "/app/hr3/log_path" },
  timeline: [{ name: "删除过期文件", status: "SUCCEEDED", occurredAt: "2026-09-27T01:00:02Z", message: "删除 2 个" }],
  relatedNotificationIds: [], artifacts: [], logAvailable: true, logBytes: 64,
};

describe("ExecutionRecordsPage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("filters immutable records and opens complete details", async () => {
    vi.spyOn(api, "executionRecords").mockResolvedValue({
      records: [cleanupRecord], total: 1, page: 1, pageSize: 50,
      modules: ["LOGS"], operations: ["立即清理"], executors: ["admin"],
    });
    vi.spyOn(api, "executionRecord").mockResolvedValue({ record: cleanupRecord, log: "deleted=2\nreleasedBytes=4096\n" });
    const user = userEvent.setup();
    render(<ExecutionRecordsPage />);

    expect(await screen.findByRole("button", { name: "查看详情" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /删除|清空|编辑/ })).not.toBeInTheDocument();
    await user.selectOptions(screen.getByRole("combobox", { name: "执行结果" }), "SUCCEEDED");
    await user.click(screen.getByRole("button", { name: "查询" }));
    await waitFor(() => expect(api.executionRecords).toHaveBeenLastCalledWith(expect.objectContaining({ result: "SUCCEEDED" })));
    await user.click(screen.getByRole("button", { name: "查看详情" }));
    expect(await screen.findByRole("dialog", { name: "执行记录详情" })).toBeInTheDocument();
    expect(screen.getByText("/app/hr3/log_path")).toBeInTheDocument();
    expect(screen.getByText(/releasedBytes=4096/)).toBeInTheDocument();
  });

  it("copies the operation id and exports the active filters", async () => {
    vi.spyOn(api, "executionRecords").mockResolvedValue({
      records: [cleanupRecord], total: 1, page: 1, pageSize: 50,
      modules: ["LOGS"], operations: ["立即清理"], executors: ["admin"],
    });
    vi.spyOn(api, "exportExecutionRecords").mockResolvedValue(new Blob(["records"]));
    Object.defineProperty(URL, "createObjectURL", { configurable: true, value: vi.fn(() => "blob:records") });
    Object.defineProperty(URL, "revokeObjectURL", { configurable: true, value: vi.fn() });
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => undefined);
    const user = userEvent.setup();
    const writeText = vi.spyOn(navigator.clipboard, "writeText").mockResolvedValue(undefined);
    render(<ExecutionRecordsPage />);

    await screen.findByRole("button", { name: "查看详情" });
    await user.click(screen.getByRole("button", { name: "复制操作编号" }));
    expect(writeText).toHaveBeenCalledWith("record-cleanup-001");
    await user.click(screen.getByRole("button", { name: "导出当前结果" }));
    await waitFor(() => expect(api.exportExecutionRecords).toHaveBeenCalled());
  });
});
