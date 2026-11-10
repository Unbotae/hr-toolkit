import { Link, useLocation } from "react-router-dom";
import type { AccountFeature } from "../../pages/admin/contracts";

export function NodeServerTabs({ features }: { features: readonly AccountFeature[] }) {
  const location = useLocation();
  const tabs = [{ feature: "metrics.read", label: "资源使用", path: "/server/status" },
    { feature: "host.read", label: "主机环境", path: "/server/environment" }].filter(tab => features.includes(tab.feature as AccountFeature));
  if (tabs.length < 2) return null;
  return <nav className="page-tabs" role="tablist" aria-label="服务器信息">{tabs.map(tab =>
    <Link key={tab.path} role="tab" to={tab.path} aria-selected={location.pathname === tab.path}>{tab.label}</Link>)}</nav>;
}
