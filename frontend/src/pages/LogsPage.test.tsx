import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type HistoryLogChunk, type HistoryLogFile, type LogChunk, type LogSource } from "../api/client";
import { LogsPage } from "./LogsPage";

const errorSource: LogSource = {
  id: "managed:error", group: "应用日志", label: "error", path: "/app/hr3/log_path/error/longshine.error.log",
  fileName: "longshine.error.log", sizeBytes: 32, modifiedAt: 1_790_000_000_000, custom: false,
};

function chunk(content: string, endOffset = content.length): LogChunk {
  return {
    sourceId: errorSource.id, fileName: errorSource.fileName, content, startOffset: 0, endOffset,
    fileSize: endOffset, truncated: false, reset: false, resetReason: null,
  };
}

describe("LogsPage", () => {
  it("remembers log text size and restores it without switching the selected source", async () => {
    const key = "hr-toolkit.logs.fontSize";
    localStorage.setItem(key, "500");
    vi.spyOn(api, "logSources").mockResolvedValue({ sources: [errorSource], polledAt: "2026-09-26T10:00:00Z" });
    vi.spyOn(api, "logChunk").mockResolvedValue(chunk("font test\n"));
    const user = userEvent.setup();
    const view = render(<LogsPage csrfToken="csrf" />);
    const log = await screen.findByText("font test");
    const size = () => screen.getByRole("button", { name: "恢复默认字号" });
    expect(size()).toHaveTextContent("12px");
    await user.click(screen.getByRole("button", { name: "放大日志字号" }));
    expect(log.closest<HTMLElement>(".logs-page")?.style.getPropertyValue("--log-font-size")).toBe("13px");
    expect(localStorage.getItem(key)).toBe("13");
    view.unmount();
    render(<LogsPage csrfToken="csrf" />);
    expect(size()).toHaveTextContent("13px");
    await user.click(screen.getByRole("button", { name: "缩小日志字号" }));
    await user.click(screen.getByRole("button", { name: "缩小日志字号" }));
    expect(size()).toHaveTextContent("11px");
    await user.click(size());
    expect(size()).toHaveTextContent("12px");
    localStorage.removeItem(key);
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it("sends the file identity on polling so larger rotated logs can be detected", async () => {
    vi.spyOn(api, "logSources").mockResolvedValue({ sources: [errorSource], polledAt: "2026-09-26T10:00:00Z" });
    const initial = { ...chunk("before rotation\n"), fileKey: "generation-one" };
    const after = { ...chunk("after rotation\n"), fileKey: "generation-two", reset: true, resetReason: "日志已轮转" };
    const reads = vi.spyOn(api, "logChunk").mockResolvedValueOnce(initial).mockResolvedValue(after);
    render(<LogsPage csrfToken="csrf" />);
    expect(await screen.findByText("before rotation")).toBeInTheDocument();
    await waitFor(() => expect(reads).toHaveBeenCalledWith(errorSource.id, initial.endOffset, "generation-one"), { timeout: 4000 });
    expect(await screen.findByText("after rotation")).toBeInTheDocument();
  });

  it("loads configured sources and renders a bounded current log", async () => {
    vi.spyOn(api, "logSources").mockResolvedValue({ sources: [errorSource], polledAt: "2026-09-26T10:00:00Z" });
    vi.spyOn(api, "logChunk").mockResolvedValue(chunk("2026-09-26 ERROR connection failed\n2026-09-26 INFO retrying\n"));

    render(<LogsPage csrfToken="csrf" />);

    expect(await screen.findByRole("button", { name: /error/ })).toHaveAttribute("aria-current", "true");
    expect(await screen.findByText(/connection failed/)).toBeInTheDocument();
    expect(screen.getByText("longshine.error.log")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "暂停" })).toBeEnabled();
    expect(screen.getByRole("tab", { name: "实时日志" })).toHaveAttribute("aria-selected", "true");
  });

  it("prefers the current error log when multiple live sources are available", async () => {
    const druidSource: LogSource = {
      ...errorSource,
      id: "managed:druid",
      label: "druid",
      path: "/app/hr3/log_path/druid/druid.log",
      fileName: "druid.log",
    };
    vi.spyOn(api, "logSources").mockResolvedValue({
      sources: [druidSource, errorSource],
      polledAt: "2026-09-26T10:00:00Z",
    });
    vi.spyOn(api, "logChunk").mockResolvedValue(chunk("current error\n"));

    render(<LogsPage csrfToken="csrf" />);

    expect(await screen.findByRole("button", { name: /error/ })).toHaveAttribute("aria-current", "true");
    expect(api.logChunk).toHaveBeenCalledWith(errorSource.id, -1);
  });

  it("scrolls the selected hit into view when several realtime lines match", async () => {
    vi.spyOn(api, "logSources").mockResolvedValue({ sources: [errorSource], polledAt: "" });
    vi.spyOn(api, "logChunk").mockResolvedValue(chunk("hit alpha\nseparator\nhit beta\nhit gamma\n"));
    const previous = Object.getOwnPropertyDescriptor(HTMLElement.prototype, "scrollIntoView");
    const visited: Array<string | null> = [];
    Object.defineProperty(HTMLElement.prototype, "scrollIntoView", {
      configurable: true,
      value: function (this: HTMLElement) { visited.push(this.querySelector("code")?.textContent ?? null); },
    });
    try {
      const user = userEvent.setup();
      render(<LogsPage csrfToken="csrf" />);
      await screen.findByText("hit alpha");
      await user.type(screen.getByRole("searchbox", { name: "日志内查找" }), "hit");
      await user.click(screen.getByRole("button", { name: "下一个匹配" }));
      expect(visited[visited.length - 1]).toBe("hit beta");
      await user.click(screen.getByRole("button", { name: "上一个匹配" }));
      expect(visited[visited.length - 1]).toBe("hit alpha");
    } finally {
      if (previous) Object.defineProperty(HTMLElement.prototype, "scrollIntoView", previous);
      else Reflect.deleteProperty(HTMLElement.prototype, "scrollIntoView");
    }
  });

  it("adds a local marker, finds matching lines and enables marker download", async () => {
    vi.spyOn(api, "logSources").mockResolvedValue({ sources: [errorSource], polledAt: "2026-09-26T10:00:00Z" });
    vi.spyOn(api, "logChunk").mockResolvedValue(chunk("alpha\nfailed request\nomega\n"));
    const createObjectURL = vi.fn(() => "blob:test");
    Object.defineProperty(URL, "createObjectURL", { configurable: true, value: createObjectURL });
    Object.defineProperty(URL, "revokeObjectURL", { configurable: true, value: vi.fn() });
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => undefined);
    const user = userEvent.setup();
    render(<LogsPage csrfToken="csrf" />);

    expect(await screen.findByText("failed request")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "下载标记后日志" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: "添加标记" }));
    expect(screen.getByText(/标记/, { selector: ".log-marker span" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "下载标记后日志" })).toBeEnabled();

    await user.type(screen.getByRole("searchbox", { name: "日志内查找" }), "failed");
    expect(screen.getByText("1 / 1")).toBeInTheDocument();
    expect(screen.getByText("failed", { selector: "mark" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "下载标记后日志" }));
    expect(createObjectURL).toHaveBeenCalledOnce();
  });

  it("shows the managed Tomcat log without a custom path control", async () => {
    const catalina = { ...errorSource, group: "Tomcat", label: "catalina.out", fileName: "catalina.out", path: "/opt/tomcat/logs/catalina.out" };
    vi.spyOn(api, "logSources").mockResolvedValue({ sources: [catalina], polledAt: "2026-09-26T10:00:00Z" });
    vi.spyOn(api, "logChunk").mockResolvedValue(chunk("Tomcat started"));
    render(<LogsPage csrfToken="csrf" />);
    expect(await screen.findByText("Tomcat started")).toBeVisible();
    expect(screen.getByRole("button", { name: /catalina.out/ })).toBeVisible();
    expect(screen.queryByRole("button", { name: "添加自定义日志" })).toBeNull();
  });

  it("opens archived files, pages through chunks and finds the next match", async () => {
    const historyFile: HistoryLogFile = {
      id: "managed:archive", group: "应用日志", type: "error",
      fileName: "longshine.error.2026-09-25.0.log", path: "/app/hr3/log_path/error/longshine.error.2026-09-25.0.log",
      logDate: "2026-09-25", segment: 0, sizeBytes: 900000, modifiedAt: 1_790_000_000_000, current: false,
    };
    const firstChunk: HistoryLogChunk = {
      fileId: historyFile.id, fileName: historyFile.fileName, content: "2026-09-25 INFO first page\n",
      startOffset: 0, startLineNumber: 1, nextOffset: 262144, fileSize: 900000, hasPrevious: false, hasNext: true,
    };
    vi.spyOn(api, "logSources").mockResolvedValue({ sources: [errorSource], polledAt: "2026-09-26T10:00:00Z" });
    vi.spyOn(api, "logChunk").mockResolvedValue(chunk("current\n"));
    vi.spyOn(api, "historyLogFiles").mockResolvedValue({ files: [historyFile], polledAt: "2026-09-26T10:00:00Z" });
    vi.spyOn(api, "historyLogChunk")
      .mockResolvedValueOnce(firstChunk)
      .mockResolvedValueOnce({ ...firstChunk, content: "2026-09-25 ERROR second page\n", startOffset: 262144, nextOffset: 500000, hasPrevious: true });
    vi.spyOn(api, "findHistoryLog").mockResolvedValue({
      found: true, offset: 262144, nextOffset: 262180, lineNumber: 1200, line: "2026-09-25 ERROR second page",
    });
    const user = userEvent.setup();
    render(<LogsPage csrfToken="csrf" />);

    await user.click(screen.getByRole("tab", { name: "历史日志" }));
    expect((await screen.findAllByText(historyFile.fileName)).length).toBeGreaterThanOrEqual(1);
    expect(await screen.findByText(/first page/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "下一段" }));
    expect(await screen.findByText(/second page/)).toBeInTheDocument();

    await user.type(screen.getByRole("searchbox", { name: "历史日志内查找" }), "ERROR");
    await user.click(screen.getByRole("button", { name: "下一个匹配" }));
    await waitFor(() => expect(api.findHistoryLog).toHaveBeenCalledWith(historyFile.id, "ERROR", 0, true, false));
    expect(screen.getByText("第 1200 行")).toBeInTheDocument();
  });

  it("searches one log type and opens a result in historical context", async () => {
    const historyFile: HistoryLogFile = {
      id: "managed:archive", group: "应用日志", type: "error",
      fileName: "longshine.error.2026-09-25.0.log", path: "/logs/error/longshine.error.2026-09-25.0.log",
      logDate: "2026-09-25", segment: 0, sizeBytes: 400, modifiedAt: 1_790_000_000_000, current: false,
    };
    const currentFile: HistoryLogFile = {
      ...historyFile, id: "managed:current", fileName: "longshine.error.log", path: "/logs/error/longshine.error.log",
      logDate: null, segment: null, current: true,
    };
    vi.spyOn(api, "logSources").mockResolvedValue({ sources: [errorSource], polledAt: "2026-09-26T10:00:00Z" });
    vi.spyOn(api, "logChunk").mockResolvedValue(chunk("current\n"));
    let resolveHistoryFiles!: (value: { files: HistoryLogFile[]; polledAt: string }) => void;
    vi.spyOn(api, "historyLogFiles")
      .mockResolvedValueOnce({ files: [currentFile, historyFile], polledAt: "2026-09-26T10:00:00Z" })
      .mockImplementationOnce(() => new Promise((resolve) => { resolveHistoryFiles = resolve; }));
    vi.spyOn(api, "startLogSearch").mockResolvedValue({
      id: "search-1", state: "RUNNING", scannedFiles: 0, totalFiles: 1, matches: [], truncated: false,
      error: null, startedAt: 1, finishedAt: null,
    });
    vi.spyOn(api, "logSearchView").mockResolvedValue({
      id: "search-1", state: "COMPLETED", scannedFiles: 1, totalFiles: 1, truncated: false,
      error: null, startedAt: 1, finishedAt: 2, matches: [{
        fileId: historyFile.id, fileName: historyFile.fileName, logDate: "2026-09-25", segment: 0,
        lineNumber: 2, offset: 42, timestamp: "2026-09-25 09:00:01.001",
        line: "2026-09-25 09:00:01.001 ERROR EmployeeId missing", before: "before", after: "after",
      }],
    });
    vi.spyOn(api, "historyLogChunk").mockResolvedValue({
      fileId: historyFile.id, fileName: historyFile.fileName,
      content: "2026-09-25 09:00:01.001 ERROR EmployeeId missing\n", startOffset: 42, startLineNumber: 2, nextOffset: 100,
      fileSize: 400, hasPrevious: true, hasNext: true,
    });
    const user = userEvent.setup();
    render(<LogsPage csrfToken="csrf" />);

    await user.click(screen.getByRole("tab", { name: "日志检索" }));
    await user.selectOptions(await screen.findByRole("combobox", { name: "检索日志类型" }), "error");
    await user.type(screen.getByRole("textbox", { name: "检索关键字" }), "EmployeeId");
    await user.click(screen.getByRole("button", { name: "开始检索" }));
    expect(await screen.findByText(/EmployeeId missing/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "打开上下文" }));

    expect(screen.getByRole("tab", { name: "历史日志" })).toHaveAttribute("aria-selected", "true");
    await waitFor(() => expect(api.historyLogChunk).toHaveBeenCalledWith(historyFile.id, 42));
    await act(async () => resolveHistoryFiles({ files: [currentFile, historyFile], polledAt: "2026-09-26T10:00:00Z" }));
    await screen.findByRole("button", { name: /longshine\.error\.2026-09-25\.0\.log/ });
    expect(screen.getByRole("button", { name: /longshine\.error\.2026-09-25\.0\.log/ })).toHaveAttribute("aria-current", "true");
    expect(api.historyLogChunk).toHaveBeenLastCalledWith(historyFile.id, 42);
  });

  it("previews, saves and confirms independent cleanup rules", async () => {
    vi.spyOn(api, "logSources").mockResolvedValue({ sources: [], polledAt: "2026-09-26T10:00:00Z" });
    vi.spyOn(api, "logCleanup").mockResolvedValue({
      application: { enabled: false, retentionDays: 60, dailyTime: "00:00" },
      tomcat: { enabled: true, retentionDays: 30, dailyTime: "01:00" },
      applicationRoot: "/app/hr3/log_path", tomcatRoot: "/app/hr3/tomcat/logs",
      applicationNextRun: null, tomcatNextRun: "2026-09-27T01:00:00Z", recentRuns: [],
    });
    vi.spyOn(api, "previewLogCleanup").mockResolvedValue({
      scope: "app", root: "/app/hr3/log_path", scannedFiles: 8, skippedFiles: 6, candidateBytes: 4096,
      candidates: [
        { fileName: "longshine.error.2026-06-01.0.log", path: "/app/hr3/log_path/error/longshine.error.2026-06-01.0.log", sizeBytes: 2048, effectiveDate: "2026-06-01" },
        { fileName: "longshine.info.2026-06-01.0.log", path: "/app/hr3/log_path/info/longshine.info.2026-06-01.0.log", sizeBytes: 2048, effectiveDate: "2026-06-01" },
      ],
    });
    vi.spyOn(api, "saveLogCleanup").mockResolvedValue({
      application: { enabled: true, retentionDays: 45, dailyTime: "00:00" },
      tomcat: { enabled: true, retentionDays: 30, dailyTime: "01:00" },
      applicationRoot: "/app/hr3/log_path", tomcatRoot: "/app/hr3/tomcat/logs",
      applicationNextRun: "2026-09-27T00:00:00Z", tomcatNextRun: "2026-09-27T01:00:00Z", recentRuns: [],
    });
    vi.spyOn(api, "runLogCleanup").mockResolvedValue({
      id: "run-1", scope: "app", trigger: "MANUAL", status: "SUCCEEDED",
      startedAt: "2026-09-26T10:00:00Z", finishedAt: "2026-09-26T10:00:01Z",
      scannedFiles: 8, deletedFiles: 2, skippedFiles: 6, failedFiles: 0, releasedBytes: 4096, error: null,
    });
    const user = userEvent.setup();
    render(<LogsPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    await user.click(screen.getByRole("tab", { name: "清理设置" }));
    expect(await screen.findByRole("region", { name: "应用日志清理设置" })).toBeInTheDocument();
    await user.clear(screen.getByRole("spinbutton", { name: "应用日志保留天数" }));
    await user.type(screen.getByRole("spinbutton", { name: "应用日志保留天数" }), "45");
    await user.click(screen.getAllByRole("button", { name: "预览范围" })[0]);
    expect(await screen.findByText("2 个文件")).toBeInTheDocument();
    await user.click(screen.getAllByRole("button", { name: "保存设置" })[0]);
    await waitFor(() => expect(api.saveLogCleanup).toHaveBeenCalledWith("app",
      { enabled: false, retentionDays: 45, dailyTime: "00:00" }, "csrf", "window-a", "unlock"));

    await user.click(screen.getAllByRole("button", { name: "立即清理" })[0]);
    expect(screen.getByRole("dialog", { name: "确认清理应用日志" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "确认清理" }));
    await waitFor(() => expect(api.runLogCleanup).toHaveBeenCalledWith("app", 45, "csrf", "window-a", "unlock", true));
  });
});
