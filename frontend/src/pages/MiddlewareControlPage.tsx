import { Check, Circle, LoaderCircle, Play, RefreshCw, RotateCw, Server, Square, Trash2, Waypoints, X } from "lucide-react";
import { useCallback, useEffect, useState } from "react";
import { api, type MiddlewareControlView } from "../api/client";
import "./middleware-control.css";

type Action = "start" | "stop" | "restart";

const actionText: Record<Action, string> = { start: "启动", stop: "停止", restart: "重启" };
const stageText: Record<string, string> = { TOMCAT: "Tomcat 进程与端口", APPLICATION: "HR 应用", FRONTEND: "前端资源" };

function statusText(status: string) {
  return ({ RUNNING: "运行中", STOPPED: "已停止", UNAVAILABLE: "不可用", UNREACHABLE: "连接失败" } as Record<string, string>)[status] ?? status;
}

function StageIcon({ status }: { status: string }) {
  if (status === "SUCCEEDED") return <Check size={14} />;
  if (status === "FAILED") return <X size={14} />;
  if (status === "RUNNING") return <LoaderCircle size={14} className="is-spinning" />;
  return <Circle size={12} />;
}

export function MiddlewareControlPage({ csrfToken, unlocked = false, unlockToken = "", windowId = "",
  onRequireUnlock = () => undefined, statusOnly = false }: {
  csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void; statusOnly?: boolean;
}) {
  const [data, setData] = useState<MiddlewareControlView | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [confirmAction, setConfirmAction] = useState<Action | "redis" | null>(null);
  const [submitting, setSubmitting] = useState(false);

  const load = useCallback(async (quiet = false) => {
    if (!quiet) setLoading(true);
    setError(null);
    try { setData(await (statusOnly ? api.middlewareStatus(windowId, unlockToken) : api.middlewareStatus())); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "中间件状态读取失败"); }
    finally { if (!quiet) setLoading(false); }
  }, [statusOnly, windowId, unlockToken]);

  useEffect(() => { void load(); }, [load]);
  useEffect(() => {
    if (data?.operation?.status !== "RUNNING") return;
    const timer = window.setInterval(() => void load(true), 1000);
    return () => window.clearInterval(timer);
  }, [data?.operation?.status, load]);

  const requestAction = (action: Action | "redis") => {
    if (!unlocked) { onRequireUnlock(); return; }
    setConfirmAction(action);
  };
  const confirm = async () => {
    if (!confirmAction) return;
    setSubmitting(true); setError(null);
    try {
      const result = confirmAction === "redis"
        ? await api.flushRedis(csrfToken, windowId, unlockToken, true)
        : await api.operateTomcat(confirmAction, csrfToken, windowId, unlockToken);
      setData(result); setConfirmAction(null);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "操作失败"); }
    finally { setSubmitting(false); }
  };

  const busy = data?.operation?.status === "RUNNING";
  const tomcat = data?.tomcat;
  const redis = data?.redis;
  const stages = data?.operation?.stages ?? [];

  return <div className="middleware-page">
    <header className="page-heading middleware-heading">
      <div><h1>中间件控制</h1></div>
      <button type="button" className="icon-command" aria-label="刷新中间件状态" onClick={() => void load()} disabled={loading}>
        <RefreshCw size={16} className={loading ? "is-spinning" : undefined} />
      </button>
    </header>

    {error && <div className="middleware-error" role="alert">{error}</div>}
    {loading && !data ? <div className="middleware-loading"><LoaderCircle size={18} className="is-spinning" />正在读取状态</div>
      : data && <div className="middleware-workspace">
        <section className="middleware-redis" aria-labelledby="redis-title">
          <div className="middleware-title-icon"><Waypoints size={18} /></div>
          <div className="redis-identity"><h2 id="redis-title">Redis</h2><span className={`runtime-state runtime-state--${redis?.status.toLowerCase()}`}><i />{statusText(redis?.status ?? "UNAVAILABLE")}</span></div>
          <div className="redis-fact"><span>连接</span><code>{redis?.host ? `${redis.host}:${redis.port}` : "-"}</code></div>
          <div className="redis-fact"><span>逻辑库</span><strong>DB {redis?.database ?? "-"}</strong></div>
          <div className={`redis-result${redis?.error ? " redis-result--error" : ""}`}>{redis?.error ?? redis?.lastMessage ?? ""}</div>
          {!statusOnly && <button type="button" className="redis-clear" disabled={!redis?.available || submitting} onClick={() => requestAction("redis")}><Trash2 size={15} />清理缓存</button>}
        </section>
        <section className="middleware-tomcat" aria-labelledby="tomcat-title">
          <div className="middleware-section-head">
            <div className="middleware-title-icon"><Server size={18} /></div>
            <div><h2 id="tomcat-title">Tomcat</h2><span className={`runtime-state runtime-state--${tomcat?.status.toLowerCase()}`}><i />{statusText(tomcat?.status ?? "UNAVAILABLE")}</span></div>
            {!statusOnly && <div className="middleware-actions">
              <button type="button" aria-label="启动 Tomcat" disabled={!tomcat?.available || busy || tomcat.status === "RUNNING"} onClick={() => requestAction("start")}><Play size={15} />启动</button>
              <button type="button" aria-label="停止 Tomcat" disabled={!tomcat?.available || busy || tomcat.status === "STOPPED"} onClick={() => requestAction("stop")}><Square size={14} />停止</button>
              <button type="button" className="primary" aria-label="重启 Tomcat" disabled={!tomcat?.available || busy} onClick={() => requestAction("restart")}><RotateCw size={15} />重启</button>
            </div>}
          </div>
          <div className="middleware-facts">
            <div><span>部署目录</span><code>{tomcat?.home ?? "-"}</code></div>
            <div><span>监听端口</span><strong>{tomcat?.port ?? "-"}</strong></div>
            <div><span>运行用户</span><strong>{tomcat?.user ?? "-"}</strong></div>
          </div>
          {tomcat?.error && <div className="component-unavailable">{tomcat.error}</div>}

          {!statusOnly && <div className="tomcat-operation-grid">
            <div className="startup-flow" aria-label="Tomcat 操作进度">
              <div className="operation-caption"><strong>{data.operation ? `${actionText[data.operation.action.toLowerCase() as Action]}进度` : "启动检查"}</strong><span>{data.operation?.message ?? "等待操作"}</span></div>
              {["TOMCAT", "APPLICATION", "FRONTEND"].map((key) => {
                const stage = stages.find((item) => item.key === key);
                const state = stage?.status ?? "WAITING";
                return <div className={`startup-step startup-step--${state.toLowerCase()}`} key={key}>
                  <span><StageIcon status={state} /></span><div><b>{stageText[key]}</b><small>{stage?.message ?? "未开始"}</small></div>
                </div>;
              })}
            </div>
            <div className="catalina-panel">
              <header><strong>catalina.out</strong><span>{data.operation ? "本次操作" : "暂无操作日志"}</span></header>
              <pre>{data.operation?.log || "启动或重启 Tomcat 后在此显示日志。"}</pre>
            </div>
          </div>}
        </section>

      </div>}

    {confirmAction && <div className="operation-dialog-backdrop" role="presentation">
      <div className="operation-dialog" role="dialog" aria-modal="true" aria-label={confirmAction === "redis" ? "确认清理 Redis 缓存" : `确认${actionText[confirmAction]} Tomcat`}>
        <h2>{confirmAction === "redis" ? "清理 Redis 缓存" : `${actionText[confirmAction]} Tomcat`}</h2>
        <p>{confirmAction === "redis" ? `将清理当前应用连接的 DB ${redis?.database ?? 0}。` : `${actionText[confirmAction]}过程中应用服务将暂时不可用。`}</p>
        <div><button type="button" onClick={() => setConfirmAction(null)} disabled={submitting}>取消</button><button type="button" className="primary" onClick={() => void confirm()} disabled={submitting}>{submitting ? "正在执行" : confirmAction === "redis" ? "确认清理" : `确认${actionText[confirmAction]}`}</button></div>
      </div>
    </div>}
  </div>;
}
