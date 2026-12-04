import { afterEach, expect, test, vi } from "vitest";
import { api } from "./client";

afterEach(() => vi.restoreAllMocks());

test("explains an unconfirmed logout when the connection is lost", async () => {
  vi.spyOn(window, "fetch").mockRejectedValue(new TypeError("Failed to fetch"));
  await expect(api.logout("csrf")).rejects.toThrow("未能确认退出，请检查网络或主控连接后重试");
});

test("completes logout for an already expired session", async () => {
  vi.spyOn(window, "fetch").mockResolvedValue(Response.json({error:{code:"AUTH_REQUIRED"}}, {status:401}));
  await expect(api.logout("csrf")).resolves.toBeUndefined();
});

test("keeps a rejected logout distinct from an expired session", async () => {
  vi.spyOn(window, "fetch").mockResolvedValue(Response.json({error:{code:"INVALID_CSRF",message:"Invalid token"}}, {status:403}));
  await expect(api.logout("csrf")).rejects.toMatchObject({status:403, message:"请求校验失败，请刷新页面后重试"});
});
