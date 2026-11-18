import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, useLocation } from "react-router-dom";
import { afterEach, expect, it, vi } from "vitest";
import { createCenterApi } from "../../api/center";
import { MaintenanceBatchPackagePage } from "./MaintenanceBatchPackagePage";

afterEach(() => vi.unstubAllGlobals());

it("reuses the same plan after a lost response and stops submitting after the next target fails", async () => {
  const plans: { batchId: string; source: { sha256: string; sizeBytes: number };
    targets: { entryNodeId: string; targetId: string; settingsRevision: number }[] }[] = [];
  let submissions = 0, closures = 0;
  const sha256 = "a".repeat(64);
  const json = (value: unknown) => new Response(JSON.stringify(value));
  const fetcher = vi.fn(async (input: string, init?: RequestInit) => {
    const path = String(input);
    if (path.endsWith("/api/nodes")) return json([{ id: "a", name: "应用 A" }, { id: "b", name: "应用 B" }, { id: "c", name: "应用 C" }]);
    if (path.endsWith("-targets")) return json({ targets: [{ targetId: "web", settingsRevision: 8 }] });
    if (path.endsWith("-versions")) return json({ versions: [{ sha256, sizeBytes: 2048, name: "webapp.zip" }] });
    if (path.endsWith("/unlock")) return json({ unlocked: true, unlockToken: "test-proof" });
    if (path.endsWith("/package-batches/frontend")) {
      plans.push(JSON.parse(String(init?.body)));
      if (plans.length === 1) throw new Error("模拟回执丢失");
      return json({ batchId: plans[0].batchId });
    }
    if (path.includes("/steps/")) {
      expect(path.endsWith("/steps/" + submissions)).toBe(true);
      expect(JSON.parse(String(init?.body)).entryNodeId).toBe(plans[0].targets[submissions].entryNodeId);
      submissions++;
      return json({ taskId: "task-" + submissions });
    }
    if (path.endsWith("/close")) {
      expect(init?.method).toBe("POST");
      closures++;
      return json({ batchId: plans[0].batchId });
    }
    if (path.endsWith(plans[0]?.batchId)) return json({
      batchId: plans[0].batchId, source: plans[0].source, status: closures ? "CLOSED" : submissions === 2 ? "PAUSED" : "READY",
      steps: plans[0].targets.map((target, position) => ({ ...target, position,
        status: submissions > position ? position === 0 ? "SUCCEEDED" : "FAILED_SAFE" : "WAITING" })),
    });
    throw new Error(path);
  });
  vi.stubGlobal("fetch", fetcher);
  const api = createCenterApi("batch-fixture-csrf");
  function Location() { return <output aria-label="当前地址">{useLocation().search}</output>; }
  const mount = (path: string) => render(<MemoryRouter initialEntries={[path]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
    <MaintenanceBatchPackagePage api={api} csrfToken="batch-fixture-csrf" kinds={["frontend"]} /><Location />
  </MemoryRouter>);
  const initial = mount("/operations/batch-packages");
  await screen.findByRole("option", { name: /webapp.zip/ });
  const add = screen.getByRole("button", { name: "加入批次" });
  fireEvent.click(add);
  fireEvent.click(add);
  fireEvent.click(add);
  const ordered = within(screen.getByRole("list", { name: "执行顺序" })).getAllByRole("listitem");
  fireEvent.click(within(ordered[1]).getByRole("button", { name: "上移" }));
  const create = screen.getByRole("button", { name: "创建批次" });
  fireEvent.click(create);
  fireEvent.change(screen.getByLabelText("二级密码"), { target: { value: "fixture-password" } });
  fireEvent.click(create);
  await screen.findByRole("alert", { name: "" });
  expect(screen.getByRole("alert")).toHaveTextContent("模拟回执丢失");
  fireEvent.click(create);
  await screen.findByText("可提交下一台");
  expect(plans).toHaveLength(2);
  expect(plans[0]).toEqual(plans[1]);
  expect(plans[0].targets.map(target => target.entryNodeId)).toEqual(["b", "a", "c"]);
  expect(submissions).toBe(0);
  fireEvent.click(screen.getByRole("button", { name: "确认发布下一台" }));
  await screen.findByText("发布成功");
  const saved = screen.getByLabelText("当前地址").textContent;
  initial.unmount();
  mount("/operations/batch-packages" + saved);
  fireEvent.click(await screen.findByRole("button", { name: "确认发布下一台" }));
  await screen.findByText("批次已暂停");
  expect(screen.getByText("尚未提交")).toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "确认发布下一台" })).toBeNull();
  await waitFor(() => expect(submissions).toBe(2));
  fireEvent.click(screen.getByRole("button", { name: "关闭批次" }));
  expect(closures).toBe(0);
  fireEvent.click(screen.getByRole("button", { name: "确认关闭批次" }));
  await screen.findByText("批次已关闭");
  expect(screen.getByText("发布成功")).toBeInTheDocument();
  expect(screen.getByText("发布失败")).toBeInTheDocument();
  expect(submissions).toBe(2);
  expect(closures).toBe(1);
});

it("shows reviewed unknown results without advancing the batch", async () => {
  const batchId = "00000000-0000-4000-8000-000000000033";
  let reviewed = false;
  const fetcher = vi.fn(async (input: string) => {
    const path = String(input);
    if (path.endsWith("/api/nodes")) return new Response("[]");
    if (!path.endsWith(batchId)) throw new Error(path);
    return new Response(JSON.stringify({ batchId, status: "PAUSED",
      steps: [
        { position: 0, entryNodeId: "a", targetId: "app", status: "UNKNOWN", taskId: "task-1",
          ...(reviewed ? { reviewed: true } : {}) },
        { position: 1, entryNodeId: "b", targetId: "app", status: "WAITING" },
      ],
    }));
  });
  vi.stubGlobal("fetch", fetcher);
  const api = createCenterApi("review-fixture-csrf");
  render(<MemoryRouter initialEntries={["/operations/batch-packages?kind=war&batch=" + batchId]}
    future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
    <MaintenanceBatchPackagePage api={api} csrfToken="review-fixture-csrf" kinds={["war"]} />
  </MemoryRouter>);
  await screen.findByText("结果待核查");
  reviewed = true;
  fireEvent.click(screen.getByRole("button", { name: "刷新批次状态" }));
  await screen.findByText("结果未知，已核查并解除占用");
  expect(screen.getByText("批次已暂停")).toBeInTheDocument();
  expect(screen.getByText("尚未提交")).toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "确认发布下一台" })).toBeNull();
});
