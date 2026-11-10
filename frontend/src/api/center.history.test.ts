import { afterEach, expect, it, vi } from "vitest";
import { createCenterApi } from "./center";

const source = "11111111-1111-4111-8111-111111111111";
const version = "a".repeat(64);
const payload = { nodeId: "node", sourceId: source, startOffset: 0, nextOffset: 1, size: 1, eof: true, dataBase64: "eA==", version };
function reply(data: unknown) {
  return vi.stubGlobal("fetch", vi.fn().mockResolvedValue(new Response(JSON.stringify(data), { status: 200 })));
}
afterEach(() => vi.unstubAllGlobals());
it("projects an exact history page and pins subsequent reads", async () => {
  reply(payload);
  expect(await createCenterApi("").logHistory("node", source, 0, 1, version)).toEqual(payload);
  expect(vi.mocked(fetch).mock.calls[0][0]).toContain(`/history?offset=0&limit=1&version=${version}`);
});
it.each([{ version: "b".repeat(64) }, { startOffset: 1 }, { size: 2, eof: true }, { dataBase64: "eB==" }])("rejects an inconsistent page", async patch => {
  reply({ ...payload, ...patch });
  await expect(createCenterApi("").logHistory("node", source, 0, 1, version)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
});
it("rejects unpinned continuation before sending a request", async () => {
  reply(payload);
  await expect(createCenterApi("").logHistory("node", source, 1, 1)).rejects.toMatchObject({ code: "INVALID_NODE_READ" });
  expect(fetch).not.toHaveBeenCalled();
});
