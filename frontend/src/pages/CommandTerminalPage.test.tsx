import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api } from "../api/client";
import { CommandTerminalPage } from "./CommandTerminalPage";

const write = vi.fn(); const paste = vi.fn(); const focus = vi.fn();
vi.mock("@xterm/xterm", () => ({ Terminal: class {
  cols = 120; rows = 32; options = {}; open() { } loadAddon() { } clear() { } write = write; paste = paste; focus = focus;
  onData(callback: (value: string) => void) { this.data = callback; return { dispose() {} }; }
  data?: (value: string) => void; dispose() { }
} }));
vi.mock("@xterm/addon-fit", () => ({ FitAddon: class { fit() { } } }));

class FakeSocket {
  static OPEN = 1;
  static instances: FakeSocket[] = [];
  binaryType = ""; readyState = 1; onopen: (() => void) | null = null;
  onmessage: ((event: { data: ArrayBuffer }) => void) | null = null;
  onclose: (() => void) | null = null; onerror: (() => void) | null = null;
  send = vi.fn(); close = vi.fn();
  constructor(public url: string) { FakeSocket.instances.push(this); queueMicrotask(() => this.onopen?.()); }
}

describe("CommandTerminalPage", () => {
  afterEach(() => { vi.restoreAllMocks(); FakeSocket.instances = []; write.mockClear(); paste.mockClear(); });

  it("measures the PTY in an unpadded inner mount so the last row remains visible", () => {
    render(<CommandTerminalPage csrfToken="csrf" />);
    const mount = screen.getByLabelText("Shell 终端");
    expect(mount).toHaveClass("terminal-mount");
    expect(mount.parentElement).toHaveClass("terminal-canvas");
  });

  it("opens a PTY websocket and fills rather than executes shortcut commands", async () => {
    vi.stubGlobal("WebSocket", FakeSocket);
    vi.spyOn(api, "terminalTicket").mockResolvedValue({ ticket: "ticket-1", expiresAt: "2026-09-27T10:00:30Z" });
    const user = userEvent.setup();
    render(<CommandTerminalPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    expect(await screen.findByText("已连接")).toBeInTheDocument();
    expect(FakeSocket.instances[0].url).toContain("/api/terminal/ws?ticket=ticket-1");
    await user.click(screen.getByRole("button", { name: "填入 free -h" }));
    expect(paste).toHaveBeenCalledWith("free -h");
    expect(FakeSocket.instances[0].send).not.toHaveBeenCalledWith(expect.stringContaining("free -h"));
  });

  it("requires unlock and can create a fresh shell after disconnect", async () => {
    vi.stubGlobal("WebSocket", FakeSocket);
    vi.spyOn(api, "terminalTicket").mockResolvedValue({ ticket: "ticket-2", expiresAt: "2026-09-27T10:00:30Z" });
    const requireUnlock = vi.fn(); const user = userEvent.setup();
    const { rerender } = render(<CommandTerminalPage csrfToken="csrf" unlocked={false} unlockToken="" windowId="window-a" onRequireUnlock={requireUnlock} />);
    expect(screen.getByText("终端未连接")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "连接终端" }));
    expect(requireUnlock).toHaveBeenCalledOnce();

    rerender(<CommandTerminalPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" onRequireUnlock={requireUnlock} />);
    await user.click(screen.getByRole("button", { name: "连接终端" }));
    await waitFor(() => expect(FakeSocket.instances).toHaveLength(1));
  });
});
