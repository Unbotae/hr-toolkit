import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Navigate, Route, Routes } from "react-router-dom";
import { Server, Users } from "lucide-react";
import { createCenterApi } from "../../api/center";
import type { BootstrapState } from "../../api/client";
import { AccountsPage } from "../../pages/admin";
import { CenterShell, type CenterNavigationItem } from "./CenterShell";
import { FirstLoginPage } from "./FirstLoginPage";
import { CenterNodesPage, emptyNodeCreation, type NodeCreationState } from "./CenterNodesPage";
import { OperatorWorkspace } from "./OperatorWorkspace";
import { backupPath, operatorNavigation, sqlDebugPath } from "./operatorNavigation";
import { editionFeatures } from "./runtimeEdition";

const LinuxReferencePage = (import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? null : lazy(() =>
  import("../../pages/LinuxReferencePage").then(module => ({ default: module.LinuxReferencePage })));

const MaintenanceSqlPage = (import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test") ? lazy(() =>
  import("./MaintenanceSqlPage").then(module => ({ default: module.MaintenanceSqlPage }))) : null;

const MaintenanceRelationsPage = import.meta.env.MODE === "regular" ? null : lazy(() =>
  import("./MaintenanceRelationsPage").then(module => ({ default: module.MaintenanceRelationsPage })));

const MaintenanceBackupPage = (import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test") ? lazy(() =>
  import("./MaintenanceBackupPage").then(module => ({ default: module.MaintenanceBackupPage }))) : null;

const MaintenanceMiddlewarePage = (import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test") ? lazy(() =>
  import("./MaintenanceMiddlewarePage").then(module => ({ default: module.MaintenanceMiddlewarePage }))) : null;
const MaintenancePackagePage = (import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test") ? lazy(() =>
  import("./MaintenancePackagePage").then(module => ({ default: module.MaintenancePackagePage }))) : null;

const MaintenanceBatchPackagePage = (import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test") ? lazy(() =>
  import("./MaintenanceBatchPackagePage").then(module => ({ default: module.MaintenanceBatchPackagePage }))) : null;

const adminItems: CenterNavigationItem[] = [
  { id: "nodes", label: "服务器", icon: Server, path: "/admin/nodes" },
  { id: "accounts", label: "账号", icon: Users, path: "/admin/accounts" },
];

export function CenterApp({ bootstrap, onRefresh, onLoggedOut }: {
  bootstrap: BootstrapState; onRefresh: () => Promise<void>; onLoggedOut: () => Promise<void>;
}) {
  const api = useMemo(() => createCenterApi(bootstrap.csrfToken ?? ""), [bootstrap.csrfToken]);
  const [logoutError, setLogoutError] = useState<string | null>(null);
  const [loggingOut, setLoggingOut] = useState(false);
  const logoutPending = useRef(false);
  const [nodeSelections, setNodeSelections] = useState(() => new Map<string, string>());
  const [nodeCreation, setNodeCreation] = useState(emptyNodeCreation);
  useEffect(() => {
    const invitation = nodeCreation.invitation;
    if (!invitation?.code) return;
    const timeout = window.setTimeout(() => setNodeCreation(current => current.invitation === invitation ? { ...current, invitation: { ...invitation, code: "" } } : current), Math.max(0, Math.min(600_000, new Date(invitation.expiresAt).getTime() - Date.now())));
    return () => window.clearTimeout(timeout);
  }, [nodeCreation.invitation]);
  const availableFeatures = editionFeatures(bootstrap.runtimeEdition);
  const account = useMemo(() => bootstrap.account ? { ...bootstrap.account,
    features: bootstrap.account.features.filter(feature => availableFeatures.includes(feature)) } : undefined,
    [bootstrap.account, availableFeatures]);
  const creationOwner = useMemo(() => ({ active: true }), [bootstrap.csrfToken, account?.id]);
  useEffect(() => { creationOwner.active = true; return () => { creationOwner.active = false; }; }, [creationOwner]);
  const updateNodeCreation = useCallback((value: NodeCreationState) => { if (creationOwner.active) setNodeCreation(value); }, [creationOwner]);
  const valid = bootstrap.runtimeRole === "CENTER" && bootstrap.authenticated && bootstrap.initializationState === "READY"
    && !!bootstrap.csrfToken && !!account && account.state === "ACTIVE"
    && (bootstrap.role === "ADMINISTRATOR" || bootstrap.role === "OPERATOR") && bootstrap.role === account.role;
  const loginRequired = bootstrap.loginResetRequired === true || account?.loginResetRequired === true;
  const secondaryRequired = bootstrap.secondaryResetRequired === true || account?.secondaryResetRequired === true;
  const onboarding = loginRequired || secondaryRequired;
  const administrator = bootstrap.role === "ADMINISTRATOR";
  const maintenance = import.meta.env.MODE !== "regular" && bootstrap.runtimeEdition === "MAINTENANCE";
  const debug = maintenance && !!MaintenanceSqlPage && !!account?.features.includes("db.debug");
  const relations = maintenance && !!MaintenanceRelationsPage && account?.features.includes("db.relations");
  const canScheduleBackup = !!MaintenanceBackupPage && !!account?.features.includes("db.backup.schedule");
  const canReadBackupHistory = !!MaintenanceBackupPage && !!account?.features.includes("db.backup.mode");
  const canDownloadBackup = canReadBackupHistory && !!account?.features.includes("db.backup.download");
  const canDeleteBackup = canReadBackupHistory && !!account?.features.includes("db.backup.delete");
  const canExportBackup = canReadBackupHistory && !!account?.features.includes("db.backup.export");
  const middleware = maintenance && !!MaintenanceMiddlewarePage && !!account?.features.includes("tomcat.control");
  const packageKinds = (["frontend", "war", "interface"] as const)
    .filter(kind => account?.features.includes(`package.${kind}`));
  const packages = maintenance && !!MaintenancePackagePage && packageKinds.length > 0;
  const databaseUpgrade = maintenance && !!MaintenancePackagePage && !!account?.features.includes("db.update");
  const backup = maintenance && (canScheduleBackup || canReadBackupHistory);
  const groups = !valid || onboarding ? [] : administrator ? [{ id: "admin", label: "管理后台", items: adminItems }]
    : operatorNavigation(account.features, relations, backup, middleware, packages, debug, databaseUpgrade, packages && !!MaintenanceBatchPackagePage);
  const previousNode = account ? nodeSelections.get(account.id) : undefined;
  const selectedNode = previousNode ?? "";
  const defaultPath = account?.features.includes("metrics.read") ? "/server/status" : account?.features.includes("host.read") ? "/server/environment"
    : account?.features.includes("logs.read") ? "/logs" : relations ? "/database/relations" : backup && backupPath ? backupPath
      : middleware ? "/operations/middleware" : packages ? "/packages" : databaseUpgrade ? "/database/upgrade"
        : debug && sqlDebugPath ? sqlDebugPath : "/workspace";
  function selectNode(nodeId: string) {
    if (!account) return;
    setNodeSelections(previous => new Map(previous).set(account.id, nodeId));
  }
  async function logout() {
    if (logoutPending.current) return;
    logoutPending.current = true; setLoggingOut(true); setLogoutError(null);
    try { await api.logout(); creationOwner.active = false; setNodeCreation(emptyNodeCreation()); setNodeSelections(new Map()); await onLoggedOut(); }
    catch { setLogoutError("退出失败，请重试"); }
    finally { logoutPending.current = false; setLoggingOut(false); }
  }
  return <CenterShell username={bootstrap.username ?? account?.username ?? ""} groupLabel={onboarding ? "账号安全" : administrator ? "管理后台" : "运维工作区"}
    groups={groups} reference={!!LinuxReferencePage && valid && !onboarding && !administrator && bootstrap.runtimeEdition === "MAINTENANCE"} onLogout={() => void logout()}
    loggingOut={loggingOut} logoutError={logoutError}>
    {!valid ? <div className="center-error" role="alert">账号授权信息不完整，请刷新登录状态。
      <button className="center-button" type="button" onClick={() => void onRefresh()}>重新读取</button></div>
      : onboarding ? <FirstLoginPage key={`${account.id}:${loginRequired ? "login" : "secondary"}`} step={loginRequired ? "login" : "secondary"} api={api} onRefresh={onRefresh} />
      : administrator ? <Routes>
        <Route path="/admin/accounts" element={<AccountsPage api={api.accounts} availableFeatures={availableFeatures} />} />
        <Route path="/admin/nodes" element={<CenterNodesPage maintenance={maintenance} api={api.nodes} creation={nodeCreation} onCreationChange={updateNodeCreation} />} />
        <Route path="*" element={<Navigate to="/admin/accounts" replace />} />
      </Routes> : <Routes>
        <Route path="/workspace" element={defaultPath !== "/workspace" ? <Navigate to={defaultPath} replace /> : <OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode} hasFeatures={!!account.features.length} />} />
        {account.features.includes("host.read") && <Route path="/server/environment" element={<OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode} hasFeatures features={account.features} environment />} />}
        {account.features.includes("metrics.read") && <Route path="/server/status" element={<OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode} hasFeatures features={account.features} view="metrics" />} />}
        {account.features.includes("logs.read") && <Route path="/logs" element={<OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode} hasFeatures features={account.features} view="logs" />} />}
        {debug && sqlDebugPath && MaintenanceSqlPage && <Route path={sqlDebugPath} element={
          <OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode}
            hasFeatures features={account.features} maintenanceView={{ title: "SQL 调试", render: nodeId => <Suspense fallback={<p role="status">正在加载 SQL 调试</p>}>
              <MaintenanceSqlPage key={JSON.stringify([nodeId, bootstrap.csrfToken])} nodeId={nodeId} csrfToken={bootstrap.csrfToken ?? ""} />
            </Suspense> }} />
        } />}
        {relations && MaintenanceRelationsPage && <Route path="/database/relations" element={
          <OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode}
            hasFeatures features={account.features} maintenanceView={{ title: "数据库关系", render: nodeId => <Suspense fallback={<p role="status">正在加载数据库关系</p>}>
              <MaintenanceRelationsPage key={nodeId} nodeId={nodeId} csrfToken={bootstrap.csrfToken ?? ""} />
            </Suspense> }} />
        } />}
        {backup && backupPath && MaintenanceBackupPage && <Route path={backupPath} element={
          <OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode}
            hasFeatures features={account.features} maintenanceView={{ title: "数据库备份", render: nodeId => <Suspense fallback={<p role="status">正在加载数据库备份</p>}>
              <MaintenanceBackupPage nodeId={nodeId} csrfToken={bootstrap.csrfToken ?? ""}
                canSchedule={canScheduleBackup} canReadHistory={canReadBackupHistory} canDelete={canDeleteBackup}
                canDownload={canDownloadBackup} canExport={canExportBackup} />
            </Suspense> }} />
        } />}
        {middleware && MaintenanceMiddlewarePage && <Route path="/operations/middleware" element={
          <OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode}
            hasFeatures features={account.features} maintenanceView={{ title: "中间件控制", render: nodeId => <Suspense fallback={<p role="status">正在加载中间件控制</p>}>
              <MaintenanceMiddlewarePage nodeId={nodeId} csrfToken={bootstrap.csrfToken ?? ""} />
            </Suspense> }} />
        } />}
        {databaseUpgrade && MaintenancePackagePage && <Route path="/database/upgrade" element={
          <OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode}
            hasFeatures features={account.features} maintenanceView={{ title: "数据库升级", render: nodeId => <Suspense fallback={<p role="status">正在加载数据库升级</p>}>
              <MaintenancePackagePage key={JSON.stringify(["database", nodeId, bootstrap.csrfToken])}
                nodeId={nodeId} csrfToken={bootstrap.csrfToken ?? ""} databaseUpgrade />
            </Suspense> }} />
        } />}
        {packages && MaintenancePackagePage && <Route path="/packages" element={
          <OperatorWorkspace key={account.id} api={api} selectedNode={selectedNode} onSelectNode={selectNode}
            hasFeatures features={account.features} maintenanceView={{ title: "程序包升级", render: nodeId => <Suspense fallback={<p role="status">正在加载程序包</p>}>
              <MaintenancePackagePage key={JSON.stringify([nodeId, bootstrap.csrfToken])}
                nodeId={nodeId} csrfToken={bootstrap.csrfToken ?? ""} packageKinds={packageKinds}
                canClearRedis={account.features.includes("redis.flushdb")} />
            </Suspense> }} />
        } />}
        {packages && MaintenanceBatchPackagePage && <Route path="/operations/batch-packages" element={
          <Suspense fallback={<p role="status">正在加载服务器批量操作</p>}>
            <MaintenanceBatchPackagePage key={JSON.stringify([account.id, bootstrap.csrfToken])}
              api={api} csrfToken={bootstrap.csrfToken ?? ""} kinds={packageKinds} />
          </Suspense>
        } />}
        {LinuxReferencePage && bootstrap.runtimeEdition === "MAINTENANCE" && <Route path="/reference/linux" element={<Suspense fallback={null}><LinuxReferencePage /></Suspense>} />}
        <Route path="*" element={<Navigate to={defaultPath} replace />} />
      </Routes>}
  </CenterShell>;
}
