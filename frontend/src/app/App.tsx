import { Navigate, Route, Routes, useLocation, useNavigate } from "react-router-dom";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { ReactNode } from "react";
import { LoaderCircle, LockKeyhole } from "lucide-react";
import { CenterLogsPage } from "../features/logs/CenterLogsPage";
import {browserScope, nodePage} from "../features/center/scope";
import CenterPackagesPage from "../features/packages/CenterPackagesPage";
import { AppShell } from "./AppShell";
import { buildNavigation, referenceItem, routeTitles } from "./navigation";
import { ServerStatusPage } from "../pages/ServerStatusPage";
import { HostEnvironmentPage } from "../pages/HostEnvironmentPage";
import { ApplicationComponentsPage } from "../pages/ApplicationComponentsPage";
import { LogsPage } from "../pages/LogsPage";
import { ExecutionRecordsPage } from "../pages/ExecutionRecordsPage";
import { LinuxReferencePage } from "../pages/LinuxReferencePage";
import { MiddlewareControlPage } from "../pages/MiddlewareControlPage";
import { FileTransferPage } from "../pages/FileTransferPage";
import { CommandTerminalPage } from "../pages/CommandTerminalPage";
import { DatabaseUpgradePage } from "../pages/DatabaseUpgradePage";
import { DatabaseTerminalPage } from "../pages/DatabaseTerminalPage";
import { SqlDebugPage } from "../pages/SqlDebugPage";
import { DatabaseRelationsPage } from "../pages/DatabaseRelationsPage";
import { PlaceholderPage } from "../pages/PlaceholderPage";
import { DatabaseBackupPage } from "../pages/DatabaseBackupPage";
import { SettingsPage } from "../pages/SettingsPage";
import { PackageUpgradePage } from "../pages/PackageUpgradePage";
import { SideDrawer } from "../components/SideDrawer";
import { UnlockDialog } from "../components/UnlockDialog";
import { UnlockRequiredDialog } from "../components/UnlockRequiredDialog";
import { PasswordResetDialog } from "../components/PasswordResetDialog";
import { ToastRegion } from "../components/ToastRegion";
import { api } from "../api/client";
import type { CapabilitySnapshot, NotificationView } from "../api/client";
import { browserWindowId, clearUnlockToken, storedUnlockToken, storeUnlockToken } from "./unlockSession";
import "./app-shell.css";

export function App({ csrfToken, nodeName, nodeHost, username, onLoggedOut = () => undefined }: { csrfToken: string; username?: string;nodeName?: string;nodeHost?: string; onLoggedOut?: () => void }) {
  const scope = browserScope();
  const location = useLocation();
  const navigate = useNavigate();
  const [collapsed, setCollapsed] = useState(() => window.localStorage.getItem("hr-shell-collapsed") === "true");
  const [mobileOpen, setMobileOpen] = useState(false);
  const [configurationAttention, setConfigurationAttention] = useState(false);
  useEffect(() => {
    if (!nodeName) return;
    let active = true;
    const read = async () => {
      try {
        const view = await api.configurationDrift();
        if (active) setConfigurationAttention(view.status === "CHANGED" || Boolean(view.backupStopPending));
      } catch {
        // A transient read failure leaves the last known attention state visible.
      }
    };
    void read();
    const timer = window.setInterval(read, 30000);
    window.addEventListener("hr-node-configuration-changed", read);
    return () => {
      active = false;
      window.clearInterval(timer);
      window.removeEventListener("hr-node-configuration-changed", read);
    };
  }, [nodeName]);
  const [alertsOpen, setAlertsOpen] = useState(false);
  const [unlockOpen, setUnlockOpen] = useState(false);
  const [unlockRequired, setUnlockRequired] = useState(false);
  const [unlockRequiredTarget, setUnlockRequiredTarget] = useState("");
  const [recoveryOpen, setRecoveryOpen] = useState(false);
  const [recoveryQuestion, setRecoveryQuestion] = useState<string | null>(null);
  const [recoveryLoadError, setRecoveryLoadError] = useState<string | null>(null);
  const initialUnlockToken = useRef(storedUnlockToken()).current;
  const [unlocked, setUnlocked] = useState(false);
  const [unlockStatus, setUnlockStatus] = useState<"checking" | "ready">(initialUnlockToken ? "checking" : "ready");
  const [capabilities, setCapabilities] = useState<CapabilitySnapshot | null>(null);
  const [capabilityStatus, setCapabilityStatus] = useState<"loading" | "ready" | "error">("loading");
  const [toast, setToast] = useState<string | null>(null);
  const [notifications, setNotifications] = useState<NotificationView | null>(null);
  const [notificationsLoading, setNotificationsLoading] = useState(true);
  const [notificationsError, setNotificationsError] = useState<string | null>(null);
  const [applicationName, setApplicationName] = useState("HR 应用");
  const unlockTriggerRef = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    let active = true;
    const token = initialUnlockToken;
    if (!token) { setUnlockStatus("ready"); return () => { active = false; }; }
    void api.unlockStatus(browserWindowId(), token)
      .then((result) => {
        if (!active) return;
        setUnlocked(result.unlocked);
        if (!result.unlocked) clearUnlockToken();
      })
      .catch(() => {
        if (!active) return;
        clearUnlockToken();
        setUnlocked(false);
      })
      .finally(() => { if (active) setUnlockStatus("ready"); });
    return () => { active = false; };
  }, [initialUnlockToken]);

  const loadNotifications = useCallback(() => {
    setNotificationsLoading(true);
    setNotificationsError(null);
    return api.notifications()
      .then((result) => setNotifications(result))
      .catch((reason) => setNotificationsError(reason instanceof Error ? reason.message : "提醒读取失败"))
      .finally(() => setNotificationsLoading(false));
  }, []);

  useEffect(() => {
    void loadNotifications();
    const timer = window.setInterval(() => void loadNotifications(), 30_000);
    return () => window.clearInterval(timer);
  }, [loadNotifications]);

  const loadCapabilities = useCallback(() => {
    setCapabilityStatus("loading");
    return api.capabilities()
      .then((result) => {
        setCapabilities(result);
        setCapabilityStatus("ready");
      })
      .catch(() => {
        setCapabilities(null);
        setCapabilityStatus("error");
      });
  }, []);

  useEffect(() => { void loadCapabilities(); }, [loadCapabilities]);

  useEffect(() => {
    let active = true;
    void api.initializationDraft()
      .then((draft) => {
        const name = draft.project?.applicationName?.trim();
        if (active && name) setApplicationName(name);
      })
      .catch(() => undefined);
    return () => { active = false; };
  }, []);

  useEffect(() => window.localStorage.setItem("hr-shell-collapsed", String(collapsed)), [collapsed]);
  useEffect(() => setMobileOpen(false), [location.pathname]);
  useEffect(() => {
    if (!toast) return;
    const timer = window.setTimeout(() => setToast(null), 3500);
    return () => window.clearTimeout(timer);
  }, [toast]);

  const groups = useMemo(
    () => buildNavigation({ unlocked, capabilities, capabilityStatus, centerManaged: Boolean(nodeName) }),
    [unlocked, capabilities, capabilityStatus,nodeName],
  );
  const closeUnlock = useCallback(() => {
    setUnlockOpen(false);
    window.setTimeout(() => unlockTriggerRef.current?.focus(), 0);
  }, []);
  const unlock = async (password: string) => {
    const grant = await api.unlockOperations(browserWindowId(), password, csrfToken);
    storeUnlockToken(grant.unlockToken);
    setUnlocked(true);
    setUnlockStatus("ready");
    setUnlockOpen(false);
    setToast("运维操作已在当前窗口解锁");
  };
  const lock = () => {
    const token = storedUnlockToken();
    clearUnlockToken();
    setUnlocked(false);
    setToast("运维操作已锁定");
    if (token) {
      void api.lockOperations(browserWindowId(), token, csrfToken).catch(() => undefined);
    }
  };
  const loadRecoveryQuestion = () => {
    setRecoveryQuestion(null);
    setRecoveryLoadError(null);
    void api.recoveryQuestion()
      .then((result) => setRecoveryQuestion(result.question))
      .catch((reason) => setRecoveryLoadError(reason instanceof Error ? reason.message : "安全问题读取失败"));
  };
  const openRecovery = () => {
    setUnlockOpen(false);
    setRecoveryOpen(true);
    loadRecoveryQuestion();
  };
  const resetSecondaryPassword = async (answer: string, newPassword: string, confirmation: string) => {
    await api.resetSecondaryPassword(answer, newPassword, confirmation, csrfToken);
    clearUnlockToken();
    setUnlocked(false);
    setRecoveryOpen(false);
    setToast("二级密码已重置，请使用新密码解锁");
  };
  const updateNotifications = async (operation: () => Promise<NotificationView>) => {
    setNotificationsLoading(true);
    setNotificationsError(null);
    try {
      setNotifications(await operation());
    } catch (reason) {
      setNotificationsError(reason instanceof Error ? reason.message : "提醒操作失败");
    } finally {
      setNotificationsLoading(false);
    }
  };
  const unreadEvents = notifications?.events.filter((event) => event.state.endsWith("_UNREAD")) ?? [];
  const notificationSeverity = unreadEvents.some((event) => event.severity === "WARNING")
    ? "WARNING" : unreadEvents.length > 0 ? "REMINDER" : null;
  const riskPage = (title: string, content: ReactNode) => unlocked
    ? content
    : <RiskGate title={title} checking={unlockStatus === "checking"} onUnlock={() => setUnlockOpen(true)} />;

  return (
    <>
      <AppShell
        settingsAttention={configurationAttention}
        username={username}
        centerHome={nodeName ? new URL("#/site/systems",browserScope().base).href : undefined}
        applicationName={nodeName || applicationName}
        groups={groups}
        referenceItem={referenceItem}
        collapsed={collapsed}
        mobileOpen={mobileOpen}
        unlocked={unlocked}
        onToggleCollapsed={() => setCollapsed((value) => !value)}
        onToggleMobile={() => setMobileOpen((value) => !value)}
        onCloseMobile={() => setMobileOpen(false)}
        onOpenAlerts={() => { setAlertsOpen(true); void loadNotifications(); }}
        notificationUnreadCount={notifications?.unreadCount ?? 0}
        notificationSeverity={notificationSeverity}
        onUnlock={() => setUnlockOpen(true)}
        unlockTriggerRef={unlockTriggerRef}
        onLock={lock}
        onOpenSettings={() => navigate(configurationAttention?"/settings?section=drift":"/settings")}
        onLogout={() => { void api.logout(csrfToken).then(() => { clearUnlockToken(); onLoggedOut(); })
          .catch((reason) => setToast(reason instanceof Error ? reason.message : "退出失败")); }}
        onUnavailable={(message, requiresUnlock, target) => { if (requiresUnlock) { setUnlockRequiredTarget(target ?? ""); setUnlockRequired(true); } else setToast(message); }}
      >
        <Routes>
          <Route path="/" element={<Navigate to="/server/status" replace />} />
          <Route path="/server/status" element={<ServerStatusPage csrfToken={csrfToken} />} />
          <Route path="/server/environment" element={<HostEnvironmentPage csrfToken={csrfToken} />} />
          <Route path="/server/components" element={<ApplicationComponentsPage csrfToken={csrfToken} />} />
          <Route path="/logs" element={scope.nodeId ? <CenterLogsPage key={scope.nodeId} basePath={scope.base.pathname} nodeId={scope.nodeId} csrfToken={csrfToken}
            nodeUnlockToken={unlocked ? storedUnlockToken() || "" : ""} onNodeUnlock={() => setUnlockOpen(true)}
            onOpenSettings={(id) => window.location.assign(nodePage(id, "settings"))} /> : <LogsPage csrfToken={csrfToken} unlocked={unlocked}
            unlockToken={storedUnlockToken() ?? ""} windowId={browserWindowId()}
            onRequireUnlock={() => setUnlockOpen(true)} />} />
          {nodeName && <Route path="/upgrades" element={<CenterPackagesPage page="upgrades" nodes={[]} csrfToken={csrfToken}/>}/>}
          <Route path="/records" element={<>{nodeName && <header className="page-heading"><h1>执行记录</h1></header>}<ExecutionRecordsPage /></>} />
          <Route path="/reference/linux" element={<LinuxReferencePage />} />
          <Route path="/operations/middleware" element={riskPage("中间件控制", <MiddlewareControlPage csrfToken={csrfToken}
            unlocked={unlocked} unlockToken={storedUnlockToken() ?? ""} windowId={browserWindowId()}
            onRequireUnlock={() => setUnlockOpen(true)} />)} />
          {!nodeName && <Route path="/files" element={riskPage("文件传输", <FileTransferPage csrfToken={csrfToken}
            unlocked={unlocked} unlockToken={storedUnlockToken() ?? ""} windowId={browserWindowId()}
            onRequireUnlock={() => setUnlockOpen(true)} />)} />}
          {!nodeName && <Route path="/terminal" element={riskPage("命令行终端", <CommandTerminalPage csrfToken={csrfToken}
            unlocked={unlocked} unlockToken={storedUnlockToken() ?? ""} windowId={browserWindowId()}
            onRequireUnlock={() => setUnlockOpen(true)} />)} />}
          <Route path="/database/upgrade" element={riskPage("数据库升级", <DatabaseUpgradePage csrfToken={csrfToken}
            unlocked={unlocked} unlockToken={storedUnlockToken() ?? ""} windowId={browserWindowId()}
            onRequireUnlock={() => setUnlockOpen(true)} />)} />
          {!nodeName && <Route path="/database/terminal" element={riskPage("数据库终端", <DatabaseTerminalPage csrfToken={csrfToken}
            unlocked={unlocked} unlockToken={storedUnlockToken() ?? ""} windowId={browserWindowId()}
            onRequireUnlock={() => setUnlockOpen(true)} />)} />}
          <Route path="/database/relations" element={riskPage("数据库关系", <DatabaseRelationsPage csrfToken={csrfToken} windowId={browserWindowId()} unlockToken={storedUnlockToken()??""} />)} />
          <Route path="/database/debug" element={riskPage("SQL 调试", <SqlDebugPage csrfToken={csrfToken} windowId={browserWindowId()} unlockToken={storedUnlockToken()??""} />)} />
          <Route path="/database/backup" element={riskPage("数据库备份", <DatabaseBackupPage csrfToken={csrfToken}
            unlocked={unlocked} unlockToken={storedUnlockToken() ?? ""} windowId={browserWindowId()}
            onRequireUnlock={() => setUnlockOpen(true)} />)} />
          <Route path="/packages" element={riskPage("程序包升级", <PackageUpgradePage nodeName={nodeName} nodeHost={nodeHost} csrfToken={csrfToken}
            unlocked={unlocked} unlockToken={storedUnlockToken() ?? ""} windowId={browserWindowId()}
            onRequireUnlock={() => setUnlockOpen(true)} />)} />
          <Route path="/settings" element={<SettingsPage key={location.search} csrfToken={csrfToken}
            unlocked={unlocked} unlockToken={storedUnlockToken() ?? ""} windowId={browserWindowId()}
            onRequireUnlock={() => setUnlockOpen(true)} onCapabilitiesChanged={() => void loadCapabilities()} />} />
          {[...groups.flatMap((group) => group.items), referenceItem]
            .filter((item) => !["/upgrades", "/server/status", "/server/environment", "/server/components", "/logs", "/records", "/reference/linux", "/operations/middleware", "/files", "/terminal", "/database/upgrade", "/database/terminal", "/database/backup", "/packages"].includes(item.path))
            .map((item) => <Route key={item.path} path={item.path} element={<PlaceholderPage title={routeTitles.get(item.path) ?? item.label} />} />)}
          <Route path="*" element={<Navigate to="/server/status" replace />} />
        </Routes>
      </AppShell>
      <SideDrawer open={alertsOpen} onClose={() => setAlertsOpen(false)} notifications={notifications}
        loading={notificationsLoading} error={notificationsError} onRetry={() => void loadNotifications()}
        onMarkAllRead={() => void updateNotifications(() => api.markAllNotificationsRead(csrfToken))}
        onMarkRead={(id) => void updateNotifications(() => api.markNotificationRead(id, csrfToken))}
        onHandle={(id) => void updateNotifications(() => api.handleNotification(id, csrfToken))} />
      <UnlockDialog open={unlockOpen} onClose={closeUnlock} onUnlock={unlock} onForgotPassword={nodeName?undefined:openRecovery} />
      <UnlockRequiredDialog open={unlockRequired} target={unlockRequiredTarget} onClose={() => setUnlockRequired(false)} onUnlock={() => { setUnlockRequired(false); setUnlockOpen(true); }} />
      <PasswordResetDialog
        open={recoveryOpen}
        question={recoveryQuestion}
        loadError={recoveryLoadError}
        onRetry={loadRecoveryQuestion}
        onClose={() => setRecoveryOpen(false)}
        onReset={resetSecondaryPassword}
      />
      <ToastRegion message={toast} onClose={() => setToast(null)} />
    </>
  );
}

function RiskGate({ title, checking, onUnlock }: { title: string; checking: boolean; onUnlock: () => void }) {
  return <div className="risk-gate" aria-live="polite">
    <span className="risk-gate__icon">{checking ? <LoaderCircle size={20} className="is-spinning" /> : <LockKeyhole size={20} />}</span>
    <h1>{checking ? `正在验证${title}访问权限` : `${title}已锁定`}</h1>
    {!checking && <button type="button" onClick={onUnlock}>输入二级密码</button>}
  </div>;
}
