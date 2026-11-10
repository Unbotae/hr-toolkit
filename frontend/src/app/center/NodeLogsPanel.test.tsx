import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { NodeLogChunk, NodeLogCatalog } from "../../api/center";
import { NodeLogsPanel } from "./NodeLogsPanel";
import { StrictMode } from "react";

const first = "11111111-1111-4111-8111-111111111111", second = "22222222-2222-4222-8222-222222222222";
const bytes = (text: string) => new TextEncoder().encode(text);
const catalog = (nodeId = "a", ids = [first]): NodeLogCatalog => ({ nodeId, roots: [{ id: "application", available: true }],
  sources: ids.map((id, index) => ({ id, rootId: "application", name: `文件${index}.log`, size: 6, modifiedAt: 1000 })), truncated: false, nextCursor: null });
const chunk = (nodeId: string, sourceId: string, start: number, data: Uint8Array, size = start + data.length, truncated = false): NodeLogChunk => ({
  nodeId, sourceId, startOffset: start, nextOffset: start + data.length, size, eof: start + data.length >= size, truncated,
  dataBase64: btoa(String.fromCharCode(...data)),
});
function api() { return { logHistory: vi.fn(), logReopen: vi.fn(), logCatalog: vi.fn().mockResolvedValue(catalog()), logChunk: vi.fn().mockResolvedValue(chunk("a", first, 0, bytes("hello"))) }; }
afterEach(() => { cleanup(); vi.useRealTimers(); vi.restoreAllMocks(); });

describe("node scoped log panel", () => {
  it("renders log text literally and never provides arbitrary file or cleanup controls", async () => {
    const source = api(); source.logChunk.mockResolvedValue(chunk("a", first, 0, bytes("<script>unsafe</script>")));
    const { container } = render(<NodeLogsPanel api={source} nodeId="a" />);
    expect(await screen.findByText("<script>unsafe</script>")).toBeInTheDocument();
    expect(container.querySelector("script")).toBeNull();
    expect(source.logChunk).toHaveBeenCalledWith("a", first, -1, 4096);
    expect(screen.queryByRole("button", { name: /自定义|清理|上传/ })).not.toBeInTheDocument();
  });

  it("preserves a Chinese character split across byte fragments", async () => {
    const source = api();
    source.logChunk.mockResolvedValueOnce(chunk("a", first, 0, new Uint8Array([0xe4, 0xb8]), 6))
      .mockResolvedValueOnce(chunk("a", first, 2, new Uint8Array([0xad, 0xe6, 0x96, 0x87]), 6));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await waitFor(() => expect(source.logChunk).toHaveBeenCalledTimes(1));
    await waitFor(() => expect(screen.getByRole("button", { name: "读取新内容" })).toBeEnabled());
    await userEvent.click(screen.getByRole("button", { name: "读取新内容" }));
    await waitFor(() => expect(screen.getByRole("region", { name: "日志内容" })).toHaveTextContent("中文"));
    expect(screen.getByRole("region", { name: "日志内容" }).textContent).not.toContain("�");
  });

  it("discards late content from a previous node", async () => {
    let finish!: (value: NodeLogChunk) => void;
    const source = api(); source.logCatalog.mockImplementation(async (id: string) => catalog(id, id === "a" ? [first] : [second]));
    source.logChunk.mockImplementation((id: string) => id === "a" ? new Promise<NodeLogChunk>(resolve => { finish = resolve; })
      : Promise.resolve(chunk("b", second, 0, bytes("NODE_B"))));
    const view = render(<NodeLogsPanel api={source} nodeId="a" />);
    await waitFor(() => expect(source.logChunk).toHaveBeenCalledWith("a", first, -1, 4096));
    view.rerender(<NodeLogsPanel api={source} nodeId="b" />);
    expect(await screen.findByText("NODE_B")).toBeInTheDocument();
    await act(async () => finish(chunk("a", first, 0, bytes("NODE_A"))));
    expect(screen.queryByText("NODE_A")).not.toBeInTheDocument();
    expect(screen.getByRole("region", { name: "日志内容" })).toHaveTextContent("NODE_B");
  });

  it("discards a previous source response even on the same node", async () => {
    let finish!: (value: NodeLogChunk) => void;
    const source = api(); source.logCatalog.mockResolvedValue(catalog("a", [first, second]));
    source.logChunk.mockImplementation((_node: string, id: string) => id === first ? new Promise<NodeLogChunk>(resolve => { finish = resolve; })
      : Promise.resolve(chunk("a", second, 0, bytes("SECOND"))));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await waitFor(() => expect(source.logChunk).toHaveBeenCalledWith("a", first, -1, 4096));
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "日志文件" }), second);
    expect(await screen.findByText("SECOND")).toBeInTheDocument();
    await act(async () => finish(chunk("a", first, 0, bytes("FIRST"))));
    expect(screen.queryByText("FIRST")).not.toBeInTheDocument();
  });

  it("resets text and decoder when the node reports actual copy truncation", async () => {
    const source = api(); source.logChunk.mockResolvedValueOnce(chunk("a", first, 0, bytes("旧旧")))
      .mockResolvedValueOnce(chunk("a", first, 0, bytes("新"), 3, true));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    expect(await screen.findByText("旧旧")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "读取新内容" }));
    expect(await screen.findByText("新")).toBeInTheDocument(); expect(screen.queryByText("旧旧")).not.toBeInTheDocument();
  });

  it("distinguishes no configured roots from an unavailable root", async () => {
    const source = api(); source.logCatalog.mockResolvedValue({ nodeId: "a", roots: [], sources: [], truncated: false, nextCursor: null });
    const view = render(<NodeLogsPanel api={source} nodeId="a" />);
    expect(await screen.findByText("节点尚未配置日志目录")).toBeInTheDocument();
    source.logCatalog.mockResolvedValue({ nodeId: "b", roots: [{ id: "application", available: false, message: "日志目录不可用" }], sources: [], truncated: false, nextCursor: null });
    view.rerender(<NodeLogsPanel api={source} nodeId="b" />);
    expect(await screen.findByText(/日志目录不可用/)).toBeInTheDocument();
  });

  it("starts only the current stream through StrictMode setup and cleanup", async () => {
    const source = api(); render(<StrictMode><NodeLogsPanel api={source} nodeId="a" /></StrictMode>);
    expect(await screen.findByText("hello")).toBeInTheDocument();
    expect(source.logChunk).toHaveBeenCalledTimes(1);
  });

  it("locally decodes the displayed bytes after changing its encoding", async () => {
    const source = api(); source.logChunk.mockResolvedValue(chunk("a", first, 0, new Uint8Array([0xd6, 0xd0])));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await waitFor(() => expect(source.logChunk).toHaveBeenCalledTimes(1));
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "文本编码" }), "gb18030");
    expect(await screen.findByText("中")).toBeInTheDocument();
    expect(source.logChunk).toHaveBeenCalledTimes(1);
  });

  it("retains both chunks after an empty EOF poll without encoding rereads", async () => {
    const source = api(); source.logChunk
      .mockResolvedValueOnce(chunk("a", first, 0, new Uint8Array([0xd6, 0xd0]), 4))
      .mockResolvedValueOnce(chunk("a", first, 2, new Uint8Array([0xce, 0xc4]), 4))
      .mockResolvedValue(chunk("a", first, 4, new Uint8Array(), 4));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await waitFor(() => expect(screen.getByRole("button", { name: "读取新内容" })).toBeEnabled());
    await userEvent.click(screen.getByRole("button", { name: "读取新内容" }));
    await userEvent.click(screen.getByRole("button", { name: "读取新内容" }));
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "文本编码" }), "gb18030");
    expect(await screen.findByText("中文")).toBeInTheDocument();
    expect(source.logChunk).toHaveBeenCalledTimes(3);
    await userEvent.click(screen.getByRole("button", { name: "读取新内容" }));
    expect(source.logChunk).toHaveBeenLastCalledWith("a", first, 4, 4096);
  });

  it("blocks encoding and tracking resets while a head read is in flight", async () => {
    const source = api(); source.logChunk.mockResolvedValueOnce(chunk("a", first, 0, bytes("hello")))
      .mockImplementation(() => new Promise(() => {}));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await screen.findByText("hello");
    await userEvent.click(screen.getByRole("button", { name: "从头读取" }));
    expect(screen.getByRole("combobox", { name: "文本编码" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "开始跟踪" })).toBeDisabled();
    await userEvent.click(screen.getByRole("button", { name: "开始跟踪" }));
    expect(source.logChunk).toHaveBeenCalledTimes(2);
  });

  it("keeps a GB18030 partial character across a local encoding change and subsequent reads", async () => {
    const source = api(); source.logChunk.mockResolvedValueOnce(chunk("a", first, 0, new Uint8Array([0xd6]), 4))
      .mockResolvedValueOnce(chunk("a", first, 1, new Uint8Array([0xd0, 0xce]), 4))
      .mockResolvedValueOnce(chunk("a", first, 3, new Uint8Array([0xc4]), 4));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await waitFor(() => expect(screen.getByRole("button", { name: "读取新内容" })).toBeEnabled());
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "文本编码" }), "gb18030");
    expect(source.logChunk).toHaveBeenCalledTimes(1);
    await userEvent.click(screen.getByRole("button", { name: "读取新内容" }));
    expect(await screen.findByText("中")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "读取新内容" }));
    expect(await screen.findByText("中文")).toBeInTheDocument();
  });

  it("caps the text through prolonged polling and local encoding changes", async () => {
    vi.useFakeTimers(); const source = api(); let offset = 0;
    source.logChunk.mockImplementation(async () => {
      const result = chunk("a", first, offset, bytes("x".repeat(4096)));
      offset = result.nextOffset; return result;
    });
    await act(async () => { render(<NodeLogsPanel api={source} nodeId="a" />); });
    await act(async () => { await vi.advanceTimersByTimeAsync(520_000); });
    expect(screen.getByRole("region", { name: "日志内容" }).textContent).toBe("x".repeat(262_144));
    const calls = source.logChunk.mock.calls.length;
    fireEvent.change(screen.getByRole("combobox", { name: "文本编码" }), { target: { value: "gb18030" } });
    expect(screen.getByRole("region", { name: "日志内容" }).textContent).toBe("x".repeat(262_144));
    expect(source.logChunk).toHaveBeenCalledTimes(calls);
  });

  it("does not issue overlapping poll requests", async () => {
    vi.useFakeTimers(); const source = api(); source.logChunk.mockImplementation(() => new Promise(() => {}));
    await act(async () => { render(<NodeLogsPanel api={source} nodeId="a" />); });
    expect(source.logChunk).toHaveBeenCalledTimes(1);
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000); });
    expect(source.logChunk).toHaveBeenCalledTimes(1);
  });

  it("retries an interrupted read after a user refreshes the unchanged source catalog", async () => {
    const source = api(); source.logChunk.mockRejectedValueOnce(new Error("network interrupted"))
      .mockResolvedValueOnce(chunk("a", first, 0, bytes("recovered")));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await screen.findByRole("alert");
    await userEvent.click(screen.getByRole("button", { name: "刷新来源" }));
    expect(await screen.findByText("recovered")).toBeInTheDocument();
    expect(source.logChunk).toHaveBeenCalledTimes(2);
  });
});
describe("catalog pagination", () => {
  const cursor = "33333333-3333-4333-8333-333333333333", next = "44444444-4444-4444-8444-444444444444";
  it("appends deduplicated options after a sparse page and preserves the displayed log", async () => {
    const source = api();
    const logCatalog = vi.fn()
      .mockResolvedValueOnce({ ...catalog(), nextCursor: cursor })
      .mockResolvedValueOnce({ ...catalog("a", []), nextCursor: next })
      .mockResolvedValueOnce({ ...catalog("a", [first, second]), nextCursor: null });
    render(<NodeLogsPanel api={{ ...source, logCatalog }} nodeId="a" />);
    await screen.findByText("hello");
    await userEvent.click(screen.getByRole("button", { name: "加载更多日志文件" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "加载更多日志文件" })).toBeEnabled());
    await userEvent.click(screen.getByRole("button", { name: "加载更多日志文件" }));
    expect(await screen.findByRole("option", { name: "文件1.log" })).toHaveValue(second);
    expect(screen.getAllByRole("option", { name: "文件0.log" })).toHaveLength(1);
    expect(screen.getByRole("combobox", { name: "日志文件" })).toHaveValue(first);
    expect(screen.getByText("hello")).toBeInTheDocument();
    expect(screen.queryByText("仅显示部分日志来源")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "加载更多日志文件" })).not.toBeInTheDocument();
    expect(logCatalog.mock.calls).toEqual([["a"], ["a", cursor], ["a", next]]);
  });
  it("shows an expired cursor and starts a fresh catalog only on explicit refresh", async () => {
    const source = api();
    const logCatalog = vi.fn()
      .mockResolvedValueOnce({ ...catalog(), nextCursor: cursor })
      .mockRejectedValueOnce(Object.assign(new Error(), { code: "NODE_LOG_CATALOG_CURSOR_EXPIRED" }))
      .mockResolvedValueOnce({ ...catalog(), nextCursor: next });
    render(<NodeLogsPanel api={{ ...source, logCatalog }} nodeId="a" />);
    await userEvent.click(await screen.findByRole("button", { name: "加载更多日志文件" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("目录已失效");
    expect(screen.getByText("hello")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "加载更多日志文件" })).not.toBeInTheDocument();
    expect(logCatalog.mock.calls).toEqual([["a"], ["a", cursor]]);
    await userEvent.click(screen.getByRole("button", { name: "刷新来源" }));
    expect(await screen.findByRole("button", { name: "加载更多日志文件" })).toBeEnabled();
    expect(logCatalog.mock.calls).toEqual([["a"], ["a", cursor], ["a"]]);
  });
  it("discards a late catalog continuation after a node switch", async () => {
    const source = api();
    let finish!: (page: NodeLogCatalog) => void;
    const logCatalog = vi.fn().mockImplementation((id: string, after?: string) =>
      after ? new Promise(resolve => { finish = resolve; }) : Promise.resolve({ ...catalog(id, id === "a" ? [first] : []), nextCursor: id === "a" ? cursor : null }));
    const logApi = { ...source, logCatalog };
    const view = render(<NodeLogsPanel api={logApi} nodeId="a" />);
    await userEvent.click(await screen.findByRole("button", { name: "加载更多日志文件" }));
    expect(screen.getByRole("button", { name: "加载更多日志文件" })).toBeDisabled();
    view.rerender(<NodeLogsPanel api={logApi} nodeId="b" />);
    await act(async () => finish({ ...catalog("a", [first, second]), nextCursor: next }));
    expect(screen.queryByRole("option", { name: "文件1.log" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "加载更多日志文件" })).not.toBeInTheDocument();
    expect(logCatalog.mock.calls).toEqual([["a"], ["a", cursor], ["b"]]);
  });
});
describe("refreshing a later-page selection", () => {
  const cursor = "33333333-3333-4333-8333-333333333333";
  const fresh = "44444444-4444-4444-8444-444444444444";
  const replacement = "55555555-5555-4555-8555-555555555555";
  it.each(["same file", "replacement", "missing"] as const)("handles a selected source after an expired catalog: %s", async (outcome) => {
    const source = api();
    const finalPage = catalog("a", outcome === "missing" ? [] : [first, outcome === "same file" ? second : replacement]);
    source.logCatalog
      .mockResolvedValueOnce({ ...catalog(), nextCursor: cursor })
      .mockResolvedValueOnce({ ...catalog("a", [first, second]), nextCursor: fresh })
      .mockRejectedValueOnce(Object.assign(new Error(), { code: "NODE_LOG_CATALOG_CURSOR_EXPIRED" }))
      .mockResolvedValueOnce({ ...catalog(), nextCursor: cursor })
      .mockResolvedValueOnce(finalPage);
    source.logChunk.mockImplementation(async (id: string, file: string) => chunk(id, file, 0, bytes(file === first ? "FIRST" : file === second ? "SECOND" : "REPLACEMENT")));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await screen.findByText("FIRST");
    await userEvent.click(screen.getByRole("button", { name: "暂停跟踪" }));
    const picker = screen.getByRole("combobox", { name: "日志文件" });
    await userEvent.click(screen.getByRole("button", { name: "加载更多日志文件" }));
    await userEvent.selectOptions(picker, second);
    await screen.findByText("SECOND");
    await userEvent.click(screen.getByRole("button", { name: "加载更多日志文件" }));
    await screen.findByText(/日志目录已失效/);
    await userEvent.click(screen.getByRole("button", { name: "刷新来源" }));
    expect(picker).toHaveValue(second);
    expect(screen.getByText("SECOND")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "读取新内容" })).toBeDisabled();
    await userEvent.click(screen.getByRole("button", { name: "加载更多日志文件" }));
    if (outcome === "same file") {
      expect(picker).toHaveValue(second);
      expect(screen.getByText("SECOND")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "读取新内容" })).toBeEnabled();
      expect(source.logChunk).toHaveBeenCalledTimes(2);
    } else if (outcome === "replacement") {
      expect(picker).toHaveValue(replacement);
      expect(await screen.findByText("REPLACEMENT")).toBeInTheDocument();
      expect(source.logChunk).toHaveBeenCalledTimes(3);
    } else {
      expect(picker).toHaveValue("");
      expect(await screen.findByText("原日志文件未找到，请重新选择日志文件")).toBeInTheDocument();
      expect(source.logChunk).toHaveBeenCalledTimes(2);
      await userEvent.selectOptions(picker, first);
      expect(await screen.findByText("FIRST")).toBeInTheDocument();
    }
  });
});

describe("pinned node log history", () => {
  const version = "1".repeat(64);
  const open = async () => userEvent.click(await screen.findByRole("button", { name: "历史日志" }));

  it.each([
    { encoding: "utf-8", parts: [[0xe4, 0xb8], [0xad]] },
    { encoding: "gb18030", parts: [[0xd6], [0xd0]] },
  ])("decodes split $encoding characters and finds a literal term across pages", async ({ encoding, parts }) => {
    const source = api();
    const pageSize = 32768;
    const file = new Uint8Array(pageSize + parts[1].length + 3).fill(32);
    file.set([91, ...parts[0]], pageSize - parts[0].length - 1);
    file.set([...parts[1], 93, 46, 42], pageSize);
    source.logHistory.mockImplementation(async (_node: string, id: string, offset: number, limit: number) => ({
      ...chunk("a", id, offset, file.slice(offset, offset + limit), file.length), version,
    }));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await screen.findByText("hello");
    await open();
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "文本编码" }), encoding);
    await userEvent.click(screen.getByRole("button", { name: "下一页" }));
    expect(await screen.findByText("中].*")).toBeInTheDocument();
    fireEvent.change(screen.getByRole("searchbox"), { target: { value: "[中].*" } });
    await userEvent.click(screen.getByRole("button", { name: "查找" }));
    expect(await screen.findByText("[中].*", { selector: "mark" })).toBeInTheDocument();
    expect(source.logHistory).toHaveBeenCalledWith("a", first, pageSize, pageSize, version, expect.any(AbortSignal));
  });

  it("cancels pending history when returning to live and ignores late bytes", async () => {
    const source = api();
    let finish!: (result: unknown) => void;
    source.logHistory.mockReturnValue(new Promise(resolve => { finish = resolve; }));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await screen.findByText("hello");
    await open();
    const signal = source.logHistory.mock.calls[0][5] as AbortSignal;
    await userEvent.click(screen.getByRole("button", { name: "实时日志" }));
    expect(signal.aborted).toBe(true);
    await act(async () => finish({ ...chunk("a", first, 0, bytes("late-history")), version }));
    expect(screen.queryByText("late-history")).not.toBeInTheDocument();
  });

  it("retries a pending replacement after a rename gap", async () => {
    const source = api();
    source.logChunk.mockResolvedValueOnce(chunk("a", first, 0, bytes("old")))
      .mockRejectedValueOnce({ code: "NODE_LOG_SOURCE_CHANGED" })
      .mockResolvedValueOnce(chunk("a", second, 0, bytes("replacement")));
    source.logReopen.mockRejectedValueOnce({ code: "NODE_LOG_SOURCE_PENDING" })
      .mockResolvedValueOnce({ nodeId: "a", previousSourceId: first, source: { ...catalog().sources[0], id: second } });
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await screen.findByText("old");
    fireEvent.click(screen.getByRole("button", { name: "读取新内容" }));
    expect(await screen.findByText("replacement")).toBeInTheDocument();
    expect(source.logReopen).toHaveBeenCalledTimes(2);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("cancels rename-gap retries when switching to history mode", async () => {
    const source = api();
    source.logChunk.mockResolvedValueOnce(chunk("a", first, 0, bytes("old")))
      .mockRejectedValue({ code: "NODE_LOG_SOURCE_CHANGED" });
    source.logReopen.mockRejectedValue({ code: "NODE_LOG_SOURCE_PENDING" });
    source.logHistory.mockResolvedValue({ ...chunk("a", first, 0, bytes("history")), version });
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await screen.findByText("old");
    vi.useFakeTimers();
    await act(async () => { fireEvent.click(screen.getByRole("button", { name: "读取新内容" })); });
    expect(source.logReopen).toHaveBeenCalledTimes(1);
    await act(async () => { fireEvent.click(screen.getByRole("button", { name: "历史日志" })); });
    await act(async () => { await vi.advanceTimersByTimeAsync(4500); });
    expect(source.logReopen).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("region", { name: "历史日志内容" })).toHaveTextContent("history");
  });
  it("reopens a rotated live file with a clean stream and reports the replacement", async () => {
    const source = api();
    source.logChunk.mockResolvedValueOnce(chunk("a", first, 0, bytes("old")))
      .mockRejectedValueOnce({ code: "NODE_LOG_SOURCE_CHANGED" })
      .mockResolvedValueOnce(chunk("a", second, 0, bytes("replacement")));
    source.logReopen.mockResolvedValue({ nodeId: "a", previousSourceId: first,
      source: { ...catalog().sources[0], id: second } });
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await screen.findByText("old");
    await userEvent.click(screen.getByRole("button", { name: "读取新内容" }));
    expect(await screen.findByText("replacement")).toBeInTheDocument();
    expect(screen.queryByText("old")).not.toBeInTheDocument();
    expect(screen.getByText(/日志已轮转/)).toBeInTheDocument();
    expect(source.logChunk).toHaveBeenLastCalledWith("a", second, 0, 4096);
  });

  it("checks at most 1 MiB per search action and resumes at the pinned cursor", async () => {
    const source = api();
    const size = 1024 * 1024 + 3;
    source.logHistory.mockImplementation(async (_node: string, id: string, offset: number, limit: number) => ({
      ...chunk("a", id, offset, offset < 1024 * 1024 ? new Uint8Array(limit).fill(32) : bytes("end"), size), version,
    }));
    render(<NodeLogsPanel api={source} nodeId="a" />);
    await screen.findByText("hello");
    await open();
    fireEvent.change(screen.getByRole("searchbox"), { target: { value: "end" } });
    await userEvent.click(screen.getByRole("button", { name: "查找" }));
    await screen.findByText(/本次已查找 1 MiB/);
    expect(source.logHistory).toHaveBeenCalledTimes(33);
    expect(source.logHistory.mock.calls.slice(1).every(call => call[4] === version)).toBe(true);
    await userEvent.click(screen.getByRole("button", { name: "继续查找" }));
    expect(await screen.findByText("end", { selector: "mark" })).toBeInTheDocument();
    expect(source.logHistory).toHaveBeenLastCalledWith("a", first, 1024 * 1024, 32768, version, expect.any(AbortSignal));
  });

  it("only saves the full pinned original bytes after EOF", async () => {
    const source = api();
    const original = new Uint8Array(32769).fill(0xff);
    source.logHistory.mockImplementation(async (_node: string, id: string, offset: number, limit: number) => ({
      ...chunk("a", id, offset, original.slice(offset, offset + limit), original.length), version,
    }));
    const blobUrl = vi.fn().mockReturnValue("blob:download");
    const revoke = vi.fn();
    const originalCreate = URL.createObjectURL;
    const originalRevoke = URL.revokeObjectURL;
    URL.createObjectURL = blobUrl;
    URL.revokeObjectURL = revoke;
    const click = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
    try {
      render(<NodeLogsPanel api={source} nodeId="a" />);
      await screen.findByText("hello");
      await open();
      await userEvent.click(screen.getByRole("button", { name: "下载完整文件" }));
      await waitFor(() => expect(click).toHaveBeenCalledTimes(1));
      expect(blobUrl.mock.calls[0][0].size).toBe(original.length);
      expect(source.logHistory.mock.calls.map(call => [call[2], call[4]])).toEqual([[0, undefined], [0, version], [32768, version]]);
      await waitFor(() => expect(revoke).toHaveBeenCalledWith("blob:download"));
    } finally {
      URL.createObjectURL = originalCreate;
      URL.revokeObjectURL = originalRevoke;
    }
  });
});
