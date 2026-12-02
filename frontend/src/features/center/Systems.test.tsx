import { render, screen } from "@testing-library/react";
import { afterEach, expect, test, vi } from "vitest";
import { Systems } from "./Systems";

afterEach(() => vi.unstubAllGlobals());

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
