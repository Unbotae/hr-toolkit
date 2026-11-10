import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { NodeLogChunk, NodeLogSources } from "../../api/center";
import { NodeLogsPanel } from "./NodeLogsPanel";
import { StrictMode } from "react";

const first = "11111111-1111-4111-8111-111111111111", second = "22222222-2222-4222-8222-222222222222";
const bytes = (text: string) => new TextEncoder().encode(text);
const catalog = (nodeId = "a", ids = [first]): NodeLogSources => ({ nodeId, roots: [{ id: "application", available: true }],
  sources: ids.map((id, index) => ({ id, rootId: "application", name: `文件${index}.log`, size: 6, modifiedAt: 1000 })), truncated: false });
const chunk = (nodeId: string, sourceId: string, start: number, data: Uint8Array, size = start + data.length, truncated = false): NodeLogChunk => ({
  nodeId, sourceId, startOffset: start, nextOffset: start + data.length, size, eof: start + data.length >= size, truncated,
  dataBase64: btoa(String.fromCharCode(...data)),
});
function api() { return { logSources: vi.fn().mockResolvedValue(catalog()), logChunk: vi.fn().mockResolvedValue(chunk("a", first, 0, bytes("hello"))) }; }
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
    const source = api(); source.logSources.mockImplementation(async (id: string) => catalog(id, id === "a" ? [first] : [second]));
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
    const source = api(); source.logSources.mockResolvedValue(catalog("a", [first, second]));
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
    const source = api(); source.logSources.mockResolvedValue({ nodeId: "a", roots: [], sources: [], truncated: false });
    const view = render(<NodeLogsPanel api={source} nodeId="a" />);
    expect(await screen.findByText("节点尚未配置日志目录")).toBeInTheDocument();
    source.logSources.mockResolvedValue({ nodeId: "b", roots: [{ id: "application", available: false, message: "日志目录不可用" }], sources: [], truncated: false });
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
