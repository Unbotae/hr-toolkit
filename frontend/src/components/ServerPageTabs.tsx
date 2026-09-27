import { Link, useLocation } from "react-router-dom";

const tabs = [
  { label: "资源使用", path: "/server/status" },
  { label: "主机环境", path: "/server/environment" },
  { label: "应用组件", path: "/server/components" },
];

export function ServerPageTabs() {
  const location = useLocation();
  return (
    <nav className="page-tabs" role="tablist" aria-label="服务器信息">
      {tabs.map((tab) => (
        <Link key={tab.path} to={tab.path} role="tab" aria-selected={location.pathname === tab.path}>{tab.label}</Link>
      ))}
    </nav>
  );
}
