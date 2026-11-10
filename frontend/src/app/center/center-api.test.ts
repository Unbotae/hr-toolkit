import { afterEach, describe, expect, it, vi } from "vitest";
import { createCenterApi } from "../../api/center";
import { SESSION_EXPIRED_EVENT } from "../../api/client";

describe("center HTTP adapter", () => {
  afterEach(() => vi.restoreAllMocks());
  it("reads accounts and nodes from authenticated center endpoints without fixtures", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(input => Promise.resolve(new Response(JSON.stringify(
      String(input).endsWith("api/admin/accounts") ? [] : [{ id: "n", name: "实际节点" }]), { status: 200 })));
    const api = createCenterApi("csrf");
    expect(typeof api.accounts?.listAccounts).toBe("function");
    expect(await api.accounts.listAccounts()).toEqual([]);
    expect(await api.accounts.listNodes()).toEqual([{ id: "n", name: "实际节点" }]);
    expect(fetchMock.mock.calls.every(([, init]) => init?.credentials === "same-origin")).toBe(true);
  });

  it("posts every account action with encoded identity, explicit fields and CSRF", async () => {
    const fetchMock = vi.spyOn(window, "fetch").mockImplementation(() => Promise.resolve(new Response(null, { status: 204 })));
    const center = createCenterApi("csrf");
    expect(typeof center.accounts?.createAccount).toBe("function");
    const api = center.accounts;
    const grants = { nodeIds: ["n"], features: [] };
    const input = { ...grants, username: "alice", displayName: "实施甲", initialPassword: "fixture-initial" };
    await api.createAccount(input);
    await api.updateGrants("a b", grants);
    await api.resetLoginPassword("a b", "fixture-reset");
    await api.resetSecondaryPassword("a b");
    await api.disableAccount("a b");
    await api.enableAccount("a b");
    await api.deleteAccount("a b");
    expect(fetchMock.mock.calls.map(([url]) => new URL(String(url)).pathname)).toEqual([
      "/api/admin/accounts", ...["grants", "reset-login-password", "reset-secondary-password", "disable", "enable", "delete"].map(action => `/api/admin/accounts/a%20b/${action}`),
    ]);
    expect(fetchMock.mock.calls.map(([, init]) => JSON.parse(String(init?.body)))).toEqual([input, grants, { initialPassword: "fixture-reset" }, {}, {}, {}, {}]);
    expect(fetchMock.mock.calls.every(([, init]) => init?.method === "POST" && (init.headers as Record<string, string>)["X-CSRF-Token"] === "csrf")).toBe(true);
  });

  it("propagates server rejection rather than reporting a successful write", async () => {
    vi.spyOn(window, "fetch").mockResolvedValue(new Response(JSON.stringify({ error: { code: "DENIED", message: "拒绝" } }), { status: 403 }));
    const api = createCenterApi("csrf");
    expect(typeof api.accounts?.deleteAccount).toBe("function");
    await expect(api.accounts.deleteAccount("a")).rejects.toMatchObject({ status: 403, code: "DENIED" });
  });

  it("notifies session expiry for center SESSION_EXPIRED errors", async () => {
    const listener = vi.fn();
    window.addEventListener(SESSION_EXPIRED_EVENT, listener);
    try {
      vi.spyOn(window, "fetch").mockResolvedValue(new Response(JSON.stringify({ error: { code: "SESSION_EXPIRED" } }), { status: 401 }));
      const api = createCenterApi("csrf");
      expect(typeof api.accounts?.listAccounts).toBe("function");
      await expect(api.accounts.listAccounts()).rejects.toMatchObject({ status: 401 });
      expect(listener).toHaveBeenCalledTimes(1);
    } finally { window.removeEventListener(SESSION_EXPIRED_EVENT, listener); }
  });
});
