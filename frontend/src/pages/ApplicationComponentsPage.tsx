import { Boxes, Cable, Database, FolderOpen, RefreshCw, Server, Waypoints } from "lucide-react";
import { useEffect, useRef, useState, type ReactNode } from "react";
import { api, type ApplicationComponents } from "../api/client";
import { ServerPageTabs } from "../components/ServerPageTabs";
import "./application-components.css";

const middlewareNames: Record<string, string> = {
  TOMCAT: "Tomcat",
  TONGWEB: "TongWeb",
  BES: "BES",
  OTHER: "其他",
};

const databaseNames: Record<string, string> = { DM: "达梦", MYSQL: "MySQL" };

const statusNames: Record<string, { text: string; tone: string }> = {
  AVAILABLE: { text: "可连接", tone: "success" },
  RUNNING: { text: "运行中", tone: "success" },
  STOPPED: { text: "未运行", tone: "muted" },
  REFERENCE_ONLY: { text: "已配置", tone: "neutral" },
  UNREACHABLE: { text: "连接失败", tone: "danger" },
  UNAVAILABLE: { text: "无法识别", tone: "danger" },
  UNCONFIGURED: { text: "待配置", tone: "warning" },
};

function value(value: string | number | null | undefined) {
  return value === null || value === undefined || value === "" ? "-" : String(value);
}

function endpoint(host: string | null, port: number) {
  return host && port ? `${host}:${port}` : "-";
}

function formatTime(raw: string | null) {
  return raw ? new Date(raw).toLocaleString("zh-CN", { hour12: false }) : "-";
}

function Status({ value: current }: { value: string }) {
  const status = statusNames[current] ?? { text: current || "未知", tone: "muted" };
  return <span className={`component-status component-status--${status.tone}`}><i />{status.text}</span>;
}

function Detail({ label, children, mono = false }: { label: string; children: ReactNode; mono?: boolean }) {
  return <div className="component-detail"><dt>{label}</dt><dd className={mono ? "is-mono" : undefined}>{children}</dd></div>;
}

function ComponentSection({ icon, title, status, error, children }: {
  icon: ReactNode; title: string; status: string; error?: string | null; children: ReactNode;
}) {
  return <section className="component-section">
    <header><span>{icon}</span><h2>{title}</h2><Status value={status} /></header>
    <dl>{children}</dl>
    {error && <div className="component-inline-error" role="alert">{error}</div>}
  </section>;
}

export function ApplicationComponentsPage({ csrfToken }: { csrfToken: string }) {
  const [data, setData] = useState<ApplicationComponents | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const active = useRef(true);

  useEffect(() => {
    active.current = true;
    void api.applicationComponents()
      .then((result) => { if (active.current) setData(result); })
      .catch((reason) => { if (active.current) setError(reason instanceof Error ? reason.message : "组件状态读取失败"); })
      .finally(() => { if (active.current) setLoading(false); });
    return () => { active.current = false; };
  }, []);

  const refresh = async () => {
    setData(null);
    setError(null);
    setLoading(true);
    try {
      const result = await api.refreshApplicationComponents(csrfToken);
      if (active.current) setData(result);
    } catch (reason) {
      if (active.current) setError(reason instanceof Error ? reason.message : "组件状态刷新失败");
    } finally {
      if (active.current) setLoading(false);
    }
  };

  return <div className="application-components-page">
    <header className="page-heading"><div><h1>应用组件</h1></div></header>
    <div className="resource-toolbar"><ServerPageTabs /></div>

    {loading && !data ? <div className="components-loading"><RefreshCw size={18} className="is-spinning" />正在检查组件状态</div>
      : error && !data ? <div className="components-load-error" role="alert"><span>{error}</span><button type="button" onClick={() => void refresh()}>重试</button></div>
        : data && <div className="components-content">
          <section className="application-binding">
            <div className="application-binding__identity"><span><Boxes size={19} /></span><div><b>{value(data.application.name)}</b><code>{value(data.application.configPath)}</code></div></div>
            <dl>
              <Detail label="前端目录" mono>{value(data.application.frontendDirectory)}</Detail>
              <Detail label="日志目录" mono>{value(data.application.logDirectory)}</Detail>
            </dl>
            <div className="application-binding__actions">
              <span>校验于 {formatTime(data.verifiedAt)}</span>
              <button type="button" aria-label="刷新组件状态" onClick={() => void refresh()}><RefreshCw size={15} />刷新</button>
            </div>
          </section>

          <div className="components-grid">
            <div className="components-panel">
              <ComponentSection icon={<Database size={17} />} title={databaseNames[data.database.type ?? ""] ?? value(data.database.type)} status={data.database.status} error={data.database.error}>
                <Detail label="连接地址" mono>{endpoint(data.database.host, data.database.port)}</Detail>
                <Detail label={data.database.type === "MYSQL" ? "当前数据库" : "当前模式"}>{value(data.database.schema)}</Detail>
                <Detail label={data.database.type === "MYSQL" ? "连接用户" : "库 / 服务"}>{value(data.database.type === "MYSQL" ? data.database.username : data.database.database)}</Detail>
                <Detail label="版本">{value(data.database.version)}</Detail>
              </ComponentSection>
              {data.redis ? <ComponentSection icon={<Waypoints size={17} />} title="Redis" status={data.redis.status} error={data.redis.error}>
                <Detail label="连接地址" mono>{endpoint(data.redis.host, data.redis.port)}</Detail>
                <Detail label="逻辑库">DB {data.redis.database}</Detail>
                <Detail label="版本">{value(data.redis.version)}</Detail>
              </ComponentSection> : <section className="component-section component-section--disabled"><header><span><Waypoints size={17} /></span><h2>Redis</h2><em>未启用</em></header></section>}
            </div>

            <div className="components-panel">
              <ComponentSection icon={<Server size={17} />} title={middlewareNames[data.middleware.type] ?? data.middleware.type} status={data.middleware.status} error={data.middleware.error}>
                <Detail label="部署目录" mono>{value(data.middleware.home)}</Detail>
                <Detail label="运行端口">{value(data.middleware.port)}</Detail>
              </ComponentSection>
              {data.interfacePackage && <ComponentSection icon={<Cable size={17} />} title="接口包" status={data.interfacePackage.status} error={data.interfacePackage.error}>
                <Detail label="程序包" mono>{value(data.interfacePackage.path)}</Detail>
                <Detail label="配置文件" mono>{value(data.interfacePackage.configPath)}</Detail>
                <Detail label="运行端口">{value(data.interfacePackage.port)}</Detail>
              </ComponentSection>}
              {data.nginxReferencePath && <section className="component-reference">
                <header><FolderOpen size={17} /><h2>Nginx 参考</h2><span>仅参考</span></header>
                <code>{data.nginxReferencePath}</code>
              </section>}
            </div>
          </div>
          <footer className="components-collected-at">状态采集于 {formatTime(data.collectedAt)}</footer>
        </div>}
  </div>;
}
