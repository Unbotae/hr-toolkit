import {
  render,
  screen,
  within,
  waitFor,
  fireEvent,
} from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { CrossNodeSearch } from "./CrossNodeSearch";
import { nodeLogs, type LogNode } from "./centerLogClient";
import type { LogSearchView } from "../../api/client";
const a = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  b = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const nodes: LogNode[] = [a, b].map((id, i) => ({
  id,
  name: i ? "系统乙" : "系统甲",
  address: `https://127.0.0.1:${18443 + i}`,
  registered: true,
  available: true,
  reason: "",
  canConfigure: false,
}));
const hit = {
  fileId: "managed:shared",
  fileName: "current.log",
  offset: 12,
  lineNumber: 2,
  line: "关键字",
  logDate: "2026-12-03",
  before: "上一行",
  after: "下一行",
  timestamp: null,
};
const view = (state: string) =>
  ({
    id: "job1",
    state,
    scannedFiles: 1,
    totalFiles: 1,
    matches: [hit],
    truncated: false,
    error: null,
  }) as LogSearchView;
function stubClient(state: string) {
  return {
    ...nodeLogs("", a),
    historyLogFiles: vi.fn().mockResolvedValue({ files: [{ type: "error" }] }),
    startLogSearch: vi.fn().mockResolvedValue(view(state)),
    logSearchView: vi.fn().mockResolvedValue(view("STOPPED")),
    stopLogSearch: vi.fn().mockResolvedValue(view("STOPPING")),
  };
}
async function find() {
  fireEvent.change(await screen.findByLabelText("检索关键字"), {
    target: { value: "关键字" },
  });
  await waitFor(() =>
    expect(screen.getByRole("button", { name: "检索" })).toBeEnabled(),
  );
  fireEvent.click(screen.getByRole("button", { name: "检索" }));
}
test("one query preserves node identity when opening identical file and offset", async () => {
  const x = stubClient("COMPLETED"),
    y = stubClient("COMPLETED"),
    open = vi.fn();
  render(
    <CrossNodeSearch
      nodes={nodes}
      client={(id) => (id === a ? x : y)}
      csrfToken="token"
      onOpen={open}
    />,
  );
  await find();
  const section = await screen.findByRole("region", { name: "系统乙检索结果" });
  expect(within(section).getByText("连接端点：127.0.0.1:18444")).toBeVisible();
  fireEvent.click(await within(section).findByText("打开上下文"));
  expect(open).toHaveBeenCalledWith(nodes[1], hit);
  expect(x.startLogSearch).toHaveBeenCalledOnce();
  expect(y.startLogSearch).toHaveBeenCalledOnce();
});
test("a stop acknowledgement remains pending until each node reports STOPPED", async () => {
  const x = stubClient("RUNNING");
  let complete!: (v: LogSearchView) => void;
  x.logSearchView.mockImplementation(
    () =>
      new Promise((r) => {
        complete = r;
      }),
  );
  render(
    <CrossNodeSearch
      nodes={[nodes[0]]}
      client={() => x}
      csrfToken="token"
      onOpen={() => {}}
    />,
  );
  await find();
  await screen.findByText(/正在检索.*个文件/);
  fireEvent.click(screen.getByRole("button", { name: "停止" }));
  await waitFor(() => expect(x.stopLogSearch).toHaveBeenCalled());
  expect(screen.queryByText(/已停止/)).not.toBeInTheDocument();
  await waitFor(() => expect(x.logSearchView).toHaveBeenCalled());
  complete(view("STOPPED"));
  expect(await screen.findByText(/已停止/)).toBeInTheDocument();
});

test("节点入口默认只检索当前服务器，可手动扩大范围", async () => {
  const first = stubClient("COMPLETED");
  const second = stubClient("COMPLETED");
  render(<CrossNodeSearch initialScope={b} nodes={nodes} client={(id) => id === a ? first : second}
    csrfToken="token" onOpen={() => {}} />);
  expect(screen.getByLabelText("检索范围")).toHaveValue(b);
  await find();
  await screen.findByRole("region", { name: "系统乙检索结果" });
  expect(first.startLogSearch).not.toHaveBeenCalled();
  expect(second.startLogSearch).toHaveBeenCalledOnce();
  await waitFor(() => expect(screen.getByLabelText("检索范围")).toBeEnabled());
  fireEvent.change(screen.getByLabelText("检索范围"), { target: { value: "" } });
  await find();
  await screen.findByRole("region", { name: "系统甲检索结果" });
  expect(first.startLogSearch).toHaveBeenCalledOnce();
});
