import { act, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { SESSION_EXPIRED_EVENT } from "../api/client";
import { CenterRootApp, RegularRootApp } from "./RegularRootApp";

const anonymous = { authenticated: false, runtimeRole: "CENTER", runtimeEdition: "REGULAR", initializationState: "READY" };
const account = { id: "admin", username: "administrator", displayName: "管理员", role: "ADMINISTRATOR",
  state: "ACTIVE", loginResetRequired: true, secondaryResetRequired: false, nodeIds: [], features: [] };

function reply(value: unknown, status = 200) {
  return new Response(JSON.stringify(value), { status });
}

function mount() {
  return render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RegularRootApp /></MemoryRouter>);
}

describe("regular center entry", () => {
  afterEach(() => vi.restoreAllMocks());

  it("rejects a regular center when booting the maintenance browser", async () => {
    vi.spyOn(window, "fetch").mockResolvedValue(reply(anonymous));
    render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><CenterRootApp edition="MAINTENANCE" /></MemoryRouter>);
    expect(await screen.findByRole("alert")).toHaveTextContent("当前实例不是维护中控");
    expect(screen.queryByRole("heading", { name: "登录工作台" })).toBeNull();
  });

  it.each([{}, { runtimeRole: "NODE", runtimeEdition: "REGULAR" }, { runtimeRole: "CENTER", runtimeEdition: "MAINTENANCE" }])(
    "rejects a non-regular-center bootstrap %j", async runtime => {
      vi.spyOn(window, "fetch").mockResolvedValue(reply({ authenticated: false, initializationState: "READY", ...runtime }));
      mount();
      expect(await screen.findByRole("alert")).toHaveTextContent("当前实例不是常规中控");
      expect(screen.queryByRole("heading", { name: "登录工作台" })).toBeNull();
    },
  );

  it("opens center password help and proceeds from login to initial password change", async () => {
    const fetch = vi.spyOn(window, "fetch")
      .mockResolvedValueOnce(reply(anonymous))
      .mockResolvedValueOnce(reply({ ...anonymous, authenticated: true, role: account.role, account, csrfToken: "fixture-token" }));
    const user = userEvent.setup();
    mount();
    await user.click(await screen.findByRole("button", { name: "忘记密码" }));
    expect(screen.getByRole("heading", { name: "密码帮助" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "返回登录" }));
    await user.type(screen.getByLabelText("用户名"), account.username);
    await user.type(screen.getByLabelText("密码"), "fixture-initial");
    await user.click(screen.getByRole("button", { name: "登录" }));
    expect(await screen.findByRole("heading", { name: "修改初始登录密码" })).toBeInTheDocument();
    expect(fetch.mock.calls.map(([url]) => new URL(String(url)).pathname)).toEqual(["/api/bootstrap", "/api/auth/login"]);
  });

  it("stops after a failed expiry bootstrap and permits an explicit retry", async () => {
    const fetch = vi.spyOn(window, "fetch")
      .mockResolvedValueOnce(reply(anonymous))
      .mockResolvedValueOnce(reply({ error: { code: "SESSION_EXPIRED" } }, 401))
      .mockResolvedValueOnce(reply(anonymous));
    mount();
    expect(await screen.findByRole("heading", { name: "登录工作台" })).toBeInTheDocument();
    act(() => window.dispatchEvent(new Event(SESSION_EXPIRED_EVENT)));
    expect(await screen.findByRole("alert")).toHaveTextContent("无法连接工作台");
    expect(fetch).toHaveBeenCalledTimes(2);
    await userEvent.click(screen.getByRole("button", { name: "重新连接" }));
    expect(await screen.findByRole("heading", { name: "登录工作台" })).toBeInTheDocument();
    expect(fetch).toHaveBeenCalledTimes(3);
  });
});
