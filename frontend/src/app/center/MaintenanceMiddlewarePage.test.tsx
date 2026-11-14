import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { MaintenanceMiddlewarePage } from "./MaintenanceMiddlewarePage";

afterEach(() => vi.unstubAllGlobals());

it("only offers enabled actions and preserves the same request after a lost response", async () => {
  const bodies: string[] = [];
  let statusReads = 0;
  const fetcher = vi.fn(async (input: string, init?: RequestInit) => {
    const route = String(input);
    const json = (body: unknown) => new Response(JSON.stringify(body), { headers: { "Content-Type": "application/json" } });
    if (route.endsWith("-targets")) return json({ targets: route.endsWith("restart-targets")
      ? [{ targetId: "tomcat", settingsRevision: 2 }] : [] });
    if (route.endsWith("/security/unlock")) return json({ unlocked: true, unlockToken: "proof" });
    if (route.endsWith("middleware-restart-jobs")) {
      bodies.push(String(init?.body));
      if (bodies.length === 1) throw new Error("lost response");
      return json({ taskId: "task-1" });
    }
    if (route.endsWith("/task-1")) {
      return json({ taskId: "task-1", status: "UNKNOWN", outcome: "UNKNOWN",
        ...(statusReads++ > 0 ? { reviewed: true } : {}) });
    }
    throw new Error(route);
  });
  vi.stubGlobal("fetch", fetcher);
  render(<MaintenanceMiddlewarePage nodeId="node-a" csrfToken="csrf-middleware" />);
  fireEvent.click(await screen.findByRole("button", { name: "重启" }));
  expect(screen.queryByRole("button", { name: "启动" })).toBeNull();
  fireEvent.change(screen.getByLabelText("二级密码"), { target: { value: "fixture" } });
  fireEvent.click(screen.getByRole("button", { name: "解锁并重启" }));
  fireEvent.click(await screen.findByRole("button", { name: "确认提交结果" }));
  await screen.findByText("结果未知，请核查服务状态");
  expect(bodies).toHaveLength(2);
  expect(bodies[0]).toBe(bodies[1]);
  await waitFor(() => expect(screen.getByRole("button", { name: "重启" })).toBeDisabled());
  fireEvent.click(screen.getByRole("button", { name: "重新查询状态" }));
  await screen.findByText("结果未知，已核查并解除占用");
  expect(screen.getByRole("button", { name: "重启" })).toBeEnabled();
  expect(bodies).toHaveLength(2);
});
