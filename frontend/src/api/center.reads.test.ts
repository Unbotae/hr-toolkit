import { afterEach, describe, expect, it, vi } from "vitest";
import { createCenterApi } from "./center";

const nodeId = "node-a";
const sourceId = "12345678-1234-1234-1234-123456789abc";
const metrics = () => ({ nodeId, timestamp: 0, cpuPercent: 0, memoryPercent: null,
  memoryUsedBytes: null, memoryTotalBytes: null, cpuError: null, memoryError: "暂不可用" });
const sources = () => ({ nodeId, roots: [{ id: "app_logs", available: true, message: "已验证" }],
  sources: [{ id: sourceId, rootId: "app_logs", name: "子目录/应用.log", size: 0, modifiedAt: 0 }], truncated: false });
const chunk = () => ({ nodeId, sourceId, startOffset: 0, nextOffset: 3, size: 3,
  eof: true, truncated: false, dataBase64: "5Lit" });
function reply(body: unknown) {
  return vi.spyOn(window, "fetch").mockResolvedValue(new Response(JSON.stringify(body), { status: 200 }));
}
afterEach(() => { vi.restoreAllMocks(); document.querySelector("base")?.remove(); });

describe("center node reads", () => {
  it("uses the authenticated base-relative node GET endpoints and chunk defaults", async () => {
    const base = document.createElement("base");
    base.href = "/console/";
    document.head.append(base);
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(input => {
      const path = String(input);
      return Promise.resolve(new Response(JSON.stringify(path.includes("metrics/current") ? { ...metrics(), nodeId: "a/b" }
        : path.includes("logs/sources") ? { ...sources(), nodeId: "a/b" } : { ...chunk(), nodeId: "a/b" }), { status: 200 }));
    });
    const api = createCenterApi("csrf");
    await api.metricsCurrent("a/b");
    await api.logSources("a/b");
    await api.logChunk("a/b", sourceId);
    expect(fetchMock.mock.calls.map(([url]) => new URL(String(url)).pathname + new URL(String(url)).search)).toEqual([
      "/console/api/nodes/a%2Fb/metrics/current", "/console/api/nodes/a%2Fb/logs/sources",
      `/console/api/nodes/a%2Fb/logs/${sourceId}/chunk?offset=-1&limit=4096`,
    ]);
    expect(fetchMock.mock.calls.every(([, init]) => init?.credentials === "same-origin" && (!init.method || init.method === "GET") && !init.body)).toBe(true);
  });
  it.each(["metrics", "sources", "chunk"])("rejects another node's %s response", async kind => {
    reply({ ...(kind === "metrics" ? metrics() : kind === "sources" ? sources() : chunk()), nodeId: "node-b" });
    const api = createCenterApi("csrf");
    await expect(kind === "metrics" ? api.metricsCurrent(nodeId) : kind === "sources" ? api.logSources(nodeId) : api.logChunk(nodeId, sourceId))
      .rejects.toMatchObject({ code: "NODE_IDENTITY_MISMATCH" });
  });
  it("propagates server rejection without a legacy endpoint fallback", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockResolvedValue(new Response(JSON.stringify({ error: { code: "DENIED", message: "无权读取" } }), { status: 403 }));
    await expect(createCenterApi("csrf").metricsCurrent(nodeId)).rejects.toMatchObject({ code: "DENIED", status: 403 });
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });
});

describe("metrics DTO", () => {
  it("retains real zeroes and unavailable nulls while dropping unknown fields", async () => {
    reply({ ...metrics(), password: "synthetic-secret" });
    expect(await createCenterApi("csrf").metricsCurrent(nodeId)).toEqual(metrics());
  });
  it.each([
    { timestamp: -1 }, { timestamp: 1.5 }, { timestamp: Number.MAX_SAFE_INTEGER + 1 },
    { cpuPercent: -1 }, { cpuPercent: 100.1 }, { cpuPercent: "1" },
    { memoryPercent: 101 }, { memoryUsedBytes: -1 }, { memoryUsedBytes: 0.5 },
    { memoryUsedBytes: Number.MAX_SAFE_INTEGER + 1 }, { memoryTotalBytes: 0 }, { memoryTotalBytes: -1 },
    { memoryTotalBytes: Number.MAX_SAFE_INTEGER + 1 }, { cpuError: {} },
  ])("rejects malformed metrics %#", async fields => {
    reply({ ...metrics(), ...fields });
    await expect(createCenterApi("csrf").metricsCurrent(nodeId)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it("accepts percentage endpoints and safe integer maximums", async () => {
    const valid = { ...metrics(), cpuPercent: 100, memoryPercent: 0, timestamp: Number.MAX_SAFE_INTEGER,
      memoryUsedBytes: 0, memoryTotalBytes: Number.MAX_SAFE_INTEGER };
    reply(valid);
    expect(await createCenterApi("csrf").metricsCurrent(nodeId)).toEqual(valid);
  });
  it("normalizes missing optional metrics to unavailable nulls without inventing zeroes", async () => {
    reply({ nodeId, timestamp: 0 });
    expect(await createCenterApi("csrf").metricsCurrent(nodeId)).toEqual({ nodeId, timestamp: 0,
      cpuPercent: null, memoryPercent: null, memoryUsedBytes: null, memoryTotalBytes: null, cpuError: null, memoryError: null });
  });
});

describe("log source DTO", () => {
  it("projects display aliases without exposing paths or other unknown fields", async () => {
    const valid = sources();
    reply({ ...valid, path: "/private", roots: [{ ...valid.roots[0], path: "/private" }],
      sources: [{ ...valid.sources[0], path: "/private", fileKey: "private" }] });
    expect(await createCenterApi("csrf").logSources(nodeId)).toEqual(valid);
  });
  it("accepts empty collections and optional root messages", async () => {
    const valid = { nodeId, roots: [{ id: "A_-1", available: false }], sources: [], truncated: true };
    reply(valid);
    expect(await createCenterApi("csrf").logSources(nodeId)).toEqual(valid);
  });
  it.each([
    { roots: null }, { sources: null }, { truncated: "false" },
    { roots: Array.from({ length: 9 }, (_, i) => ({ id: `r${i}`, available: true })) },
    { sources: Array.from({ length: 257 }, () => sources().sources[0]) },
    { roots: [{ id: "../app", available: true }] }, { roots: [{ id: "a".repeat(41), available: true }] },
    { roots: [{ id: "app_logs", available: 1 }] }, { roots: [{ id: "app_logs", available: true, message: null }] },
    { roots: [...sources().roots, ...sources().roots] },
    { sources: [...sources().sources, ...sources().sources] },
  ])("rejects invalid source collections %#", async fields => {
    reply({ ...sources(), ...fields });
    await expect(createCenterApi("csrf").logSources(nodeId)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it.each([
    { id: "not-a-uuid" }, { id: sourceId.toUpperCase() }, { rootId: "missing" },
    { name: "" }, { name: " " }, { name: "/absolute.log" }, { name: "folder//app.log" }, { name: "folder/" },
    { name: "../escape.log" }, { name: "folder/../escape.log" }, { name: "./app.log" }, { name: "a\u0000.log" }, { name: "a".repeat(4097) },
    { size: -1 }, { size: 1.1 }, { size: Number.MAX_SAFE_INTEGER + 1 }, { modifiedAt: undefined },
  ])("rejects invalid source metadata %#", async fields => {
    reply({ ...sources(), sources: [{ ...sources().sources[0], ...fields }] });
    await expect(createCenterApi("csrf").logSources(nodeId)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it("treats backslashes and colons as Linux filename characters instead of Windows paths", async () => {
    const value = { ...sources(), sources: [{ ...sources().sources[0], name: "C:\\example.log" }] };
    reply(value);
    expect(await createCenterApi("csrf").logSources(nodeId)).toEqual(value);
  });
});

describe("log chunk DTO", () => {
  it("retains validated bytes for a streaming decoder instead of independently decoding text", async () => {
    const value = { ...chunk(), nextOffset: 1, size: 2, eof: false, dataBase64: "5A==" };
    reply({ ...value, text: "should not pass", filePath: "/private" });
    expect(await createCenterApi("csrf").logChunk(nodeId, sourceId, 0, 1)).toEqual(value);
  });
  it.each([
    { offset: -1, limit: 2, value: { ...chunk(), startOffset: 1, nextOffset: 3, dataBase64: "AAE=" } },
    { offset: 3, limit: 2, value: { ...chunk(), startOffset: 3, nextOffset: 3, dataBase64: "" } },
    { offset: 7, limit: 2, value: { ...chunk(), nextOffset: 2, eof: false, truncated: true, dataBase64: "AAE=" } },
    { offset: 0, limit: 1, value: { ...chunk(), nextOffset: 0, size: 0, dataBase64: "" } },
  ])("accepts valid tail, EOF, rotated and empty chunks %#", async ({ offset, limit, value }) => {
    reply(value);
    expect(await createCenterApi("csrf").logChunk(nodeId, sourceId, offset, limit)).toEqual(value);
  });
  it("rejects a response belonging to another source", async () => {
    reply({ ...chunk(), sourceId: "00000000-0000-0000-0000-000000000000" });
    await expect(createCenterApi("csrf").logChunk(nodeId, sourceId)).rejects.toMatchObject({ code: "NODE_IDENTITY_MISMATCH" });
  });
  it.each([
    { startOffset: -1 }, { startOffset: 0.5 }, { startOffset: 1 }, { nextOffset: 2 }, { nextOffset: 4 },
    { size: -1 }, { size: Number.MAX_SAFE_INTEGER + 1 }, { size: 2 }, { eof: false }, { truncated: 1 },
    { dataBase64: "5Lit\n" }, { dataBase64: "5Li" }, { dataBase64: "5A" }, { dataBase64: "5B==" },
    { dataBase64: "__==" }, { dataBase64: null }, { dataBase64: "A".repeat(5468) },
  ])("rejects malformed or inconsistent chunks %#", async fields => {
    reply({ ...chunk(), ...fields });
    await expect(createCenterApi("csrf").logChunk(nodeId, sourceId, 0, 4096)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it("rejects decoded data longer than the requested limit", async () => {
    reply(chunk());
    await expect(createCenterApi("csrf").logChunk(nodeId, sourceId, 0, 2)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it("rejects a tail chunk starting at an unexpected position", async () => {
    reply(chunk());
    await expect(createCenterApi("csrf").logChunk(nodeId, sourceId, -1, 2)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it("rejects offsets past EOF without a truncation reset", async () => {
    reply({ ...chunk(), startOffset: 3, nextOffset: 3, dataBase64: "" });
    await expect(createCenterApi("csrf").logChunk(nodeId, sourceId, 9)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it.each([0, -1])("rejects a fabricated truncation reset for an in-range or tail offset %i", async offset => {
    reply({ ...chunk(), truncated: true });
    await expect(createCenterApi("csrf").logChunk(nodeId, sourceId, offset, 4096)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it.each([
    { source: "../file", offset: 0, limit: 1 }, { source: sourceId.toUpperCase(), offset: 0, limit: 1 },
    { source: sourceId, offset: -2, limit: 1 }, { source: sourceId, offset: 0.5, limit: 1 },
    { source: sourceId, offset: Number.MAX_SAFE_INTEGER + 1, limit: 1 },
    { source: sourceId, offset: 0, limit: 0 }, { source: sourceId, offset: 0, limit: 4097 },
    { source: sourceId, offset: 0, limit: 1.5 }, { source: sourceId, offset: NaN, limit: 1 },
  ])("rejects invalid client chunk parameters before fetching %#", async ({ source, offset, limit }) => {
    const fetchMock = reply(chunk());
    await expect(createCenterApi("csrf").logChunk(nodeId, source, offset, limit)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
describe("paged log catalog", () => {
  const cursor = "87654321-1234-1234-1234-123456789abc";
  it("requests an initial page and continuation, projecting only public fields", async () => {
    const first = { ...sources(), nextCursor: cursor };
    const second = { ...sources(), sources: [], nextCursor: null };
    const fetch = vi.spyOn(window, "fetch")
      .mockResolvedValueOnce(new Response(JSON.stringify({ ...first, path: "/private" })))
      .mockResolvedValueOnce(new Response(JSON.stringify(second)));
    const api = createCenterApi("csrf");
    expect(await api.logCatalog(nodeId)).toEqual(first);
    expect(await api.logCatalog(nodeId, cursor)).toEqual(second);
    expect(fetch.mock.calls.map(([url]) => new URL(String(url)).pathname + new URL(String(url)).search)).toEqual([
      "/api/nodes/node-a/logs/catalog", "/api/nodes/node-a/logs/catalog?cursor=" + cursor,
    ]);
  });
  it.each([
    [{ nextCursor: undefined }, undefined],
    [{ nextCursor: "invalid" }, undefined],
    [{ nextCursor: cursor }, cursor],
    [{ nextCursor: null, sources: Array.from({ length: 65 }, (_, i) => ({ ...sources().sources[0], id: sourceId.slice(0, -4) + i.toString(16).padStart(4, "0") })) }, undefined],
    [{ nextCursor: null, sources: [{ ...sources().sources[0], id: "../path" }] }, undefined],
  ] as const)("rejects malformed pages %#", async (fields, previous) => {
    reply({ ...sources(), ...fields });
    await expect(createCenterApi("csrf").logCatalog(nodeId, previous)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  });
  it("rejects another node's catalog", async () => {
    reply({ ...sources(), nodeId: "node-b", nextCursor: null });
    await expect(createCenterApi("csrf").logCatalog(nodeId)).rejects.toMatchObject({ code: "NODE_IDENTITY_MISMATCH" });
  });
  it("rejects a malformed request cursor before issuing a GET", async () => {
    const fetch = reply({});
    await expect(createCenterApi("csrf").logCatalog(nodeId, "invalid")).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
    expect(fetch).not.toHaveBeenCalled();
  });
  it("propagates expired cursors without falling back to legacy sources", async () => {
    const fetch = vi.spyOn(window, "fetch").mockResolvedValue(new Response(JSON.stringify({ error: { code: "NODE_LOG_CATALOG_CURSOR_EXPIRED", message: "expired" } }), { status: 409 }));
    await expect(createCenterApi("csrf").logCatalog(nodeId, cursor)).rejects.toMatchObject({ code: "NODE_LOG_CATALOG_CURSOR_EXPIRED", status: 409 });
    expect(fetch).toHaveBeenCalledTimes(1);
  });
});
