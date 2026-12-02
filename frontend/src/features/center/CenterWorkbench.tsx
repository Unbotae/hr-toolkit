import { useCallback, useEffect, useRef, useState } from "react";
import {
  BookOpen,
  ClipboardList,
  History,
  LayoutGrid,
  Layers3,
  LogOut,
  Menu,
  ScrollText,
  Settings,
  X,
} from "lucide-react";
import type { BootstrapState } from "../../api/client";
import { api } from "../../api/client";
import { LinuxReferencePage } from "../../pages/LinuxReferencePage";
import { CenterLogsPage } from "../logs/CenterLogsPage";
import { centerApi, type CenterNode } from "./centerClient";
import { browserScope, nodePage } from "./scope";
import { Credentials } from "./Credentials";
import { Systems } from "./Systems";
import { CenterRecords } from "./CenterRecords";
import CenterPackagesPage from "../packages/CenterPackagesPage";
import "./center.css";
const groups = [
  {
    title: "现场",
    items: [
      ["systems", "HR 系统", LayoutGrid],
      ["logs", "日志中心", ScrollText],
    ],
  },
  {
    title: "发布管理",
    items: [
      ["batch", "批量升级", Layers3],
      ["upgrades", "升级记录", History],
    ],
  },
  { title: "审计", items: [["records", "执行记录", ClipboardList]] },
  {
    title: "工具",
    items: [
      ["linux", "Linux 速查", BookOpen],
      ["settings", "总控设置", Settings],
    ],
  },
] as const;
const pageFromHash = () => location.hash.replace(/^#\/site\//, "") || "systems";
export function CenterWorkbench({
  bootstrap,
  onLoggedOut,
}: {
  bootstrap: BootstrapState;
  onLoggedOut: () => void;
}) {
  const csrf = bootstrap.csrfToken ?? "",
    base = browserScope().base.pathname;
  const [page, setPage] = useState(pageFromHash),
    [mobile, setMobile] = useState(false),
    [nodes, setNodes] = useState<CenterNode[]>([]),
    [busy, setBusy] = useState(true);
  const [error, setError] = useState(""),
    [recoverErrors, setRecoverErrors] = useState<Record<string, string>>({});
  const version = useRef(0);
  const refresh = useCallback(async () => {
    const seq = ++version.current;
    setBusy(true);
    setError("");
    setRecoverErrors({});
    try {
      const list = await centerApi.nodes();
      if (seq !== version.current) return;
      setNodes(list);
      await Promise.all(
        list.map(async (n) => {
          try {
            const status = await centerApi.recover(n.id, csrf);
            if (seq === version.current)
              setNodes((prev) =>
                prev.map((item) => (item.id === n.id ? status : item)),
              );
          } catch (e) {
            if (seq === version.current)
              setRecoverErrors((prev) => ({
                ...prev,
                [n.id]: e instanceof Error ? e.message : "节点连接失败",
              }));
          }
        }),
      );
    } catch (e) {
      if (seq === version.current)
        setError(e instanceof Error ? e.message : "系统清单读取失败");
    } finally {
      if (seq === version.current) setBusy(false);
    }
  }, [csrf]);
  useEffect(() => {
    void refresh();
    return () => {
      ++version.current;
    };
  }, [refresh]);
  useEffect(() => {
    const change = () => {
      setPage(pageFromHash());
      setMobile(false);
    };
    window.addEventListener("hashchange", change);
    return () => window.removeEventListener("hashchange", change);
  }, []);
  async function logout() {
    try {
      await api.logout(csrf);
      onLoggedOut();
    } catch (e) {
      setError(e instanceof Error ? e.message : "退出失败");
    }
  }
  return (
    <div className={"center-workspace" + (mobile ? " nav-open" : "")}>
      <aside>
        <header>
          <img
            src={
              new URL("../../assets/login/company-favicon.svg", import.meta.url)
                .href
            }
            alt=""
          />
          <strong>实施控制台</strong>
          <button aria-label="关闭导航" onClick={() => setMobile(false)}>
            <X size={18} />
          </button>
        </header>
        <nav aria-label="现场导航">
          {groups.map((g) => (
            <section key={g.title}>
              <h2>{g.title}</h2>
              {g.items.map(([id, label, Icon]) => (
                <a
                  key={id}
                  aria-current={page === id ? "page" : undefined}
                  href={"#/site/" + id}
                >
                  <Icon size={17} />
                  {label}
                </a>
              ))}
            </section>
          ))}
        </nav>
      </aside>
      <div className="center-main">
        <header className="center-top">
          <button aria-label="打开导航" onClick={() => setMobile(true)}>
            <Menu size={20} />
          </button>
          <strong>现场工作台</strong>
          <div>
            <span>{bootstrap.username}</span>
            <button onClick={() => void logout()}>
              <LogOut size={15} />
              退出登录
            </button>
          </div>
        </header>
        <main className="center-content">
          {error && (
            <div role="alert">
              {error} <button onClick={() => void refresh()}>重试</button>
            </div>
          )}
          {page === "logs" ? (
            <CenterLogsPage
              basePath={base}
              csrfToken={csrf}
              onOpenSettings={(id) => location.assign(nodePage(id, "settings"))}
            />
          ) : page === "settings" ? (
            <Credentials
              csrf={csrf}
              username={bootstrap.username}
              onSaved={onLoggedOut}
            />
          ) : page === "records" ? (
            <CenterRecords nodes={nodes} />
          ) : page === "linux" ? (
            <LinuxReferencePage />
          ) : page === "batch" || page === "upgrades" ? (
            <CenterPackagesPage page={page} nodes={nodes} csrfToken={csrf} />
          ) : (
            <Systems
              nodes={nodes}
              csrf={csrf}
              busy={busy}
              refresh={() => void refresh()}
              recoverErrors={recoverErrors}
              onIssued={(n) =>
                setNodes((prev) => [
                  ...prev.filter((item) => item.id !== n.id),
                  n,
                ])
              }
            />
          )}
        </main>
      </div>
    </div>
  );
}
