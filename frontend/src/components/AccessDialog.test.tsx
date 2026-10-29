import { act, fireEvent, render, screen } from "@testing-library/react";
import { useRef, useState } from "react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { AccessDialog } from "./AccessDialog";

function Example() {
  const [open, setOpen] = useState(false);
  const initial = useRef<HTMLButtonElement>(null);
  return <><button onClick={() => setOpen(true)}>打开</button>
    <AccessDialog open={open} labelledBy="example-title" initialFocus={initial} onClose={() => setOpen(false)}>
      <h2 id="example-title">验证弹窗</h2><button ref={initial} onClick={() => setOpen(false)}>关闭</button>
    </AccessDialog></>;
}

describe("AccessDialog lifecycle", () => {
  afterEach(() => vi.useRealTimers());

  it("retains an inaccessible exit surface for 140ms and then removes it", () => {
    vi.useFakeTimers(); const { container } = render(<Example />);
    fireEvent.click(screen.getByText("打开")); fireEvent.click(screen.getByText("关闭"));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(container.querySelector('.access-overlay--closing')).not.toBeNull();
    expect(container.querySelector('.access-overlay--closing')).toHaveAttribute("inert");
    act(() => vi.advanceTimersByTime(139));
    expect(container.querySelector('.access-overlay')).not.toBeNull();
    act(() => vi.advanceTimersByTime(1));
    expect(container.querySelector('.access-overlay')).toBeNull();
  });

  it("cancels stale exit cleanup when reopened before the animation ends", () => {
    vi.useFakeTimers(); render(<Example />);
    fireEvent.click(screen.getByText("打开")); fireEvent.click(screen.getByText("关闭"));
    act(() => vi.advanceTimersByTime(50)); fireEvent.click(screen.getByText("打开"));
    act(() => vi.advanceTimersByTime(200));
    expect(screen.getByRole("dialog", { name: "验证弹窗" })).toBeInTheDocument();
    expect(screen.getByText("关闭")).toHaveFocus();
  });
});
