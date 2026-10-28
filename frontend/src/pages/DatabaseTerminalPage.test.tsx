/// <reference types="vite/client" />
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type DatabaseTerminalView } from "../api/client";
import { DatabaseTerminalPage } from "./DatabaseTerminalPage";
import terminalCss from "./database-terminal.css?raw";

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
  afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals(); });

  it("reserves the flexible workspace row even without an error banner", () => {
    expect(terminalCss).toMatch(/\.db-terminal-workspace\s*\{[^}]*grid-row:\s*3\s*;/);
    expect(terminalCss).toMatch(/\.db-terminal-topbar\s*\{[^}]*grid-row:\s*1\s*;/);
    expect(terminalCss).toMatch(/\.db-terminal-error\s*\{[^}]*grid-row:\s*2\s*;/);
    expect(terminalCss).toMatch(/\.db-results-pane\s*\{[^}]*min-height:\s*0\s*;/);
    expect(terminalCss).toMatch(/\.db-results-pane\s*\{[^}]*grid-template-rows:\s*auto minmax\(0, 1fr\) auto\s*;/);
    expect(terminalCss).toMatch(/\.db-result-table-wrap\s*\{[^}]*overflow:\s*auto\s*;/);
  });

  it("keeps accessible bounded splitters and preserves the split when the tree collapses", async () => {
    vi.spyOn(api, "databaseTerminalStatus").mockResolvedValue(connected);
    vi.spyOn(api, "databaseObjects").mockResolvedValue({ schema: "HR3", polledAt: "now", groups: [] });
    const { container } = render(<DatabaseTerminalPage csrfToken="csrf" unlocked />);
    await waitFor(() => expect(screen.getByRole("button", { name: "执行 SQL" })).toBeEnabled());
    const split = screen.getByRole("separator", { name: "调整编辑器与结果高度" });
    const treeSplit = screen.getByRole("separator", { name: "调整对象树宽度" });
    expect(split).toHaveAttribute("aria-orientation", "horizontal");
    expect(treeSplit).toHaveAttribute("aria-orientation", "vertical");
    fireEvent.keyDown(split, { key: "End" });
    expect(split).toHaveAttribute("aria-valuenow", "72");
    expect(container.querySelector(".db-editor-results")).toHaveStyle({ gridTemplateRows: "minmax(0, 72fr) 7px minmax(0, 28fr)" });
    fireEvent.keyDown(split, { key: "Home" });
    expect(split).toHaveAttribute("aria-valuenow", "25");
    fireEvent.keyDown(split, { key: "ArrowDown" });
    expect(split).toHaveAttribute("aria-valuenow", "30");
    fireEvent.keyDown(treeSplit, { key: "End" });
    expect(treeSplit).toHaveAttribute("aria-valuenow", "420");
    fireEvent.keyDown(treeSplit, { key: "ArrowLeft" });
    expect(treeSplit).toHaveAttribute("aria-valuenow", "410");
    fireEvent.click(screen.getByRole("button", { name: "收起对象树" }));
    expect(screen.queryByRole("separator", { name: "调整对象树宽度" })).not.toBeInTheDocument();
    expect(split).toHaveAttribute("aria-valuenow", "30");
    fireEvent.click(screen.getByRole("button", { name: "展开对象树" }));
    expect(screen.getByRole("separator", { name: "调整对象树宽度" })).toHaveAttribute("aria-valuenow", "410");
  });

  it("drags the editor split within bounds and stops resizing on pointer cancellation", async () => {
    vi.spyOn(api, "databaseTerminalStatus").mockResolvedValue(connected);
    vi.spyOn(api, "databaseObjects").mockResolvedValue({ schema: "HR3", polledAt: "now", groups: [] });
    render(<DatabaseTerminalPage csrfToken="csrf" unlocked />);
    const split = await screen.findByRole("separator", { name: "调整编辑器与结果高度" });
    vi.spyOn(split.parentElement!, "getBoundingClientRect").mockReturnValue(new DOMRect(0, 100, 700, 500));
    fireEvent(split, new MouseEvent("pointerdown", { bubbles: true, clientY: 325 }));
    fireEvent(document, new MouseEvent("pointermove", { clientY: 1000 }));
    expect(split).toHaveAttribute("aria-valuenow", "72");
    fireEvent(document, new MouseEvent("pointermove", { clientY: 0 }));
    expect(split).toHaveAttribute("aria-valuenow", "25");
    fireEvent(document, new MouseEvent("pointercancel"));
    fireEvent(document, new MouseEvent("pointermove", { clientY: 350 }));
    expect(split).toHaveAttribute("aria-valuenow", "25");
  });

  const triggerName = "ZP_ENTRYMODEL_ZPRESUMEINFO_ENT";
  const openObjectMenu = async (previewSql: string | null = null, exportSql: string | null = null,
    x = 120, y = 715) => {
    vi.spyOn(api, "databaseTerminalStatus").mockResolvedValue(connected);
    vi.spyOn(api, "databaseObjects").mockResolvedValue({ schema: "HR3", polledAt: "now", groups: [
      { key: "TRIGGER", label: "触发器", error: null,
        items: [{ kind: "TRIGGER", name: triggerName, previewSql, exportSql }] },
    ] });
    render(<DatabaseTerminalPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);
    await userEvent.click(await screen.findByRole("button", { name: "展开触发器" }));
    fireEvent.contextMenu(screen.getByTitle(triggerName), { clientX: x, clientY: y });
    return screen.getByRole("button", { name: previewSql ? "打开查询" : "查看定义" }).parentElement!;
  };

  it.each([
    { width: 1024, height: 768, x: 1000, y: 715, menuWidth: 240, menuHeight: 94 },
    { width: 1280, height: 720, x: 1278, y: 715, menuWidth: 280, menuHeight: 180 },
    { width: 1440, height: 900, x: 400, y: 300, menuWidth: 190, menuHeight: 110 },
    { width: 1024, height: 768, x: -10, y: -5, menuWidth: 240, menuHeight: 94 },
  ])("clamps the measured object menu to the viewport: %j", async ({ width, height, x, y, menuWidth, menuHeight }) => {
    vi.stubGlobal("innerWidth", width); vi.stubGlobal("innerHeight", height);
    const original = HTMLElement.prototype.getBoundingClientRect;
    const measure = vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(function (this: HTMLElement) {
      return this.classList.contains("db-object-menu")
        ? new DOMRect(x, y, menuWidth, menuHeight) : original.call(this);
    });
    const menu = await openObjectMenu(null, null, x, y);
    expect(Number.parseFloat(menu.style.left)).toBe(Math.max(8, Math.min(x, width - menuWidth - 8)));
    expect(Number.parseFloat(menu.style.top)).toBe(Math.max(8, Math.min(y, height - menuHeight - 8)));
    expect(measure.mock.contexts).toContain(menu);
    expect(menu.querySelector("strong")).toHaveAttribute("title", triggerName);
    expect(screen.getByRole("button", { name: "导出 SQL" })).toBeVisible();
    vi.stubGlobal("innerWidth", 800); vi.stubGlobal("innerHeight", 600);
    fireEvent(window, new Event("resize"));
    expect(Number.parseFloat(menu.style.left) + menuWidth).toBeLessThanOrEqual(792);
    expect(Number.parseFloat(menu.style.top) + menuHeight).toBeLessThanOrEqual(592);
  });

  it.each(["pointer", "click", "escape"])("dismisses the object menu on outside %s without blocking the control", async (action) => {
    await openObjectMenu();
    const button = screen.getByRole("button", { name: "切换连接" });
    button.addEventListener("pointerdown", (event) => event.stopPropagation());
    if (action === "escape") fireEvent.keyDown(document, { key: "Escape" });
    else if (action === "pointer") fireEvent.pointerDown(button);
    else fireEvent.click(button);
    expect(screen.queryByRole("button", { name: "查看定义" })).not.toBeInTheDocument();
    if (action === "click") expect(screen.getByRole("dialog", { name: "切换数据库连接" })).toBeInTheDocument();
  });

  it.each([true, false])("closes the object menu after successfully opening an object: preview=%s", async (preview) => {
    const sql = preview ? "SELECT * FROM A01" : "CREATE TRIGGER example";
    const definition = vi.spyOn(api, "databaseObjectDefinition").mockResolvedValue({ definition: sql });
    await openObjectMenu(preview ? sql : null);
    const button = screen.getByRole("button", { name: preview ? "打开查询" : "查看定义" });
    fireEvent.pointerDown(button);
    expect(button).toBeInTheDocument();
    fireEvent.click(button);
    await waitFor(() => expect(screen.getByLabelText("SQL 编辑器")).toHaveValue(sql));
    expect(screen.queryByRole("button", { name: preview ? "打开查询" : "查看定义" })).not.toBeInTheDocument();
    if (preview) expect(definition).not.toHaveBeenCalled();
    else expect(definition).toHaveBeenCalledWith("TRIGGER", triggerName, "csrf", "window-a", "unlock");
  });

  it("keeps a failed definition menu available for retry", async () => {
    vi.spyOn(api, "databaseObjectDefinition").mockRejectedValue(new Error("定义读取失败"));
    await openObjectMenu();
    fireEvent.click(screen.getByRole("button", { name: "查看定义" }));
    expect(await screen.findByText("定义读取失败")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "查看定义" })).toBeInTheDocument();
  });

  it.each([true, false])("preserves object downloads and closes the menu: excel=%s", async (excel) => {
    const definition = vi.spyOn(api, "databaseObjectDefinition").mockResolvedValue({ definition: "CREATE TRIGGER example" });
    const exportQuery = vi.spyOn(api, "exportDatabaseQuery").mockResolvedValue(new Blob(["xlsx"]));
    Object.defineProperty(URL, "createObjectURL", { configurable: true, value: vi.fn(() => "blob:object") });
    Object.defineProperty(URL, "revokeObjectURL", { configurable: true, value: vi.fn() });
    let filename = "";
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) { filename = this.download; });
    const exportSql = "SELECT * FROM A01";
    await openObjectMenu(null, excel ? exportSql : null);
    fireEvent.click(screen.getByRole("button", { name: excel ? "导出完整 Excel" : "导出 SQL" }));
    await waitFor(() => expect(filename).toBe(`${triggerName}.${excel ? "xlsx" : "sql"}`));
    expect(screen.queryByRole("button", { name: "查看定义" })).not.toBeInTheDocument();
    if (excel) expect(exportQuery).toHaveBeenCalledWith(exportSql, triggerName, "csrf", "window-a", "unlock");
    else expect(definition).toHaveBeenCalledWith("TRIGGER", triggerName, "csrf", "window-a", "unlock");
  });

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

  it.each([true, false])("repaginates the existing result from page one and preserves old state on failure: success=%s", async (succeeds) => {
    const result: NonNullable<DatabaseTerminalView["result"]> = {
      id: "existing-result", status: "SUCCEEDED", message: "查询完成", sql: "SELECT ID FROM A01",
      statementIndex: 2, statementCount: 2, errorState: null, errorCode: 0, updateCount: -1,
      page: 3, pageSize: 50, hasMore: false, canceled: false, durationMillis: 12,
      startedAt: "now", finishedAt: "now", columns: [{ index: 1, name: "ID", type: "NUMBER" }],
      rows: Array.from({ length: 24 }, (_, i) => [String(i + 101)]),
    };
    vi.spyOn(api, "databaseTerminalStatus").mockResolvedValue({ ...connected, result });
    vi.spyOn(api, "databaseObjects").mockResolvedValue({ schema: "HR3", polledAt: "now", groups: [] });
    const execute = vi.spyOn(api, "executeDatabaseSql");
    let resolve!: (value: DatabaseTerminalView) => void, reject!: (reason: Error) => void;
    const page = vi.spyOn(api, "databaseResultPage").mockReturnValue(new Promise((done, fail) => { resolve = done; reject = fail; }));
    const user = userEvent.setup();
    render(<DatabaseTerminalPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);
    expect(await screen.findByText("第 3 页")).toBeInTheDocument();
    await user.selectOptions(screen.getByLabelText("每页条数"), "100");
    expect(page).toHaveBeenCalledWith("existing-result", 1, "csrf", "window-a", "unlock", 100);
    expect(screen.getByLabelText("每页条数")).toBeDisabled();
    expect(screen.getByLabelText("每页条数")).toHaveValue("50");
    await act(async () => {
      if (succeeds) resolve({ ...connected, result: { ...result, page: 1, pageSize: 100, hasMore: true,
        rows: Array.from({ length: 100 }, (_, i) => [String(i + 1)]) } });
      else reject(new Error("结果预览缓存已达上限"));
    });
    expect(screen.getByLabelText("每页条数")).toHaveValue(succeeds ? "100" : "50");
    expect(screen.getByLabelText("每页条数")).toBeEnabled();
    expect(screen.getByText(succeeds ? "第 1 页" : "第 3 页")).toBeInTheDocument();
    expect(screen.getAllByRole("row")).toHaveLength(succeeds ? 101 : 25);
    if (!succeeds) expect(screen.getByText("结果预览缓存已达上限")).toBeInTheDocument();
    if (succeeds) {
      page.mockResolvedValueOnce({ ...connected, result: { ...result, page: 2, pageSize: 100 } });
      await user.click(screen.getByRole("button", { name: "下一页" }));
      expect(page).toHaveBeenLastCalledWith("existing-result", 2, "csrf", "window-a", "unlock");
      expect(await screen.findByText("第 2 页")).toBeInTheDocument();
      expect(screen.getByLabelText("每页条数")).toHaveValue("100");
    }
    expect(execute).not.toHaveBeenCalled();
  });

  it("changes the next execution size without replaying a non-query result", async () => {
    vi.spyOn(api, "databaseTerminalStatus").mockResolvedValue({ ...connected, result: {
      id: "update-result", status: "SUCCEEDED", message: "执行完成", sql: "UPDATE A01 SET ID=1",
      statementIndex: 1, statementCount: 1, errorState: null, errorCode: 0, updateCount: 124,
      page: 1, pageSize: 50, hasMore: false, canceled: false, durationMillis: 12,
      startedAt: "now", finishedAt: "now", columns: [], rows: [],
    } });
    vi.spyOn(api, "databaseObjects").mockResolvedValue({ schema: "HR3", polledAt: "now", groups: [] });
    const page = vi.spyOn(api, "databaseResultPage"), execute = vi.spyOn(api, "executeDatabaseSql").mockResolvedValue(connected);
    const user = userEvent.setup();
    render(<DatabaseTerminalPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);
    await waitFor(() => expect(screen.getByLabelText("每页条数")).toBeEnabled());
    await user.selectOptions(screen.getByLabelText("每页条数"), "200");
    expect(screen.getByLabelText("每页条数")).toHaveValue("200");
    expect(page).not.toHaveBeenCalled();
    expect(execute).not.toHaveBeenCalled();
    await user.type(screen.getByLabelText("SQL 编辑器"), "SELECT 1");
    await user.click(screen.getByRole("button", { name: "执行 SQL" }));
    expect(execute).toHaveBeenCalledWith("SELECT 1", 200, "csrf", "window-a", "unlock");
  });

  it("sends an optional page size only when requested by the page API caller", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(() => Promise.resolve(new Response(JSON.stringify(connected),
      { status: 200, headers: { "Content-Type": "application/json" } })));
    await api.databaseResultPage("result/one", 1, "csrf", "window-a", "unlock");
    await api.databaseResultPage("result/one", 1, "csrf", "window-a", "unlock", 100);
    expect(String(fetchMock.mock.calls[0][0])).toContain("result%2Fone?page=1");
    expect(String(fetchMock.mock.calls[0][0])).not.toContain("pageSize");
    expect(String(fetchMock.mock.calls[1][0])).toContain("result%2Fone?page=1&pageSize=100");
  });
});
