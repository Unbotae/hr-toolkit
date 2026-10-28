import { AlertTriangle, BellRing, Check, CheckCircle2, ChevronDown, ChevronUp, Inbox, RefreshCw, X } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import type { NotificationEvent, NotificationView } from "../api/client";
import "./notification-drawer.css";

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

function eventTitle(event: NotificationEvent) {
  const value = Number.isFinite(event.currentPercent) ? `${event.currentPercent.toFixed(1)}%` : "待采集";
  if (event.resourceKey.startsWith("DISK:")) {
    if (event.state === "HANDLED") return `磁盘使用率 ${value}`;
    return isResolved(event) ? `磁盘空间已恢复 · 已用 ${value}` : `磁盘空间不足 · 已用 ${value}`;
  }
  if (event.resourceKey === "CPU" || event.resourceKey === "MEMORY") {
    const name = event.resourceKey === "CPU" ? "CPU" : "内存";
    return `${name}使用率${isResolved(event) ? "已恢复 · " : " "}${value}`;
  }
  if (event.resourceKey.startsWith("CONFIG_DRIFT")) return isResolved(event) ? "配置已恢复一致" : "应用配置发生变化";
  if (event.resourceKey === "DB_BACKUP") {
    if (event.state === "HANDLED") return "数据库自动备份";
    return isResolved(event) ? "数据库自动备份已恢复" : "数据库自动备份失败";
  }
  const titles: Record<string, string> = {
    DB_BACKUP_RECOVERED: "数据库自动备份完成",
    DB_BACKUP_RETENTION: "备份历史清理失败",
    DB_BACKUP_MISSED: "数据库自动备份未执行",
    DB_BACKUP_BINDING_CHANGED: "自动备份配置发生变化",
    DB_BACKUP_INTERRUPTED: "数据库自动备份中断",
    DB_BACKUP_OPERATION_INTERRUPTED: "数据库备份中断",
    DB_BACKUP_SCHEDULER: "自动备份计划异常",
    DB_BACKUP_MARKER: "自动备份状态异常",
  };
  return titles[event.resourceKey] ?? event.resourceLabel;
}

function formatTime(value: string) {
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : new Intl.DateTimeFormat("zh-CN", {
    month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false,
  }).format(date);
}

export function SideDrawer({ open, onClose, notifications, loading, error, onRetry, onMarkAllRead, onMarkRead, onHandle }: SideDrawerProps) {
  const closeRef = useRef<HTMLButtonElement>(null);
  const drawerRef = useRef<HTMLElement>(null);
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;
  const [filter, setFilter] = useState<Filter>("ALL");
  const [expandedId, setExpandedId] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    closeRef.current?.focus();
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") { event.preventDefault(); onCloseRef.current(); }
      if (event.key !== "Tab") return;
      const controls = drawerRef.current?.querySelectorAll<HTMLElement>("button:not(:disabled), [tabindex='0']");
      if (!controls?.length) return;
      const first = controls[0];
      const last = controls[controls.length - 1];
      if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus(); }
      else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus(); }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => { window.removeEventListener("keydown", onKeyDown); if (opener?.isConnected) opener.focus(); };
  }, [open]);

  if (!open) return null;

  const events = notifications?.events ?? [];
  const filtered = events.filter((event) => {
    if (filter === "WARNING" || filter === "REMINDER") return event.severity === filter;
    if (filter === "UNREAD") return isUnread(event);
    if (filter === "RESOLVED") return isResolved(event);
    return true;
  });
  const loadError = error || notifications?.storageError;

  return (
    <div className="overlay" data-testid="alerts-overlay" onMouseDown={(event) => event.target === event.currentTarget && onClose()}>
      <aside ref={drawerRef} className="side-drawer side-drawer--events" role="dialog" aria-modal="true" aria-labelledby="alerts-title">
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
          {loadError ? <div className="notice-state notice-state--error" role="alert"><span>{loadError}</span><button type="button" disabled={loading} onClick={onRetry}>重新加载</button></div> : null}
          {!loading && !loadError && filtered.length === 0 ? <div className="notice-state"><Inbox size={19} />{events.length ? "没有符合筛选的提醒" : "暂无提醒"}</div> : null}
          {filtered.map((event) => {
            const expanded = expandedId === event.id;
            return (
              <article key={event.id} className={`notice notice--${event.severity.toLowerCase()}${isUnread(event) ? " notice--unread" : ""}`}>
                <div className="notice__icon">{event.severity === "WARNING" ? <AlertTriangle size={17} /> : <BellRing size={17} />}</div>
                <div className="notice__body">
                  <div className="notice__heading"><h3>{eventTitle(event)}</h3><span>{stateLabel(event)}</span></div>
                  <p className="notice__object">{event.resourceLabel}</p>
                  {!isResourceMetric(event) && latestMessage(event) && latestMessage(event) !== eventTitle(event) && <p className="notice__summary">{latestMessage(event)}</p>}
                  <div className="notice__meta"><time dateTime={event.lastChangedAt} title={event.lastChangedAt}>{formatTime(event.lastChangedAt)}</time>
                    <button type="button" title={expanded ? "收起详情" : "展开详情"} aria-label={`查看 ${event.resourceLabel} 时间线`} aria-expanded={expanded} aria-controls={`notice-details-${event.id}`} onClick={() => setExpandedId(expanded ? null : event.id)}>
                      {expanded ? <ChevronUp size={15} /> : <ChevronDown size={15} />}</button>
                  </div>
                  {expanded ? <div id={`notice-details-${event.id}`} className="notice__timeline">
                    {isResourceMetric(event) && <p>提醒阈值 {event.reminderThreshold}% · 警告阈值 {event.warningThreshold}%</p>}
                    {event.timeline.map((entry, index) => (
                      <div key={`${entry.occurredAt}-${index}`}><time dateTime={entry.occurredAt} title={entry.occurredAt}>{formatTime(entry.occurredAt)}</time><span>{entry.message}</span></div>
                    ))}
                    {!event.timeline.length && <p>暂无事件详情</p>}
                  </div> : null}
                  <div className="notice__actions">
                    {isUnread(event) ? <button type="button" disabled={loading} aria-label={`标记 ${event.resourceLabel} 已读`} onClick={() => onMarkRead(event.id)}><Check size={14} />标为已读</button> : null}
                    {isResolved(event) ? <button type="button" disabled={loading} aria-label={`标记 ${event.resourceLabel} 已处理`} onClick={() => onHandle(event.id)}>标记已处理</button> : null}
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
