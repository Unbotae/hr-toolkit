import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, test, vi } from "vitest";
import CenterPackagesPage from "./CenterPackagesPage";
const a = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  b = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
afterEach(() => vi.unstubAllGlobals());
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
