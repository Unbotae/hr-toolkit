import { act, fireEvent, render, screen, within } from "@testing-library/react";
import { useState } from "react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { UnlockDialog } from "./UnlockDialog";

function Example({ pending }: { pending: Promise<void> }) {
  const [open, setOpen] = useState(false), [recovery, setRecovery] = useState(false);
  return <><button onClick={() => setOpen(true)}>打开密码窗口</button>
    <UnlockDialog open={open} onClose={() => setOpen(false)} onUnlock={() => pending}
      onForgotPassword={() => { setOpen(false); setRecovery(true); }} />
    {recovery && <section role="dialog" aria-label="找回密码"><button autoFocus>关闭找回</button><span>正在读取安全问题</span></section>}
  </>;
}

function begin() {
  screen.getByText("打开密码窗口").focus();
  fireEvent.click(screen.getByText("打开密码窗口"));
  fireEvent.change(screen.getByLabelText("二级密码"), { target: { value: "fixture-only" } });
  fireEvent.submit(screen.getByRole("button", { name: "解锁运维操作" }).closest("form")!);
}

describe("unlock dialog asynchronous lifecycle", () => {
  afterEach(() => vi.useRealTimers());

  it("ignores a late rejection after closing instead of focusing the exiting password field", async () => {
    vi.useFakeTimers(); let reject!: (error: Error) => void;
    const pending = new Promise<void>((_, fail) => { reject = fail; }); render(<Example pending={pending} />);
    begin(); fireEvent.click(screen.getByRole("button", { name: "关闭解锁窗口" }));
    await act(async () => { reject(new Error("迟到的验证失败")); });
    act(() => vi.advanceTimersByTime(0));
    expect(screen.getByText("打开密码窗口")).toHaveFocus();
    expect(screen.queryByText("迟到的验证失败")).not.toBeInTheDocument();
  });

  it("focuses the fresh password input when reopened with an older request still pending", () => {
    vi.useFakeTimers(); render(<Example pending={new Promise<void>(() => undefined)} />);
    begin(); fireEvent.click(screen.getByRole("button", { name: "关闭解锁窗口" }));
    screen.getByText("打开密码窗口").focus(); fireEvent.click(screen.getByText("打开密码窗口")); act(() => vi.advanceTimersByTime(0));
    expect(screen.getByLabelText("二级密码")).toHaveFocus();
    expect(screen.getByLabelText("二级密码")).toHaveValue("");
  });

  it("does not steal focus from a non-access recovery dialog during question loading", () => {
    vi.useFakeTimers(); render(<Example pending={Promise.resolve()} />);
    screen.getByText("打开密码窗口").focus(); fireEvent.click(screen.getByText("打开密码窗口")); fireEvent.click(screen.getByRole("button", { name: "忘记密码" }));
    act(() => vi.advanceTimersByTime(0));
    expect(within(screen.getByRole("dialog", { name: "找回密码" })).getByRole("button")).toHaveFocus();
  });
});
