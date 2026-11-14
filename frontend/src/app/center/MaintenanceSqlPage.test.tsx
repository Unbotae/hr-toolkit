import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import { MaintenanceSqlPage } from "./MaintenanceSqlPage";

afterEach(() => vi.restoreAllMocks());

it("waits for the execution node lease and enables observation after refresh", async () => {
  let ready = false;
  const fetch = vi.spyOn(window, "fetch").mockImplementation(async () =>
    new Response(JSON.stringify({ targets: [{ targetId: "hr-db", settingsRevision: 1, ready }] }), { status: 200 }));
  render(<MaintenanceSqlPage nodeId="a" csrfToken="fixture-ready" />);
  await screen.findByRole("option", { name: "hr-db" });
  expect(screen.getByRole("button", { name: "开始观察" })).toBeDisabled();
  expect(screen.getByText("等待执行节点连接")).toBeVisible();
  ready = true;
  await userEvent.click(screen.getByRole("button", { name: "刷新目标" }));
  await waitFor(() => expect(screen.getByRole("button", { name: "开始观察" })).toBeEnabled());
  expect(fetch.mock.calls.every(([, options]) => options?.method !== "POST")).toBe(true);
});
