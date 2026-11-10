import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";
import { AccountsPage } from "./AccountsPage";
import type { Account, AccountsApi } from "./contracts";
import accountsCss from "./accounts.css?raw";
import { grantsError } from "./AccountGrantFields";

const alice: Account = {
  id: "a", username: "alice", displayName: "实施甲", role: "OPERATOR", state: "ACTIVE",
  nodeIds: ["n1"], features: [], loginResetRequired: false, secondaryResetRequired: false,
};
function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason: Error) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}
function apiWith(accounts: Account[] = [alice]) {
  return {
    listAccounts: vi.fn().mockResolvedValue(accounts),
    listNodes: vi.fn().mockResolvedValue([{ id: "n1", name: "应用服务器" }]),
    createAccount: vi.fn().mockResolvedValue(undefined),
    updateGrants: vi.fn().mockResolvedValue(undefined),
    resetLoginPassword: vi.fn().mockResolvedValue(undefined),
    resetSecondaryPassword: vi.fn().mockResolvedValue(undefined),
    disableAccount: vi.fn().mockResolvedValue(undefined),
    enableAccount: vi.fn().mockResolvedValue(undefined),
    deleteAccount: vi.fn().mockResolvedValue(undefined),
  } satisfies AccountsApi;
}
async function openCreate(api = apiWith([])) {
  const user = userEvent.setup();
  render(<AccountsPage api={api} />);
  await screen.findByText("暂无运维账号");
  await user.click(screen.getByRole("button", { name: "新建账号" }));
  await user.type(screen.getByLabelText("用户名"), "bob");
  await user.type(screen.getByLabelText("显示名称"), "实施乙");
  await user.type(screen.getByLabelText("初始登录密码"), "fixture-password-123");
  return { api, user };
}

describe("AccountsPage", () => {
  it("reserves room for five stable icon actions and cell padding without clipping", () => {
    const actionWidth = Number(accountsCss.match(/\.accounts-table thead th:last-child\s*\{\s*width:\s*(\d+)px/)?.[1]);
    expect(actionWidth).toBeGreaterThanOrEqual(5 * 32 + 4 * 8 + 2 * 12);
  });

  it("keeps the page title at the requested 20px work-page scale", () => {
    expect(accountsCss).toMatch(/\.accounts-page h1\s*\{[^}]*font-size:\s*20px/);
  });

  it("groups features by business module and includes SQL debug and relations without admin settings", async () => {
    const { user, api } = await openCreate();
    expect(screen.getByRole("group", { name: "数据库工具" })).toContainElement(screen.getByRole("checkbox", { name: "SQL 调试" }));
    expect(screen.getByRole("group", { name: "数据库工具" })).toContainElement(screen.getByRole("checkbox", { name: "数据库关系" }));
    expect(screen.queryByRole("checkbox", { name: "系统设置" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("checkbox", { name: "应用服务器" }));
    await user.click(screen.getByRole("checkbox", { name: "SQL 调试" }));
    await user.click(screen.getByRole("checkbox", { name: "数据库关系" }));
    await user.click(screen.getByRole("button", { name: "创建账号" }));
    await waitFor(() => expect(api.createAccount).toHaveBeenCalledWith(expect.objectContaining({ features: ["db.debug", "db.relations"] })));
  });

  it("waits for real loading and retries a rejected list request", async () => {
    const api = apiWith([]);
    const pending = deferred<Account[]>();
    api.listAccounts.mockReturnValueOnce(pending.promise);
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    expect(screen.getByRole("status")).toHaveTextContent("正在读取账号");
    expect(screen.queryByText("暂无运维账号")).not.toBeInTheDocument();
    await act(async () => pending.reject(new Error("读取失败")));
    expect(await screen.findByRole("alert")).toHaveTextContent("账号读取失败");
    await user.click(screen.getByRole("button", { name: "重试" }));
    expect(await screen.findByText("暂无运维账号")).toBeInTheDocument();
  });

  it("renders only explicit account fields and guards Administrator and pending states", async () => {
    const api = apiWith([
      { ...alice, initialPassword: "never-render", passwordHash: "hidden-hash" } as Account,
      { ...alice, id: "admin", username: "Administrator", role: "ADMINISTRATOR" },
      { ...alice, id: "pending", username: "waiting", state: "PENDING_DISABLE" },
    ]);
    render(<AccountsPage api={api} />);
    const row = (await screen.findByText("alice")).closest("tr")!;
    expect(row).toHaveTextContent("实施甲");
    expect(row).toHaveTextContent("未授予业务功能");
    expect(screen.queryByText(/never-render|hidden-hash/)).not.toBeInTheDocument();
    expect(within(screen.getByText("Administrator").closest("tr")!).queryByRole("button")).not.toBeInTheDocument();
    const pendingRow = screen.getByText("waiting").closest("tr")!;
    expect(within(pendingRow).queryByRole("button", { name: /启用/ })).not.toBeInTheDocument();
    expect(pendingRow).toHaveTextContent("等待停用");
  });

  it("requires a node but creates with zero features and waits for acknowledgement", async () => {
    const { api, user } = await openCreate();
    await user.click(screen.getByRole("button", { name: "创建账号" }));
    expect(api.createAccount).not.toHaveBeenCalled();
    expect(screen.getByText("至少选择一个服务器节点")).toBeInTheDocument();
    await user.click(screen.getByRole("checkbox", { name: "应用服务器" }));
    const pending = deferred<void>();
    api.createAccount.mockReturnValueOnce(pending.promise);
    await user.click(screen.getByRole("button", { name: "创建账号" }));
    expect(api.createAccount).toHaveBeenCalledWith({ username: "bob", displayName: "实施乙",
      initialPassword: "fixture-password-123", nodeIds: ["n1"], features: [] });
    expect(screen.getByRole("button", { name: "创建账号" })).toBeDisabled();
    expect(api.listAccounts).toHaveBeenCalledTimes(1);
    await act(async () => pending.resolve());
    await waitFor(() => expect(api.listAccounts).toHaveBeenCalledTimes(2));
    expect(screen.queryByLabelText("初始登录密码")).not.toBeInTheDocument();
  });

  it("blocks dependent features without silently granting prerequisites", async () => {
    const { api, user } = await openCreate();
    await user.click(screen.getByRole("checkbox", { name: "应用服务器" }));
    await user.click(screen.getByRole("checkbox", { name: "应用日志清理" }));
    await user.click(screen.getByRole("checkbox", { name: "单表还原" }));
    await user.click(screen.getByRole("button", { name: "创建账号" }));
    expect(api.createAccount).not.toHaveBeenCalled();
    expect(screen.getByText("日志清理需要日志查看；单表还原需要数据库备份")).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "日志查看" })).not.toBeChecked();
    await user.click(screen.getByRole("checkbox", { name: "日志查看" }));
    await user.click(screen.getByRole("checkbox", { name: "数据库备份" }));
    await user.click(screen.getByRole("button", { name: "创建账号" }));
    await waitFor(() => expect(api.createAccount).toHaveBeenCalledWith(expect.objectContaining({
      features: expect.arrayContaining(["logs.read", "logs.cleanup.app", "db.backup.mode", "db.restore.table"]),
    })));
  });

  it("keeps creation input on rejection without showing an invented account", async () => {
    const { api, user } = await openCreate();
    api.createAccount.mockRejectedValueOnce(new Error("duplicate"));
    await user.click(screen.getByRole("checkbox", { name: "应用服务器" }));
    await user.click(screen.getByRole("button", { name: "创建账号" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("创建失败");
    expect(screen.getByLabelText("用户名")).toHaveValue("bob");
    expect(api.listAccounts).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole("cell", { name: "bob" })).not.toBeInTheDocument();
  });

  it("edits server scope and features with the same dependency checks", async () => {
    const api = apiWith();
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    await user.click(await screen.findByRole("button", { name: "授权 alice" }));
    await user.click(screen.getByRole("checkbox", { name: "应用服务器" }));
    await user.click(screen.getByRole("button", { name: "保存授权" }));
    expect(api.updateGrants).not.toHaveBeenCalled();
    await user.click(screen.getByRole("checkbox", { name: "应用服务器" }));
    await user.click(screen.getByRole("button", { name: "保存授权" }));
    await waitFor(() => expect(api.updateGrants).toHaveBeenCalledWith("a", { nodeIds: ["n1"], features: [] }));
  });

  it("resets login and secondary credentials independently, never choosing a secondary password", async () => {
    const api = apiWith();
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    await user.click(await screen.findByRole("button", { name: "重置登录密码 alice" }));
    let dialog = screen.getByRole("dialog", { name: "重置登录密码：alice" });
    await user.type(within(dialog).getByLabelText("新初始登录密码"), "fixture-new-password");
    await user.click(within(dialog).getByRole("button", { name: "确认重置" }));
    await waitFor(() => expect(api.resetLoginPassword).toHaveBeenCalledWith("a", "fixture-new-password"));
    expect(api.resetSecondaryPassword).not.toHaveBeenCalled();
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await user.click(screen.getByRole("button", { name: "重置二级密码 alice" }));
    dialog = screen.getByRole("dialog", { name: "重置二级密码：alice" });
    expect(dialog.querySelector("input")).toBeNull();
    expect(dialog).toHaveTextContent("由账号本人重新设置");
    await user.click(within(dialog).getByRole("button", { name: "确认重置" }));
    await waitFor(() => expect(api.resetSecondaryPassword).toHaveBeenCalledWith("a"));
    expect(api.resetLoginPassword).toHaveBeenCalledTimes(1);
  });

  it.each([
    ["停用", "ACTIVE", "disableAccount"],
    ["启用", "DISABLED", "enableAccount"],
    ["删除", "ACTIVE", "deleteAccount"],
  ] as const)("confirms %s and reflects only the subsequent server list", async (label, state, method) => {
    const api = apiWith([{ ...alice, state }]);
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    await user.click(await screen.findByRole("button", { name: `${label} alice` }));
    expect(api[method]).not.toHaveBeenCalled();
    let dialog = screen.getByRole("dialog", { name: `${label}账号：alice` });
    if (label === "删除") expect(dialog).toHaveTextContent("用户名永久保留");
    await user.click(within(dialog).getByRole("button", { name: "取消" }));
    expect(api[method]).not.toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: `${label} alice` }));
    dialog = screen.getByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: `确认${label}` }));
    await waitFor(() => expect(api[method]).toHaveBeenCalledWith("a"));
    await waitFor(() => expect(api.listAccounts).toHaveBeenCalledTimes(2));
    expect(screen.getByText("alice").closest("tr")).toHaveTextContent(state === "ACTIVE" ? "已启用" : "已停用");
  });

  it("keeps failed confirmations open, masks server errors, and restores focus on cancel", async () => {
    const api = apiWith();
    api.deleteAccount.mockRejectedValueOnce(new Error("sensitive backend detail"));
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    const trigger = await screen.findByRole("button", { name: "删除 alice" });
    await user.click(trigger);
    const dialog = screen.getByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "确认删除" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("操作失败");
    expect(screen.queryByText(/sensitive backend detail/)).not.toBeInTheDocument();
    await user.keyboard("{Escape}");
    await waitFor(() => expect(trigger).toHaveFocus());
  });

  it("keeps loaded accounts when nodes fail and blocks grants until the retry succeeds", async () => {
    const api = apiWith();
    api.listNodes.mockRejectedValueOnce(new Error("unavailable"));
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    expect(await screen.findByText("alice")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "授权 alice" }));
    expect(screen.getByRole("button", { name: "保存授权" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: "重试服务器清单" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "保存授权" })).toBeEnabled());
    expect(screen.getByRole("checkbox", { name: "应用服务器" })).toBeChecked();
  });

  it("does not close or double-submit a pending lifecycle request and shows the server's pending state", async () => {
    const api = apiWith();
    const pending = deferred<void>();
    api.disableAccount.mockReturnValueOnce(pending.promise);
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    await user.click(await screen.findByRole("button", { name: "停用 alice" }));
    const confirm = screen.getByRole("button", { name: "确认停用" });
    await user.dblClick(confirm);
    await user.keyboard("{Escape}");
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(confirm).toBeDisabled();
    expect(api.disableAccount).toHaveBeenCalledTimes(1);
    api.listAccounts.mockResolvedValueOnce([{ ...alice, state: "PENDING_DISABLE" }]);
    await act(async () => pending.resolve());
    expect(await screen.findByText("等待停用")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "启用 alice" })).not.toBeInTheDocument();
  });

  it("retains the last server list and reports failure if post-mutation refresh fails", async () => {
    const api = apiWith();
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    await user.click(await screen.findByRole("button", { name: "删除 alice" }));
    api.listAccounts.mockRejectedValueOnce(new Error("refresh failed"));
    await user.click(screen.getByRole("button", { name: "确认删除" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("账号读取失败");
    expect(screen.getByText("alice")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "删除 alice" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "授权 alice" })).toBeDisabled();
  });

  it("blocks stale row actions throughout a refresh and re-enables only the fresh row", async () => {
    const api = apiWith();
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    await screen.findByText("alice");
    const pending = deferred<Account[]>();
    api.listAccounts.mockReturnValueOnce(pending.promise);
    await user.click(screen.getByRole("button", { name: "刷新账号" }));
    expect(screen.getByRole("button", { name: "停用 alice" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: "停用 alice" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    await act(async () => pending.resolve([{ ...alice, state: "DISABLED" }]));
    await waitFor(() => expect(screen.getByRole("button", { name: "启用 alice" })).toBeEnabled());
  });

  it("does not accept a whitespace-only node identifier as a server selection", () => {
    expect(grantsError({ nodeIds: [" \t "], features: [] })).toBe("服务器节点标识无效，请刷新服务器清单");
  });

  it("clears cancelled login reset input, errors, and never passes its secret to secondary reset", async () => {
    const api = apiWith();
    api.resetLoginPassword.mockRejectedValueOnce(new Error("fixture-secret-echo"));
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    await user.click(await screen.findByRole("button", { name: "重置登录密码 alice" }));
    await user.type(screen.getByLabelText("新初始登录密码"), "fixture-secret-echo");
    await user.click(screen.getByRole("button", { name: "确认重置" }));
    expect(await screen.findByRole("alert")).not.toHaveTextContent("fixture-secret-echo");
    await user.click(screen.getByRole("button", { name: "取消" }));
    await user.click(screen.getByRole("button", { name: "重置登录密码 alice" }));
    expect(screen.getByLabelText("新初始登录密码")).toHaveValue("");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await user.keyboard("{Escape}");
    await user.click(screen.getByRole("button", { name: "重置二级密码 alice" }));
    expect(screen.getByRole("dialog").querySelector("input")).toBeNull();
    await user.click(screen.getByRole("button", { name: "确认重置" }));
    await waitFor(() => expect(api.resetSecondaryPassword).toHaveBeenCalledWith("a"));
  });

  it("ignores an older API list response after the injected API changes", async () => {
    const oldApi = apiWith();
    const oldRequest = deferred<Account[]>();
    oldApi.listAccounts.mockReturnValueOnce(oldRequest.promise);
    const { rerender } = render(<AccountsPage api={oldApi} />);
    await waitFor(() => expect(oldApi.listAccounts).toHaveBeenCalled());
    const newApi = apiWith([{ ...alice, username: "fresh" }]);
    rerender(<AccountsPage api={newApi} />);
    await screen.findByText("fresh");
    await act(async () => oldRequest.resolve([alice]));
    expect(screen.queryByText("alice")).not.toBeInTheDocument();
    expect(screen.getByText("fresh")).toBeInTheDocument();
  });

  it("does not let an old API mutation close a new API draft or replace its list", async () => {
    const oldApi = apiWith();
    const pending = deferred<void>();
    oldApi.disableAccount.mockReturnValueOnce(pending.promise);
    const user = userEvent.setup();
    const { rerender } = render(<AccountsPage api={oldApi} />);
    await user.click(await screen.findByRole("button", { name: "停用 alice" }));
    await user.click(screen.getByRole("button", { name: "确认停用" }));
    const newApi = apiWith([{ ...alice, id: "fresh", username: "fresh" }]);
    rerender(<AccountsPage api={newApi} />);
    await screen.findByText("fresh");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "新建账号" }));
    await user.type(screen.getByLabelText("用户名"), "new-draft");
    await act(async () => pending.resolve());
    expect(screen.getByLabelText("用户名")).toHaveValue("new-draft");
    expect(oldApi.listAccounts).toHaveBeenCalledTimes(1);
    expect(newApi.listAccounts).toHaveBeenCalledTimes(1);
    expect(screen.getByText("fresh")).toBeInTheDocument();
  });

  it("focuses the first authorization input and returns focus to the row when cancelled", async () => {
    const user = userEvent.setup();
    render(<AccountsPage api={apiWith()} />);
    const trigger = await screen.findByRole("button", { name: "授权 alice" });
    await user.click(trigger);
    expect(screen.getByRole("checkbox", { name: "应用服务器" })).toHaveFocus();
    await user.click(screen.getByRole("button", { name: "取消" }));
    expect(trigger).toHaveFocus();
  });

  it("restores the creation trigger focus after cancelling the inline form", async () => {
    const api = apiWith([]);
    const user = userEvent.setup();
    render(<AccountsPage api={api} />);
    await screen.findByText("暂无运维账号");
    await user.click(screen.getByRole("button", { name: "新建账号" }));
    await user.click(screen.getByRole("button", { name: "取消" }));
    expect(screen.getByRole("button", { name: "新建账号" })).toHaveFocus();
  });
});

it("explains feature grants take effect on that account's next login", async () => {
  await openCreate();
  expect(screen.getByText("业务功能调整在该账号下次登录时生效；服务器范围调整立即生效。")).toBeInTheDocument();
});
