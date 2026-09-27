import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";
import { SideDrawer } from "./SideDrawer";
import type { NotificationView } from "../api/client";

const notifications: NotificationView = {
  unreadCount: 2,
  storageError: null,
  events: [
    {
      id: "warning-1", resourceKey: "DISK:/dev/vda1@/", resourceLabel: "/dev/vda1 · /",
      severity: "WARNING", state: "ACTIVE_UNREAD", currentPercent: 92,
      reminderThreshold: 80, warningThreshold: 90,
      firstAt: "2026-09-26T10:00:00Z", lastChangedAt: "2026-09-26T10:02:00Z",
      timeline: [{ occurredAt: "2026-09-26T10:00:00Z", action: "REMINDER", message: "使用率达到 82.0%" },
        { occurredAt: "2026-09-26T10:02:00Z", action: "WARNING", message: "使用率变为 92.0%" }],
    },
    {
      id: "reminder-1", resourceKey: "MEMORY", resourceLabel: "内存",
      severity: "REMINDER", state: "RESOLVED_UNREAD", currentPercent: 70,
      reminderThreshold: 80, warningThreshold: 95,
      firstAt: "2026-09-26T09:00:00Z", lastChangedAt: "2026-09-26T09:10:00Z",
      timeline: [{ occurredAt: "2026-09-26T09:00:00Z", action: "REMINDER", message: "使用率达到 81.0%" },
        { occurredAt: "2026-09-26T09:10:00Z", action: "RESOLVED", message: "使用率已恢复至 70.0%" }],
    },
  ],
};

function renderDrawer(overrides: Partial<React.ComponentProps<typeof SideDrawer>> = {}) {
  const props: React.ComponentProps<typeof SideDrawer> = {
    open: true,
    onClose: vi.fn(),
    notifications,
    loading: false,
    error: null,
    onRetry: vi.fn(),
    onMarkAllRead: vi.fn(),
    onMarkRead: vi.fn(),
    onHandle: vi.fn(),
    ...overrides,
  };
  return { ...render(<SideDrawer {...props} />), props };
}

describe("SideDrawer", () => {
  it("shows real unread count and filters warning events", async () => {
    const user = userEvent.setup();
    renderDrawer();

    expect(screen.getByText("2 条未读")).toBeInTheDocument();
    expect(screen.getByText("/dev/vda1 · /")).toBeInTheDocument();
    expect(screen.getByText("内存")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "警告" }));
    expect(screen.getByText("/dev/vda1 · /")).toBeInTheDocument();
    expect(screen.queryByText("内存")).not.toBeInTheDocument();
  });

  it("marks one event read and handles only a resolved event", async () => {
    const user = userEvent.setup();
    const { props } = renderDrawer();

    await user.click(screen.getByRole("button", { name: "标记 /dev/vda1 · / 已读" }));
    expect(props.onMarkRead).toHaveBeenCalledWith("warning-1");

    await user.click(screen.getByRole("button", { name: "查看 内存 时间线" }));
    expect(screen.getByText("使用率已恢复至 70.0%")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "标记 内存 已处理" }));
    expect(props.onHandle).toHaveBeenCalledWith("reminder-1");
    expect(screen.queryByRole("button", { name: "标记 /dev/vda1 · / 已处理" })).not.toBeInTheDocument();
  });

  it("renders compact empty and retry states", async () => {
    const user = userEvent.setup();
    const { rerender, props } = renderDrawer({ notifications: { unreadCount: 0, events: [], storageError: null } });
    expect(screen.getByText("暂无提醒")).toBeInTheDocument();

    rerender(<SideDrawer {...props} notifications={null} error="提醒读取失败" />);
    expect(screen.getByText("提醒读取失败")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "重新加载" }));
    expect(props.onRetry).toHaveBeenCalled();
  });

  it("shows the event message instead of fake percentages for operational notifications", () => {
    renderDrawer({
      notifications: {
        unreadCount: 1,
        storageError: null,
        events: [{
          id: "config-1", resourceKey: "CONFIG_DRIFT", resourceLabel: "应用日志配置",
          severity: "REMINDER", state: "RESOLVED_UNREAD", currentPercent: 0,
          reminderThreshold: 0, warningThreshold: 0,
          firstAt: "2026-09-26T09:00:00Z", lastChangedAt: "2026-09-26T09:10:00Z",
          timeline: [{ occurredAt: "2026-09-26T09:10:00Z", action: "RESOLVED", message: "配置已恢复一致" }],
        }],
      },
    });

    expect(screen.getByText("配置已恢复一致")).toBeInTheDocument();
    expect(screen.queryByText(/当前 0\.0%/)).not.toBeInTheDocument();
  });
});
