import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, test, vi } from "vitest";
import CenterPackagesPage from "./CenterPackagesPage";
const a = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  b = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});
test("cleanup is exposed only after the batch ends and refresh retains the recorded result", async () => {
  const archived = {
    id: a,
    name: "app.war",
    kind: "WAR",
    sha256: "abc",
    state: "FAILED",
    createdAt: "2026-12-01T00:00:00Z",
    index: 0,
    targets: [
      { nodeId: b, name: "应用 B", ip: "127.0.0.2", attempts: [] as unknown[] },
    ],
    cleanedAt: "",
  };
  const commands: string[] = [];
  vi.spyOn(window, "confirm").mockReturnValue(true);
  vi.stubGlobal(
    "fetch",
    vi.fn(async (url: string, init?: RequestInit) => {
      let result: unknown = [archived];
      if (url.endsWith("/history")) result = { nodes: [], records: [] };
      if (init?.method === "POST") {
        const command = JSON.parse(String(init.body)).command;
        commands.push(command);
        if (command === "END") archived.state = "ENDED";
        if (command === "CLEAN") archived.cleanedAt = "2026-12-02T00:00:00Z";
        result = archived;
      }
      return new Response(JSON.stringify(result), { status: 200 });
    }),
  );
  render(<CenterPackagesPage page="batch" nodes={[]} csrfToken="csrf" />);
  expect(await screen.findByRole("button", { name: "结束批次" })).toBeEnabled();
  expect(screen.queryByRole("button", { name: "清理批次上传包" })).toBeNull();
  await userEvent.click(screen.getByRole("button", { name: "结束批次" }));
  await userEvent.click(
    await screen.findByRole("button", { name: "清理批次上传包" }),
  );
  expect(await screen.findByText(/上传包已清理/)).toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "刷新" }));
  expect(commands).toEqual(["END", "CLEAN"]);
  expect(screen.queryByRole("button", { name: "清理批次上传包" })).toBeNull();
});
test("WAR keeps incompatible nodes visible and disabled and preserves click order in batch request", async () => {
  const posts: Array<Record<string, unknown>> = [];
  const nodes = [
    {
      nodeId: a,
      name: "应用 A",
      ip: "127.0.0.1",
      middleware: "TOMCAT",
      war: true,
      frontend: true,
    },
    {
      nodeId: b,
      name: "应用 B",
      ip: "127.0.0.2",
      middleware: "BES",
      war: false,
      frontend: true,
    },
  ];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (url: string, init?: RequestInit) => {
      let result: unknown = [];
      if (url.endsWith("/history")) result = { nodes, records: [] };
      if (init?.method === "POST") {
        const data = JSON.parse(init.body as string);
        posts.push(data);
        result = { id: data.id };
      }
      return new Response(JSON.stringify(result), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }),
  );
  render(<CenterPackagesPage page="batch" nodes={[]} csrfToken="csrf" />);
  await userEvent.selectOptions(screen.getByLabelText("包类型"), "WAR");
  expect(await screen.findByText("仅支持 Tomcat")).toBeInTheDocument();
  expect(screen.getByRole("checkbox", { name: "应用 B" })).toBeDisabled();
  await userEvent.selectOptions(screen.getByLabelText("包类型"), "FRONTEND");
  await userEvent.click(screen.getByRole("checkbox", { name: "应用 B" }));
  await userEvent.click(screen.getByRole("checkbox", { name: "应用 A" }));
  await userEvent.upload(
    screen.getByLabelText("程序包"),
    new File(["zip"], "ui.zip"),
  );
  await userEvent.click(screen.getByRole("button", { name: "创建批次" }));
  await waitFor(() => expect(posts[0].nodes).toEqual([b, a]));
});
