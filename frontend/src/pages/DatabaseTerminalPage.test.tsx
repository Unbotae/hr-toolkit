import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type DatabaseTerminalView } from "../api/client";
import { DatabaseTerminalPage } from "./DatabaseTerminalPage";

const disconnected: DatabaseTerminalView = {
  connection: { connected: false, configured: false, autoCommit: true, transactionDirty: false, executing: false,
    type: "DM", host: "127.0.0.1", port: 5236, database: "DM8", mode: "", connectedAt: null, error: null },
  result: null, polledAt: "2026-09-27T10:00:00Z",
};
const connected: DatabaseTerminalView = {
  ...disconnected, connection: { ...disconnected.connection, connected: true, configured: true, mode: "HR3",
    connectedAt: "2026-09-27T10:00:00Z" },
};

describe("DatabaseTerminalPage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("connects the verified application database and shows only its current schema tree", async () => {
    vi.spyOn(api, "databaseTerminalStatus").mockResolvedValue(disconnected);
    vi.spyOn(api, "connectDatabaseTerminal").mockResolvedValue(connected);
    vi.spyOn(api, "databaseObjects").mockResolvedValue({ schema: "HR3", polledAt: "2026-09-27T10:00:01Z", groups: [
      { key: "TABLE", label: "表", error: null, items: [{ kind: "TABLE", name: "A01", previewSql: "SELECT * FROM \"HR3\".\"A01\" WHERE ROWNUM <= 50", exportSql: "SELECT * FROM \"HR3\".\"A01\"" }] },
      { key: "VIEW", label: "视图", error: null, items: [] },
    ] });
    render(<DatabaseTerminalPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    expect((await screen.findAllByText("HR3")).length).toBeGreaterThan(0);
    expect(screen.getByText("127.0.0.1:5236")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "展开表" }));
    expect(await screen.findByText("A01")).toBeInTheDocument();
    await userEvent.pointer({ target: screen.getByText("A01"), keys: "[MouseRight]" });
    expect(await screen.findByRole("button", { name: "导出完整 Excel" })).toBeInTheDocument();
    expect(api.connectDatabaseTerminal).toHaveBeenCalledWith(false, "", "", "csrf", "window-a", "unlock");
  });

  it("executes selected SQL and renders typed result columns", async () => {
    vi.spyOn(api, "databaseTerminalStatus").mockResolvedValue(connected);
    vi.spyOn(api, "databaseObjects").mockResolvedValue({ schema: "HR3", polledAt: "now", groups: [] });
    vi.spyOn(api, "executeDatabaseSql").mockResolvedValue({ ...connected, result: {
      id: "result-1", status: "SUCCEEDED", message: "查询完成", sql: "select * from A01", statementIndex: 1,
      statementCount: 1, errorState: null, errorCode: 0, updateCount: -1, page: 1, pageSize: 50,
      hasMore: false, canceled: false, durationMillis: 12, startedAt: "now", finishedAt: "now",
      columns: [{ index: 1, name: "A0100", type: "VARCHAR2" }], rows: [["张三"]],
    } });
    const user = userEvent.setup();
    render(<DatabaseTerminalPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);
    const editor = await screen.findByLabelText("SQL 编辑器");
    await user.type(editor, "select 1;\nselect * from A01;");
    (editor as HTMLTextAreaElement).setSelectionRange(10, 27);
    await user.click(screen.getByRole("button", { name: "执行 SQL" }));

    await waitFor(() => expect(api.executeDatabaseSql).toHaveBeenCalledWith(
      "select * from A01", 50, "csrf", "window-a", "unlock"));
    expect(await screen.findByText("A0100")).toBeInTheDocument();
    expect(screen.getByText("张三")).toBeInTheDocument();
  });

  it("moves through server-side result pages without growing the page", async () => {
    const first = { ...connected, result: {
      id: "result-1", status: "SUCCEEDED" as const, message: "查询完成", sql: "select * from A01",
      statementIndex: 1, statementCount: 1, errorState: null, errorCode: 0, updateCount: -1,
      page: 1, pageSize: 50, hasMore: true, canceled: false, durationMillis: 12,
      startedAt: "now", finishedAt: "now", columns: [{ index: 1, name: "ID", type: "NUMBER" }], rows: [["1"]],
    } };
    const second = { ...first, result: { ...first.result, page: 2, hasMore: false, rows: [["51"]] } };
    vi.spyOn(api, "databaseTerminalStatus").mockResolvedValue(first);
    vi.spyOn(api, "databaseObjects").mockResolvedValue({ schema: "HR3", polledAt: "now", groups: [] });
    vi.spyOn(api, "databaseResultPage").mockResolvedValue(second);
    const user = userEvent.setup();
    render(<DatabaseTerminalPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    await user.click(await screen.findByRole("button", { name: "下一页" }));

    await waitFor(() => expect(api.databaseResultPage).toHaveBeenCalledWith(
      "result-1", 2, "csrf", "window-a", "unlock"));
    expect(await screen.findByText("51")).toBeInTheDocument();
    expect(screen.getByText("第 2 页")).toBeInTheDocument();
  });

  it("downloads the complete query result as an Excel workbook", async () => {
    const result = { ...connected, result: {
      id: "result-1", status: "SUCCEEDED" as const, message: "查询完成", sql: "select * from A01",
      statementIndex: 1, statementCount: 1, errorState: null, errorCode: 0, updateCount: -1,
      page: 1, pageSize: 50, hasMore: false, canceled: false, durationMillis: 12,
      startedAt: "now", finishedAt: "now", columns: [{ index: 1, name: "ID", type: "NUMBER" }], rows: [["1"]],
    } };
    vi.spyOn(api, "databaseTerminalStatus").mockResolvedValue(result);
    vi.spyOn(api, "databaseObjects").mockResolvedValue({ schema: "HR3", polledAt: "now", groups: [] });
    vi.spyOn(api, "exportDatabaseQuery").mockResolvedValue(new Blob(["xlsx"]));
    Object.defineProperty(URL, "createObjectURL", { configurable: true, value: vi.fn(() => "blob:database") });
    Object.defineProperty(URL, "revokeObjectURL", { configurable: true, value: vi.fn() });
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => undefined);
    const user = userEvent.setup();
    render(<DatabaseTerminalPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    await user.click(await screen.findByRole("button", { name: "导出 Excel" }));

    await waitFor(() => expect(api.exportDatabaseQuery).toHaveBeenCalledWith(
      "select * from A01", "query-result", "csrf", "window-a", "unlock"));
  });
});
