import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from "react";
import { NavLink, useLocation } from "react-router-dom";
import { BookOpen, ChevronRight, LoaderCircle, LogOut, Menu, PanelLeftClose, PanelLeftOpen, X, type LucideIcon } from "lucide-react";
import "../app-shell.css";
import "./center.css";

const logo = new URL("../../assets/login/company-logo.png", import.meta.url).href;
const symbol = new URL("../../assets/login/company-favicon.svg", import.meta.url).href;
export type CenterNavigationItem = { id: string; label: string; icon: LucideIcon; path?: string; disabledReason?: string };
export type CenterNavigationGroup = { id: string; label: string; items: CenterNavigationItem[] };

export function CenterShell({ username, groupLabel, groups, reference, children, onLogout, loggingOut, logoutError }: {
  username: string; groupLabel: string; groups: CenterNavigationGroup[]; reference: boolean; children: ReactNode;
  onLogout: () => void; loggingOut: boolean; logoutError: string | null;
}) {
  const [collapsed, setCollapsed] = useState(false);
  const [mobileOpen, setMobileOpen] = useState(false);
  const [mobile, setMobile] = useState(() => window.matchMedia("(max-width: 768px)").matches);
  const menu = useRef<HTMLButtonElement>(null);
  const close = useRef<HTMLButtonElement>(null);
  const sidebar = useRef<HTMLElement | null>(null);
  const wasMobileOpen = useRef(false);
  const location = useLocation();
  const current = import.meta.env.MODE !== "regular" && import.meta.env.MODE !== "maintenance" && location.pathname === "/reference/linux" ? "Linux 语句速查"
    : groups.flatMap(group => group.items).find(item => item.path === location.pathname)?.label ?? groupLabel;
  useEffect(() => { document.title = "HR控制台"; }, []);
  useEffect(() => {
    const media = window.matchMedia("(max-width: 768px)");
    const changed = (event: MediaQueryListEvent) => {
      setMobile(event.matches);
      if (!event.matches) setMobileOpen(false);
    };
    media.addEventListener("change", changed);
    return () => media.removeEventListener("change", changed);
  }, []);
  useLayoutEffect(() => {
    if (mobile && mobileOpen) { wasMobileOpen.current = true; close.current?.focus(); }
    else if (wasMobileOpen.current) {
      wasMobileOpen.current = false;
      if (mobile) menu.current?.focus();
      else sidebar.current?.querySelector<HTMLElement>('a[aria-current="page"], button.sidebar-toggle')?.focus();
    }
  }, [mobile, mobileOpen]);
  useEffect(() => {
    if (!mobileOpen) return;
    const keydown = (event: KeyboardEvent) => {
      if (event.key === "Escape") setMobileOpen(false);
      if (event.key !== "Tab") return;
      const elements = Array.from(sidebar.current?.querySelectorAll<HTMLElement>("a[href], button:not(:disabled)") ?? []);
      const first = elements[0], last = elements[elements.length - 1];
      if (event.shiftKey && (document.activeElement === first || !sidebar.current?.contains(document.activeElement))) { event.preventDefault(); last?.focus(); }
      else if (!event.shiftKey && (document.activeElement === last || !sidebar.current?.contains(document.activeElement))) { event.preventDefault(); first?.focus(); }
    };
    window.addEventListener("keydown", keydown);
    return () => window.removeEventListener("keydown", keydown);
  }, [mobileOpen]);
  function closeNavigation() { setMobileOpen(false); }
  return <div className={`app-shell center-shell${collapsed ? " app-shell--collapsed" : ""}${mobileOpen ? " app-shell--mobile-open" : ""}`}>
    <div className="mobile-scrim" onClick={closeNavigation} aria-hidden="true" />
    <aside ref={element => { sidebar.current = element; element?.toggleAttribute("inert", mobile && !mobileOpen); }} className="sidebar" aria-label="工作区导航"
      aria-hidden={mobile && !mobileOpen ? true : undefined} role={mobile && mobileOpen ? "dialog" : undefined} aria-modal={mobile && mobileOpen ? true : undefined}>
      <div className="brand"><img className="brand__logo" src={logo} alt="新人力" /><img className="brand__symbol" src={symbol} alt="" />
        <span className="brand__separator" aria-hidden="true" /><strong className="brand__title">实施控制台</strong>
        <button ref={close} type="button" className="sidebar__mobile-close" aria-label="关闭导航" title="关闭导航" onClick={closeNavigation}><X size={18} /></button>
      </div>
      <nav aria-label="主导航"><div className="nav-scroll">{groups.map(group => <section className="nav-group" key={group.id}><h2>{group.label}</h2>
        {group.items.map(item => item.path
          ? <NavLink key={item.id} to={item.path} className={({ isActive }) => `nav-item${isActive ? " nav-item--active" : ""}`}
              title={item.label} onClick={() => { if (mobileOpen) closeNavigation(); }}><item.icon size={18} /><span>{item.label}</span></NavLink>
          : <button key={item.id} type="button" className="nav-item nav-item--disabled" disabled title={item.disabledReason} aria-label={item.label}>
              <item.icon size={18} /><span>{item.label}</span></button>)}
      </section>)}</div><div className="nav-footer">
        {import.meta.env.MODE !== "regular" && import.meta.env.MODE !== "maintenance" && reference && <NavLink to="/reference/linux" title="Linux 语句速查" className={({ isActive }) => `nav-item${isActive ? " nav-item--active" : ""}`}
          onClick={() => { if (mobileOpen) closeNavigation(); }}><BookOpen size={18} /><span>Linux 语句速查</span></NavLink>}
        <button className="sidebar-toggle" type="button" aria-label={collapsed ? "展开侧栏" : "折叠侧栏"} title={collapsed ? "展开侧栏" : "折叠侧栏"}
          onClick={() => setCollapsed(value => !value)}>{collapsed ? <PanelLeftOpen size={18} /> : <PanelLeftClose size={18} />}<span>{collapsed ? "展开侧栏" : "折叠侧栏"}</span></button>
      </div></nav>
    </aside>
    <div className="workspace" ref={element => element?.toggleAttribute("inert", mobile && mobileOpen)}><header className="topbar"><div className="topbar__context">
      <button ref={menu} className="icon-button topbar__menu" type="button" aria-label="打开导航" title="打开导航" onClick={() => setMobileOpen(true)}><Menu size={18} /></button>
      <div><strong>{groupLabel}</strong></div>{current !== groupLabel && <><ChevronRight size={15} aria-hidden="true" /><span className="topbar__current">{current}</span></>}
    </div><div className="topbar__actions"><span className="center-username" title={username}>{username}</span>
      <button className="icon-button" type="button" aria-label="退出登录" title="退出登录" disabled={loggingOut} onClick={onLogout}>
        {loggingOut ? <LoaderCircle size={18} className="center-spin" /> : <LogOut size={18} />}</button>
    </div></header><main className="main-content center-content">
      {logoutError && <p className="center-error" role="alert">{logoutError}</p>}{children}
    </main></div>
  </div>;
}
