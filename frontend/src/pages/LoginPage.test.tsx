import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { LoginPage } from "./LoginPage";

const fetchMock = vi.fn<typeof fetch>();
const response = (body: unknown, status = 200) => new Response(status === 204 ? null : JSON.stringify(body), { status });
const change = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
const click = (name: string) => fireEvent.click(screen.getByRole("button", { name }));
const submit = () => fireEvent.submit(document.querySelector("form")!);
const payload = (index: number) => JSON.parse(fetchMock.mock.calls[index][1]!.body as string);

beforeEach(() => { fetchMock.mockReset(); vi.stubGlobal("fetch", fetchMock); });
afterEach(() => vi.unstubAllGlobals());

async function openRecovery() {
  await openRecoveryFor("运维账号");
}

async function openRecoveryFor(username: string) {
  change("用户名", username);
  click("忘记密码");
  await screen.findByRole("heading", { name: "找回工作台密码" });
  expect(screen.getByLabelText("用户名")).toHaveValue(username);
}
async function verifyAnswer() {
  fetchMock.mockResolvedValueOnce(response({ question: "服务端返回的问题" }));
  click("下一步");
  await screen.findByText("服务端返回的问题");
  change("安全问题答案", "测试输入");
  fetchMock.mockResolvedValueOnce(response({ resetToken: "test-reset-token" }));
  click("验证答案");
  await screen.findByLabelText("新密码");
}

test("real login supports Enter, password visibility and authoritative bootstrap without preview links", async () => {
  const onAuthenticated = vi.fn();
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={onAuthenticated} />);
  expect(screen.queryByText(/初始化预览|模拟|示例|体验答案/)).not.toBeInTheDocument();
  submit();
  expect(await screen.findByRole("alert")).toHaveTextContent("请输入用户名");
  expect(fetchMock).not.toHaveBeenCalled();
  change("用户名", "管理员");
  change("密码", "login-password");
  click("显示密码");
  expect(screen.getByLabelText("密码")).toHaveAttribute("type", "text");
  click("隐藏密码");
  const bootstrap = { authenticated: true, initializationState: "COMPLETE", csrfToken: "test-csrf" };
  fetchMock.mockResolvedValueOnce(response(bootstrap));
  await userEvent.setup().type(screen.getByLabelText("密码"), "{Enter}");
  await waitFor(() => expect(onAuthenticated).toHaveBeenCalledWith(bootstrap));
  expect(fetchMock.mock.calls[0][0]).toMatch(/api\/auth\/login$/);
  expect(payload(0)).toEqual({ username: "管理员", password: "login-password" });
});

test("recovery sends three exact POST contracts and only returns to login after 204", async () => {
  const onAuthenticated = vi.fn();
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={onAuthenticated} />);
  await openRecovery();
  expect(screen.queryByLabelText("新密码")).not.toBeInTheDocument();
  await verifyAnswer();
  expect(fetchMock.mock.calls[0][0]).toMatch(/api\/auth\/recovery\/question$/);
  expect(payload(0)).toEqual({ username: "运维账号" });
  expect(fetchMock.mock.calls[1][0]).toMatch(/api\/auth\/recovery\/verify$/);
  expect(payload(1)).toEqual({ username: "运维账号", answer: "测试输入" });
  change("新密码", "新密码123456");
  change("确认新密码", "新密码123456");
  let finish!: (value: Response) => void;
  fetchMock.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  click("重置密码");
  expect(screen.getByRole("button", { name: "正在重置" })).toBeDisabled();
  expect(screen.queryByText("密码已重置，请登录")).not.toBeInTheDocument();
  submit();
  expect(fetchMock).toHaveBeenCalledTimes(3);
  expect(payload(2)).toEqual({ username: "运维账号", resetToken: "test-reset-token", newPassword: "新密码123456", confirmation: "新密码123456" });
  expect(fetchMock.mock.calls[2][0]).toMatch(/api\/auth\/recovery\/reset$/);
  fetchMock.mock.calls.forEach(([, init]) => expect(init?.method).toBe("POST"));
  finish(response(null, 204));
  await screen.findByRole("heading", { name: "登录工作台" });
  expect(screen.getByRole("status")).toHaveTextContent("密码已重置，请登录");
  expect(screen.getByLabelText("密码")).toHaveValue("");
  expect(onAuthenticated).not.toHaveBeenCalled();
  expect(sessionStorage.length).toBe(0);
  expect(localStorage.length).toBe(0);
});

test.each(["尚未初始化，未设置安全问题", "请求过于频繁，请稍后重试"]) ("displays server question errors: %s", async message => {
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={vi.fn()} />);
  await openRecovery();
  fetchMock.mockResolvedValueOnce(response({ error: { message } }, 429));
  click("下一步");
  expect(await screen.findByRole("alert")).toHaveTextContent(message);
  expect(screen.getByLabelText("用户名")).toBeEnabled();
  expect(screen.queryByLabelText("安全问题答案")).not.toBeInTheDocument();
});

test("failed verification cannot advance and clears the answer", async () => {
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={vi.fn()} />);
  await openRecovery();
  fetchMock.mockResolvedValueOnce(response({ question: "实际安全问题" }));
  click("下一步");
  await screen.findByLabelText("安全问题答案");
  submit();
  expect(fetchMock).toHaveBeenCalledTimes(1);
  change("安全问题答案", "错误输入");
  fetchMock.mockResolvedValueOnce(response({ error: { message: "答案错误" } }, 400));
  click("验证答案");
  expect(await screen.findByRole("alert")).toHaveTextContent("答案错误");
  expect(screen.getByLabelText("安全问题答案")).toHaveValue("");
  expect(screen.queryByLabelText("新密码")).not.toBeInTheDocument();
});

test("validates minimum password and confirmation, preserves server rejection without false success", async () => {
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={vi.fn()} />);
  await openRecovery();
  await verifyAnswer();
  change("新密码", "123"); change("确认新密码", "123"); submit();
  expect(screen.getByRole("alert")).toHaveTextContent("至少 8 位");
  change("新密码", "12345678"); change("确认新密码", "87654321"); submit();
  expect(screen.getByRole("alert")).toHaveTextContent("两次输入的密码不一致");
  expect(fetchMock).toHaveBeenCalledTimes(2);
  change("确认新密码", "12345678");
  fetchMock.mockResolvedValueOnce(response({ error: { message: "重置凭证已过期，请重新验证" } }, 400));
  click("重置密码");
  expect(await screen.findByRole("alert")).toHaveTextContent("重置凭证已过期，请重新验证");
  expect(screen.queryByText("密码已重置，请登录")).not.toBeInTheDocument();
});

test("returning and switching accounts discards token and all sensitive inputs", async () => {
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={vi.fn()} />);
  change("密码", "old-secret");
  await openRecovery();
  await verifyAnswer();
  change("新密码", "discard-me");
  click("返回登录");
  expect(screen.getByLabelText("密码")).toHaveValue("");
  await openRecoveryFor("另一个账号");
  expect(screen.queryByLabelText("新密码")).not.toBeInTheDocument();
  expect(screen.queryByText("服务端返回的问题")).not.toBeInTheDocument();
  fetchMock.mockResolvedValueOnce(response({ question: "另一个问题" }));
  submit();
  await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(3));
  expect(payload(2)).toEqual({ username: "另一个账号" });
});

test("busy login blocks duplicate submissions, disables fields and shows server errors", async () => {
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={vi.fn()} />);
  change("用户名", "账号"); change("密码", "password");
  let finish!: (value: Response) => void;
  fetchMock.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  click("登录"); submit();
  expect(screen.getByLabelText("用户名")).toBeDisabled();
  expect(screen.getByRole("button", { name: "忘记密码" })).toBeDisabled();
  expect(fetchMock).toHaveBeenCalledTimes(1);
  finish(response({ error: { message: "登录失败，请稍后重试" } }, 429));
  expect(await screen.findByRole("alert")).toHaveTextContent("登录失败，请稍后重试");
  expect(screen.getByRole("button", { name: "登录" })).toBeEnabled();
});

test.each(["question", "verify"]) ("return during pending %s discards the late response", async stage => {
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={vi.fn()} />);
  await openRecovery();
  if (stage === "verify") {
    fetchMock.mockResolvedValueOnce(response({ question: "实际问题" }));
    click("下一步"); await screen.findByLabelText("安全问题答案");
    change("安全问题答案", "测试输入");
  }
  let finish!: (value: Response) => void;
  fetchMock.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  click(stage === "question" ? "下一步" : "验证答案");
  const count = fetchMock.mock.calls.length;
  submit();
  expect(fetchMock).toHaveBeenCalledTimes(count);
  click("返回登录");
  await openRecovery();
  finish(response(stage === "question" ? { question: "迟到的问题" } : { resetToken: "late-token" }));
  await waitFor(() => expect(screen.getByLabelText("用户名")).toBeEnabled());
  expect(screen.queryByLabelText("新密码")).not.toBeInTheDocument();
  expect(screen.queryByLabelText("安全问题答案")).not.toBeInTheDocument();
});

test("missing question or reset token cannot unlock password reset", async () => {
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={vi.fn()} />);
  await openRecovery();
  fetchMock.mockResolvedValueOnce(response({ question: "" })); click("下一步");
  expect(await screen.findByRole("alert")).toHaveTextContent("未设置安全问题");
  fetchMock.mockResolvedValueOnce(response({ question: "实际问题" })); click("下一步");
  await screen.findByLabelText("安全问题答案"); change("安全问题答案", "测试输入");
  fetchMock.mockResolvedValueOnce(response({ resetToken: "" })); click("验证答案");
  expect(await screen.findByRole("alert")).toHaveTextContent("未取得重置凭证");
  expect(screen.queryByLabelText("新密码")).not.toBeInTheDocument();
});

test("changing accounts from reset discards token, clears fields and reacquires question", async () => {
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={vi.fn()} />);
  await openRecovery(); await verifyAnswer();
  change("新密码", "discard-password"); click("更换账号");
  change("用户名", "new-account");
  fetchMock.mockResolvedValueOnce(response({ question: "新账号问题" }));
  await userEvent.setup().type(screen.getByLabelText("用户名"), "{Enter}");
  await screen.findByText("新账号问题");
  expect(payload(2)).toEqual({ username: "new-account" });
  expect(screen.getByLabelText("安全问题答案")).toHaveValue("");
  expect(screen.queryByLabelText("新密码")).not.toBeInTheDocument();
});

test("reset submission blocks navigation until the server reports its outcome", async () => {
  render(<LoginPage runtimeRole="LEGACY" onAuthenticated={vi.fn()} />);
  await openRecovery(); await verifyAnswer();
  change("新密码", "replacement-password"); change("确认新密码", "replacement-password");
  let finish!: (value: Response) => void;
  fetchMock.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  click("重置密码");
  expect(screen.getByRole("button", { name: "返回登录" })).toBeDisabled();
  expect(screen.getByRole("button", { name: "更换账号" })).toBeDisabled();
  click("返回登录");
  expect(screen.getByRole("heading", { name: "设置新密码" })).toBeInTheDocument();
  finish(response(null, 204));
  expect(await screen.findByRole("status")).toHaveTextContent("密码已重置");
});

test("center password help never requests safety questions and returns to the existing login inputs", async () => {
  render(<LoginPage runtimeRole="CENTER" onAuthenticated={vi.fn()} />);
  change("用户名", "alice"); change("密码", "discard-password");
  click("忘记密码");
  expect(await screen.findByRole("heading", { name: "密码帮助" })).toBeInTheDocument();
  expect(screen.getByRole("heading", { name: "密码帮助" })).toHaveFocus();
  expect(screen.getByText(/普通账号.*项目经理/)).toBeInTheDocument();
  expect(screen.getByText(/Administrator.*完整.*中控.*初始化/)).toBeInTheDocument();
  expect(screen.queryByLabelText("安全问题答案")).not.toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "下一步" })).not.toBeInTheDocument();
  expect(fetchMock).not.toHaveBeenCalled();
  click("返回登录");
  expect(screen.getByLabelText("用户名")).toHaveValue("alice");
  expect(screen.getByLabelText("密码")).toHaveValue("");
  expect(screen.getByLabelText("用户名")).toHaveFocus();
});

test.each([undefined, "NODE"] as const)("unknown or non-browser runtime %s cannot open legacy recovery", async runtimeRole => {
  render(<LoginPage runtimeRole={runtimeRole} onAuthenticated={vi.fn()} />);
  expect(screen.getByRole("button", { name: "忘记密码" })).toBeDisabled();
  click("忘记密码");
  expect(screen.queryByRole("button", { name: "下一步" })).not.toBeInTheDocument();
  expect(screen.queryByLabelText("安全问题答案")).not.toBeInTheDocument();
  expect(fetchMock).not.toHaveBeenCalled();
});
