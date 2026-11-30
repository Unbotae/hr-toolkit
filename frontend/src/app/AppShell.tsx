import {
  Bell,
  ChevronLeft,
  ChevronRight,
  LogOut,
  Menu,
  PanelLeftClose,
  PanelLeftOpen,
  Server,
  Settings,
  ShieldCheck,
  ShieldOff,
  X,
} from "lucide-react";
import type { MutableRefObject, ReactNode } from "react";
import { NavLink, useLocation } from "react-router-dom";
import type { NavigationGroup, NavigationItem } from "./navigation";

const companyLogo = new URL("../assets/login/company-logo.png", import.meta.url).href;
const companySymbol = new URL("../assets/login/company-favicon.svg", import.meta.url).href;

type AppShellProps = {
  children: ReactNode;
  applicationName: string;
  node?: { name: string; home: string; operator: string };
  groups: NavigationGroup[];
  referenceItem: NavigationItem;
  collapsed: boolean;
  mobileOpen: boolean;
  unlocked: boolean;
  onToggleCollapsed: () => void;
  onToggleMobile: () => void;
  onCloseMobile: () => void;
  onOpenAlerts: () => void;
  notificationUnreadCount: number;
  notificationSeverity: "WARNING" | "REMINDER" | null;
  onUnlock: () => void;
  unlockTriggerRef: MutableRefObject<HTMLButtonElement | null>;
  onLock: () => void;
  onOpenSettings: () => void;
  onLogout: () => void;
  onUnavailable: (label: string, requiresUnlock?: boolean, target?: string) => void;
};

function NavigationLink({ item, collapsed, onUnavailable }: { item: NavigationItem; collapsed: boolean; onUnavailable: AppShellProps["onUnavailable"] }) {
  const Icon = item.icon;
  if (item.disabled) {
    return (
      <button className="nav-item nav-item--disabled" type="button" title={item.disabledReason} aria-label={`${item.label}，${item.disabledReason}`} onClick={() => onUnavailable(item.disabledReason ?? "当前不可用", item.requiresUnlock, item.label)}>
        <Icon size={18} /><span>{item.label}</span><span className="nav-item__lock" aria-hidden="true">·</span>
      </button>
    );
  }
  return (
    <NavLink className={({ isActive }) => `nav-item${isActive ? " nav-item--active" : ""}`} to={item.path} title={collapsed ? item.label : undefined}>
      <Icon size={18} /><span>{item.label}</span>
    </NavLink>
  );
}

export function AppShell(props: AppShellProps) {
  const location = useLocation();
  const activeItem = [...props.groups.flatMap((group) => group.items), props.referenceItem].find((item) => item.path === location.pathname);
  const currentLabel = location.pathname === "/settings" ? "设置" : activeItem?.label ?? "服务器状态";
  const operator = props.node?.operator || "admin";

  return (
    <div className={`app-shell${props.collapsed ? " app-shell--collapsed" : ""}${props.mobileOpen ? " app-shell--mobile-open" : ""}`}>
      <div className="mobile-scrim" onClick={props.onCloseMobile} aria-hidden="true" />
      <aside className="sidebar">
        <div className="brand">
          <img className="brand__logo" src={companyLogo} alt="新人力" />
          <img className="brand__symbol" src={companySymbol} alt="" />
          <span className="brand__separator" aria-hidden="true" />
          <strong className="brand__title">实施控制台</strong>
          <button className="sidebar__mobile-close" type="button" aria-label="关闭导航" onClick={props.onCloseMobile}><X size={18} /></button>
        </div>
        <nav aria-label="主导航" data-collapsed={props.collapsed}>
          <div className="nav-scroll">
            {props.groups.map((group) => (
              <section className="nav-group" key={group.id} aria-labelledby={`group-${group.id}`}>
                <h2 id={`group-${group.id}`}>{group.label}</h2>
                {group.items.map((item) => <NavigationLink key={item.id} item={item} collapsed={props.collapsed} onUnavailable={props.onUnavailable} />)}
              </section>
            ))}
          </div>
          {props.node && <div className="nav-return">
            <a className="nav-item" href={props.node.home} title="返回服务器清单" aria-label="返回服务器清单">
              <Server size={18} /><span>返回服务器清单</span>
            </a>
          </div>}
          <div className="nav-footer">
            <NavigationLink item={props.referenceItem} collapsed={props.collapsed} onUnavailable={props.onUnavailable} />
            <button className="sidebar-toggle" type="button" aria-label={props.collapsed ? "展开侧栏" : "折叠侧栏"} title={props.collapsed ? "展开侧栏" : "折叠侧栏"} onClick={props.onToggleCollapsed}>
              {props.collapsed ? <PanelLeftOpen size={18} /> : <PanelLeftClose size={18} />}<span>{props.collapsed ? "展开" : "折叠侧栏"}</span>
            </button>
          </div>
        </nav>
      </aside>

      <div className="workspace">
        <header className="topbar">
          <div className="topbar__context">
            <button className="icon-button topbar__menu" type="button" aria-label="打开导航" onClick={props.onToggleMobile}><Menu size={19} /></button>
            <div><strong>{props.node?.name || props.applicationName}</strong></div>
            <ChevronRight size={15} aria-hidden="true" />
            <span className="topbar__current">{currentLabel}</span>
          </div>
          <div className="topbar__actions">
            <button className={`icon-button notification-button${props.notificationSeverity === "REMINDER" ? " notification-button--reminder" : ""}`}
              type="button" aria-label={`查看提醒，${props.notificationUnreadCount ? `${props.notificationUnreadCount} 条未读` : "无未读"}`}
              title="提醒" onClick={props.onOpenAlerts}><Bell size={18} />
              {props.notificationUnreadCount > 0 ? <span>{props.notificationUnreadCount > 99 ? "99+" : props.notificationUnreadCount}</span> : null}</button>
            {props.unlocked ? (
              <button className="security-button security-button--unlocked" type="button"
                aria-label={props.node ? "运维包已启用，点击关闭本窗口运维" : "二级功能已解锁，点击锁定"}
                title={props.node ? "关闭本窗口运维" : undefined}
                onClick={props.onLock}><ShieldCheck size={17} /><span>{props.node ? "运维包已启用" : "已解锁"}</span></button>
            ) : (
              <button ref={props.unlockTriggerRef} className="security-button" type="button"
                aria-label={props.node ? "启用运维包" : "二级功能未解锁"} onClick={props.onUnlock}>
                <ShieldOff size={17} /><span>{props.node ? "启用运维包" : "二级功能"}</span>
              </button>
            )}
            <span className="topbar__divider" />
            {(!props.node || props.unlocked) && <button className="icon-button" type="button" aria-label="打开设置" title="设置" onClick={props.onOpenSettings}><Settings size={18} /></button>}
            <button className="user-button" type="button" aria-label={`当前用户 ${operator}`}>
              <span>{operator.charAt(0).toUpperCase()}</span><b>{operator}</b>
            </button>
            <button className="icon-button" type="button" aria-label="退出登录" title="退出" onClick={props.onLogout}><LogOut size={18} /></button>
          </div>
        </header>
        <main className="main-content">{props.children}</main>
      </div>
    </div>
  );
}
