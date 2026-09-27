import { AlertTriangle, BellRing, Check, CheckCircle2, ChevronDown, ChevronUp, RefreshCw, X } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import type { NotificationEvent, NotificationView } from "../api/client";

type SideDrawerProps = {
  open: boolean;
  onClose: () => void;
  notifications: NotificationView | null;
  loading: boolean;
  error: string | null;
  onRetry: () => void;
  onMarkAllRead: () => void;
  onMarkRead: (id: string) => void;
  onHandle: (id: string) => void;
};

type Filter = "ALL" | "WARNING" | "REMINDER" | "UNREAD" | "RESOLVED";

const filters: Array<{ id: Filter; label: string }> = [
  { id: "ALL", label: "全部" }, { id: "WARNING", label: "警告" }, { id: "REMINDER", label: "提醒" },
  { id: "UNREAD", label: "未读" }, { id: "RESOLVED", label: "已恢复" },
];

function isUnread(event: NotificationEvent) {
  return event.state.endsWith("_UNREAD");
}

function isResolved(event: NotificationEvent) {
  return event.state.startsWith("RESOLVED_");
}

function stateLabel(event: NotificationEvent) {
  if (event.state === "HANDLED") return "已处理";
  if (isResolved(event)) return "已恢复";
  return event.severity === "WARNING" ? "警告" : "提醒";
}

function isResourceMetric(event: NotificationEvent) {
  return event.resourceKey === "CPU" || event.resourceKey === "MEMORY" || event.resourceKey.startsWith("DISK:");
}

function latestMessage(event: NotificationEvent) {
  return event.timeline[event.timeline.length - 1]?.message ?? "";
}

function formatTime(value: string) {
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : new Intl.DateTimeFormat("zh-CN", {
    month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false,
  }).format(date);
}

export function SideDrawer({ open, onClose, notifications, loading, error, onRetry, onMarkAllRead, onMarkRead, onHandle }: SideDrawerProps) {
  const closeRef = useRef<HTMLButtonElement>(null);
  const [filter, setFilter] = useState<Filter>("ALL");
  const [expandedId, setExpandedId] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    closeRef.current?.focus();
    const closeOnEscape = (event: KeyboardEvent) => event.key === "Escape" && onClose();
    window.addEventListener("keydown", closeOnEscape);
    return () => window.removeEventListener("keydown", closeOnEscape);
  }, [open, onClose]);

  if (!open) return null;

  const events = notifications?.events ?? [];
  const filtered = events.filter((event) => {
    if (filter === "WARNING" || filter === "REMINDER") return event.severity === filter;
    if (filter === "UNREAD") return isUnread(event);
    if (filter === "RESOLVED") return isResolved(event) || event.state === "HANDLED";
    return true;
  });

  return (
    <div className="overlay" data-testid="alerts-overlay" onMouseDown={(event) => event.target === event.currentTarget && onClose()}>
      <aside className="side-drawer" role="dialog" aria-modal="true" aria-labelledby="alerts-title">
        <div className="side-drawer__header">
          <div>
            <h2 id="alerts-title">提醒</h2>
            <span>{notifications?.unreadCount ?? 0} 条未读</span>
          </div>
          <button ref={closeRef} className="icon-button" type="button" aria-label="关闭提醒" title="关闭提醒" onClick={onClose}>
            <X size={18} />
          </button>
        </div>
        <div className="notice-filters" aria-label="提醒筛选">
          {filters.map((item) => (
            <button key={item.id} type="button" className={filter === item.id ? "is-active" : ""}
              aria-pressed={filter === item.id} onClick={() => setFilter(item.id)}>{item.label}</button>
          ))}
        </div>
        <div className="notice-list">
          {loading && !notifications ? <div className="notice-state"><RefreshCw className="spin" size={18} />正在读取</div> : null}
          {error ? <div className="notice-state notice-state--error"><span>{error}</span><button type="button" onClick={onRetry}>重新加载</button></div> : null}
          {!loading && !error && filtered.length === 0 ? <div className="notice-state"><CheckCircle2 size={19} />暂无提醒</div> : null}
          {filtered.map((event) => {
            const expanded = expandedId === event.id;
            return (
              <article key={event.id} className={`notice notice--${event.severity.toLowerCase()}${isUnread(event) ? " notice--unread" : ""}`}>
                <div className="notice__icon">{event.severity === "WARNING" ? <AlertTriangle size={17} /> : <BellRing size={17} />}</div>
                <div className="notice__body">
                  <div className="notice__heading"><strong>{event.resourceLabel}</strong><span>{stateLabel(event)}</span></div>
                  <p>{isResourceMetric(event)
                    ? `当前 ${event.currentPercent.toFixed(1)}% · 提醒 ${event.reminderThreshold}% · 警告 ${event.warningThreshold}%`
                    : latestMessage(event)}</p>
                  <div className="notice__meta"><time>{formatTime(event.lastChangedAt)}</time>
                    <button type="button" aria-label={`查看 ${event.resourceLabel} 时间线`} onClick={() => setExpandedId(expanded ? null : event.id)}>
                      {expanded ? <ChevronUp size={15} /> : <ChevronDown size={15} />}</button>
                  </div>
                  {expanded ? <div className="notice__timeline">{event.timeline.map((entry, index) => (
                    <div key={`${entry.occurredAt}-${index}`}><time>{formatTime(entry.occurredAt)}</time><span>{entry.message}</span></div>
                  ))}</div> : null}
                  <div className="notice__actions">
                    {isUnread(event) ? <button type="button" aria-label={`标记 ${event.resourceLabel} 已读`} onClick={() => onMarkRead(event.id)}><Check size={14} />标为已读</button> : null}
                    {isResolved(event) ? <button type="button" aria-label={`标记 ${event.resourceLabel} 已处理`} onClick={() => onHandle(event.id)}>标记已处理</button> : null}
                  </div>
                </div>
              </article>
            );
          })}
        </div>
        <button className="drawer-action" type="button" disabled={!notifications?.unreadCount || loading} onClick={onMarkAllRead}>
          <CheckCircle2 size={16} />全部标为已读
        </button>
      </aside>
    </div>
  );
}
