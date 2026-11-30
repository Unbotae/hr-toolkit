import { useEffect, useRef } from "react";
import { AlertCircle, Check, CheckCheck, ChevronRight, FileText, Minus, Server, X } from "lucide-react";
import type { InitializationModule, InitializationModuleStatus } from "../api/client";
import { initializationGroups, initializationLabels } from "./initializationContent";

export function initializationStatus(status: InitializationModuleStatus) {
  return { UNVERIFIED: "未验证", PASSED: "已通过", FAILED: "验证失败", SKIPPED: "已跳过" }[status];
}

export function InitializationStatusIcon({ status }: { status: InitializationModuleStatus }) {
  return status === "PASSED" ? <Check size={15} /> : status === "FAILED" ? <AlertCircle size={15} />
    : status === "SKIPPED" ? <Minus size={15} /> : <i className="init-pending-dot" />;
}

export function InitializationNavigation({ modules, currentIndex, isBinding, bindingVerified, available, allResolved, busy, onOpen, onBinding, onSummary, onClose, home }: {
  modules: InitializationModule[]; currentIndex: number; isBinding: boolean; bindingVerified: boolean;
  available: Set<number>; allResolved: boolean; busy: boolean; onOpen: (index: number) => void;
  onBinding: () => void; onSummary: () => void; onClose: () => void;
  home?: string;
}) {
  const list = useRef<HTMLElement>(null);
  const passed = modules.filter(module => module.status === "PASSED").length;
  useEffect(() => { list.current?.querySelector('[aria-current="step"]')?.scrollIntoView?.({ block: "nearest" }); }, [currentIndex, isBinding]);
  return <aside className="init-sidebar">
    <div className="init-brand"><img src={new URL("../assets/login/company-logo.png", import.meta.url).href} alt="新人力" /><div><strong>实施工具箱</strong><span>首次配置</span></div><button type="button" className="init-icon init-menu-close" aria-label="收起模块导航" onClick={onClose}><X size={18} /></button></div>
    <nav className="init-navigation" aria-label="初始化模块" ref={list}>
      <button type="button" className={`init-binding-link ${isBinding ? "is-current" : ""}`} aria-label="查看应用绑定" disabled={busy || isBinding} onClick={onBinding}>
        <FileText size={17} /><span>绑定应用</span>{bindingVerified && <Check size={15} className="init-state-passed" />}
      </button>
      {initializationGroups.map(group => <section className="init-nav-group" key={group.title}><h2>{group.title}</h2>{group.keys.map(key => {
        const index = modules.findIndex(module => module.key === key), module = modules[index];
        if (!module) return null;
        return <button type="button" key={key} className={`init-nav-item ${!isBinding && currentIndex === index ? "is-current" : ""}`}
          aria-label={`${index + 1} ${initializationLabels[key]} ${initializationStatus(module.status)}`}
          aria-current={!isBinding && currentIndex === index ? "step" : undefined}
          disabled={!bindingVerified || !available.has(index)} title={`${initializationLabels[key]} · ${initializationStatus(module.status)}`}
          onClick={() => onOpen(index)}>
          <span className="init-step-number">{String(index + 1).padStart(2, "0")}</span><span className="init-nav-label">{initializationLabels[key]}</span>
          <span className={`init-state init-state-${module.status.toLowerCase()}`}><InitializationStatusIcon status={module.status} /></span>
        </button>;
      })}</section>)}
    </nav>
    <div className="init-nav-bottom"><button type="button" className={`init-summary-link ${currentIndex >= modules.length && !isBinding ? "is-current" : ""}`} disabled={!bindingVerified || !allResolved || busy} onClick={onSummary}><CheckCheck size={18} /><span>验证摘要</span><ChevronRight size={15} /></button>
      {home && <a className="init-summary-link" href={home}><Server size={18} /><span>返回服务器清单</span></a>}
      <div className="init-progress"><span>{passed} / {modules.length} 已验证</span><progress aria-label="模块验证进度" max={modules.length} value={passed} /></div>
    </div>
  </aside>;
}
