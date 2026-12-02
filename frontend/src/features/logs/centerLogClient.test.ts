import { afterEach, describe, it, expect, vi } from "vitest";
import { getLogNodes, nodeLogs } from "./centerLogClient";
const a = "12c904c8-98a6-4ead-8f2f-685233e6de11";
const b = "32c904c8-98a6-4ead-8f2f-685233e6de12";
const query = {
  type: "error",
  dateFrom: "2026-12-03",
  dateTo: "2026-12-03",
  keyword: "业务异常",
  exact: false,
  caseSensitive: false,
};
afterEach(() => vi.unstubAllGlobals());
describe("节点日志代理", () => {
  it("通过安装前缀向目标节点查询，选择同名文件时节点和 UTF-8 游标随请求保留", async () => {
    const fetch = vi.fn(
      async (_url: string, _options?: RequestInit) => new Response("{}"),
    );
    vi.stubGlobal("fetch", fetch);
    await nodeLogs("/hr/tool", a).startLogSearch(query, "token");
    await nodeLogs("/hr/tool", b).historyLogChunk("managed:同一路径", 18);
    expect(fetch.mock.calls[0]).toEqual([
      expect.stringContaining("/hr/tool/nodes/" + a + "/api/logs/search"),
      expect.objectContaining({
        method: "POST",
        headers: expect.objectContaining({ "X-CSRF-Token": "token" }),
        body: JSON.stringify(query),
      }),
    ]);
    expect(String(fetch.mock.calls[1][0])).toContain(
      "/nodes/" +
        b +
        "/api/logs/history/chunk?fileId=" +
        encodeURIComponent("managed:同一路径") +
        "&offset=18",
    );
  });
  it("按节点判定日志能力，单个节点不可达不会抹去其他系统", async () => {
    vi.stubGlobal("fetch", async (url: string) => {
      if (url.endsWith("/api/center/nodes"))
        return Response.json([
          {
            id: a,
            name: "A",
            address: "https://10.0.0.1:8101",
            registered: true,
          },
          {
            id: b,
            name: "B",
            address: "https://10.0.0.2:8101",
            registered: true,
          },
        ]);
      return url.includes(a)
        ? Response.json({ "logs.read": { available: true } })
        : Response.json(
            { error: { message: "节点连接失败" } },
            { status: 502 },
          );
    });
    const nodes = await getLogNodes("/hr");
    expect(nodes.map((n) => [n.name, n.available])).toEqual([
      ["A", true],
      ["B", false],
    ]);
    expect(nodes[1].reason).toContain("节点连接失败");
  });
});
