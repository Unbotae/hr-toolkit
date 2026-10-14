import { afterEach, expect, test, vi } from "vitest";
import { api, SESSION_EXPIRED_EVENT } from "./client";

afterEach(() => vi.restoreAllMocks());

function rejectWith(code: string) {
  vi.spyOn(window, "fetch").mockResolvedValue(new Response(JSON.stringify({ error: { code, message: "测试拒绝" } }), {
    status: 401, headers: { "Content-Type": "application/json" },
  }));
  return vi.spyOn(window, "dispatchEvent");
}

test("notifies session expiry for protected JSON responses", async () => {
  const dispatched = rejectWith("AUTH_REQUIRED");
  await expect(api.capabilities()).rejects.toThrow("测试拒绝");
  expect(dispatched).toHaveBeenCalledWith(expect.objectContaining({ type: SESSION_EXPIRED_EVENT }));
});

test("notifies session expiry for protected file downloads", async () => {
  const dispatched = rejectWith("AUTH_REQUIRED");
  await expect(api.downloadExecutionRecordLog("fixture")).rejects.toThrow("测试拒绝");
  expect(dispatched).toHaveBeenCalledWith(expect.objectContaining({ type: SESSION_EXPIRED_EVENT }));
});

test("does not expire the login session for a rejected credential", async () => {
  const dispatched = rejectWith("INVALID_CREDENTIALS");
  await expect(api.login("fixture", "incorrect")).rejects.toThrow("测试拒绝");
  expect(dispatched).not.toHaveBeenCalled();
});
