import { render, screen, within } from "@testing-library/react";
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

  it("names the storage event and keeps thresholds inside expanded details", async () => {
    const user = userEvent.setup();
    renderDrawer();
    expect(screen.getByRole("heading", { name: "磁盘空间不足 · 已用 92.0%" })).toBeInTheDocument();
    expect(screen.queryByText(/提醒阈值/)).not.toBeInTheDocument();
    const details = screen.getByRole("button", { name: "查看 /dev/vda1 · / 时间线" });
    expect(details).toHaveAttribute("aria-expanded", "false");
    await user.click(details);
    expect(details).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByText(/提醒阈值 80% · 警告阈值 90%/)).toBeInTheDocument();
  });

  it("shows current memory value in its event title without escalating source severity", () => {
    renderDrawer({ notifications: { ...notifications, events: [{ ...notifications.events[1], state: "ACTIVE_UNREAD", currentPercent: 83.6 }] } });
    const heading = screen.getByRole("heading", { name: "内存使用率 83.6%" });
    expect(heading.closest("article")).toHaveClass("notice--reminder");
    expect(within(heading.closest("article")!).getByText("提醒")).toBeInTheDocument();
  });

  it("uses factual backup event keys and leaves unknown outcomes unclassified", () => {
    const base = notifications.events[0];
    renderDrawer({ notifications: { unreadCount: 3, storageError: null, events: [
      { ...base, id: "failed", resourceKey: "DB_BACKUP", resourceLabel: "数据库自动备份", timeline: [{ occurredAt: base.lastChangedAt, action: "WARNING", message: "数据库自动备份连续三次失败，请查看执行记录" }] },
      { ...base, id: "retention", resourceKey: "DB_BACKUP_RETENTION", resourceLabel: "数据库自动备份", timeline: [{ occurredAt: base.lastChangedAt, action: "WARNING", message: "备份成功，但历史文件清理失败：权限不足" }] },
      { ...base, id: "unknown", resourceKey: "NEW_EVENT", resourceLabel: "新事件", timeline: [] },
    ] } });
    expect(screen.getByRole("heading", { name: "数据库自动备份失败" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "备份历史清理失败" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "新事件" })).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: /备份完成/ })).not.toBeInTheDocument();
  });

  it("surfaces storage failures instead of presenting a successful empty inbox", () => {
    renderDrawer({ notifications: { unreadCount: 0, events: [], storageError: "提醒记录读取失败" } });
    expect(screen.getByRole("alert")).toHaveTextContent("提醒记录读取失败");
    expect(screen.queryByText("暂无提醒")).not.toBeInTheDocument();
  });

  it.each([
    ["DISK:/dev/vda1@/", "应用所在磁盘", "磁盘使用率 92.0%"],
    ["CPU", "CPU", "CPU使用率 92.0%"],
    ["MEMORY", "内存", "内存使用率 92.0%"],
    ["DB_BACKUP", "数据库自动备份", "数据库自动备份"],
    ["CONFIG_DRIFT:LOGS", "应用日志配置", "应用配置发生变化"],
  ])("does not infer recovery from HANDLED for %s", (resourceKey, resourceLabel, title) => {
    renderDrawer({ notifications: { unreadCount: 0, storageError: null, events: [{
      ...notifications.events[0], resourceKey, resourceLabel, state: "HANDLED",
      timeline: [{ occurredAt: notifications.events[0].lastChangedAt, action: "HANDLED", message: "已人工处理" }],
    }] } });
    const heading = screen.getByRole("heading", { name: title });
    expect(heading.closest("article")).toHaveClass("notice--warning");
    expect(within(heading.closest("article")!).getByText("已处理")).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: /已恢复|已恢复一致/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /标记 .* 已处理/ })).not.toBeInTheDocument();
  });

  it("does not include handled events in the recovered filter", async () => {
    const user = userEvent.setup();
    renderDrawer({ notifications: { ...notifications, events: [
      { ...notifications.events[0], state: "HANDLED" }, notifications.events[1],
    ] } });
    await user.click(screen.getByRole("button", { name: "已恢复" }));
    expect(screen.queryByText("/dev/vda1 · /")).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "内存使用率已恢复 · 70.0%" })).toBeInTheDocument();
  });

  it.each(["RESOLVED_UNREAD", "RESOLVED_READ"] as const)("still shows explicit recovery for %s", (state) => {
    renderDrawer({ notifications: { unreadCount: 0, storageError: null, events: [
      { ...notifications.events[0], state },
      { ...notifications.events[1], state, currentPercent: 70 },
      { ...notifications.events[0], id: "backup-resolved", state, resourceKey: "DB_BACKUP", resourceLabel: "数据库自动备份" },
    ] } });
    expect(screen.getByRole("heading", { name: "磁盘空间已恢复 · 已用 92.0%" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "内存使用率已恢复 · 70.0%" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "数据库自动备份已恢复" })).toBeInTheDocument();
  });

  it("keeps keyboard focus in the drawer and restores the opener on close", async () => {
    const user = userEvent.setup();
    const opener = document.createElement("button");
    document.body.appendChild(opener);
    opener.focus();
    const { rerender, props } = renderDrawer();
    const close = screen.getByRole("button", { name: "关闭提醒" });
    expect(close).toHaveFocus();
    await user.tab({ shift: true });
    expect(screen.getByRole("button", { name: "全部标为已读" })).toHaveFocus();
    await user.tab();
    expect(close).toHaveFocus();
    await user.keyboard("{Escape}");
    expect(props.onClose).toHaveBeenCalledTimes(1);
    rerender(<SideDrawer {...props} open={false} />);
    expect(opener).toHaveFocus();
    opener.remove();
  });
});
