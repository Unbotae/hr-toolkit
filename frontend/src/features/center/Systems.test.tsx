import userEvent from "@testing-library/user-event";
import { centerApi } from "./centerClient";
import { act, render, screen } from "@testing-library/react";
import { afterEach, expect, test, vi } from "vitest";
import { Systems } from "./Systems";

afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

test("shows actual recent upgrades and keeps a disconnected node outside its workbench", async () => {
  const fetch = vi.fn().mockResolvedValue(new Response(JSON.stringify({
    nodes: [],
    records: [{ id: "row1", nodeId: "00000000-0000-0000-0000-000000000001", nodeName: "人事一", packageName: "人事正式版.zip", status: "SUCCEEDED", startedAt: "2026-12-01T01:02:03Z" }],
  })));
  vi.stubGlobal("fetch", fetch);
  render(<Systems nodes={[{id:"00000000-0000-0000-0000-000000000001", name:"人事一", address:"https://localhost:42001",registered:true,online:false}]} csrf="" busy={false} refresh={vi.fn()} onIssued={vi.fn()} recoverErrors={{}} />);
  await screen.findByText("人事正式版.zip");
  expect(screen.getByText("成功")).toBeInTheDocument();
  expect(screen.getByRole("button",{name:"进入工作台"})).toBeDisabled();
  expect(screen.getByRole("link",{name:"全部升级记录"})).toHaveAttribute("href","#/site/upgrades");
});

test("keeps the installer prompt visible until the browser can save, then allows retry", async () => {
  vi.stubGlobal("fetch", vi.fn().mockResolvedValue(Response.json({ records: [] })));
  let fail!: (reason: Error) => void;
  const request = vi.spyOn(centerApi, "installer").mockImplementation(() => new Promise((_, reject) => { fail = reject; }));
  const node = { id: "a", name: "HR", address: "https://127.0.0.1:18081", registered: false, online: false };
  const user = userEvent.setup();
  render(<Systems nodes={[node]} csrf="test" busy={false} refresh={vi.fn()} onIssued={vi.fn()} recoverErrors={{}} />);
  const button = screen.getByRole("button", {name: "下载安装包"});
  await user.click(button);
  expect(screen.getByRole("status")).toHaveTextContent("请等待浏览器开始下载，请勿重复点击");
  act(() => request.mock.calls[0][2]?.(1572864));
  expect(screen.getByText(/已接收 1.5 MB/)).toBeVisible();
  expect(button).toHaveTextContent("准备下载中");
  expect(button).toBeDisabled();
  await user.click(button);
  expect(request).toHaveBeenCalledTimes(1);
  await act(async () => fail(new Error("下载中断")));
  expect(screen.queryByRole("status")).toBeNull();
  expect(screen.getByText("下载中断")).toBeVisible();
  expect(button).toBeEnabled();
});
