import { DownloadButton } from "../components/DownloadButton";
import { Check, Download, Terminal, Circle, LoaderCircle, Play, RefreshCw, RotateCw, Server, Square, Trash2, Waypoints, X } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, type MiddlewareControlView } from "../api/client";
import "./middleware-control.css";

type Action = "start" | "stop" | "restart";

const actionText: Record<Action, string> = { start: "启动", stop: "停止", restart: "重启" };
const resultText: Record<string, string> = { RUNNING: "执行中", SUCCEEDED: "已完成", FAILED: "失败", INTERRUPTED: "已中断" };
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
  onRequireUnlock = () => undefined }: {
  csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
}) {
  const [data, setData] = useState<MiddlewareControlView | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [confirmAction, setConfirmAction] = useState<Action | "redis" | null>(null);
  const [redisFailure, setRedisFailure] = useState("");
  const sequence = useRef(0);
  const [submitting, setSubmitting] = useState(false);

  const load = useCallback(async (quiet = false) => {
    const request = ++sequence.current;
    if (!quiet) setLoading(true);
    setError(null);
    try {
      const result = await api.middlewareStatus(quiet);
      if (request === sequence.current) setData(result);
    }
    catch (reason) { if (request === sequence.current) setError(reason instanceof Error ? reason.message : "中间件状态读取失败"); }
    finally { if (!quiet) setLoading(false); }
  }, []);

  useEffect(() => { void load(); }, [load]);
  useEffect(() => {
    if (data?.operation?.status !== "RUNNING" && data?.catalina?.state !== "RUNNING") return;
    const timer = window.setInterval(() => void load(true), 1000);
    return () => window.clearInterval(timer);
  }, [data?.operation?.status, data?.catalina?.state, load]);

  const requestAction = (action: Action | "redis") => {
    if (!unlocked) { onRequireUnlock(); return; }
    setConfirmAction(action);
  };
  const confirm = async () => {
    if (!confirmAction) return;
    setSubmitting(true); setError(null);
    if (confirmAction === "redis") setRedisFailure("");
    try {
      const result = confirmAction === "redis"
        ? await api.flushRedis(csrfToken, windowId, unlockToken, true)
        : await api.operateTomcat(confirmAction, csrfToken, windowId, unlockToken);
      sequence.current++;
      setData(result); setConfirmAction(null);
    } catch (reason) {
      const detail = reason instanceof Error ? reason.message : "操作失败";
      if (confirmAction === "redis") { setRedisFailure(detail); setConfirmAction(null); }
      else setError(detail);
    }
    finally { setSubmitting(false); }
  };

  const busy = data?.operation?.status === "RUNNING" || data?.catalina?.state === "RUNNING";
  const tomcat = data?.tomcat;
  const redis = data?.redis;
  const excerpt = data?.catalina;
  const newerOperation = data?.operation && (!excerpt || Date.parse(data.operation.startedAt) > Date.parse(excerpt.startedAt));
  const displayed = newerOperation ? null : excerpt;
  const pendingOperation = newerOperation && data.operation?.status === "RUNNING";
  const stages = data?.operation?.stages ?? [];
  const activeRedisError = redisFailure || redis?.error || (redis?.lastMessage?.includes("失败") ? redis.lastMessage : "");
  const journalUnit = displayed?.logSource === "JOURNAL" ? displayed.unit : undefined;
  const download = () => {
    if (!displayed?.text) return;
    const url = URL.createObjectURL(new Blob([displayed.text], { type: "text/plain;charset=utf-8" }));
    const anchor = document.createElement("a");
    anchor.href = url; anchor.download = journalUnit ? journalUnit + ".journal.log" : "catalina.out"; anchor.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  };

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
          <div className="redis-identity"><h2 id="redis-title">Redis</h2><span className={`runtime-state runtime-state--${redis?.status.toLowerCase()}`}><i />{redis?.status === "RUNNING" ? "已连接" : statusText(redis?.status ?? "UNAVAILABLE")}</span></div>
          <div className="redis-fact"><span>连接</span><code>{redis?.host ? `${redis.host}:${redis.port}` : "-"}</code></div>
          <div className="redis-fact"><span>逻辑库</span><strong>DB {redis?.database ?? "-"}</strong></div>
          <div role="status" className={`redis-result${activeRedisError ? " redis-result--error" : ""}`}>{activeRedisError || redis?.lastMessage || ""}</div>
          <button type="button" className="redis-clear" disabled={!redis?.available || submitting} onClick={() => requestAction("redis")}><Trash2 size={15} />清理缓存</button>
        </section>
        <section className="middleware-tomcat" aria-labelledby="tomcat-title">
          <div className="middleware-section-head">
            <div className="middleware-title-icon"><Server size={18} /></div>
            <div><h2 id="tomcat-title">Tomcat</h2><span className={`runtime-state runtime-state--${tomcat?.status.toLowerCase()}`}><i />{statusText(tomcat?.status ?? "UNAVAILABLE")}</span></div>

          </div>
          <div className="tomcat-operation-grid">
            <div className="middleware-service">
              <div className="middleware-facts">
                <div><span>部署目录</span><code>{tomcat?.home ?? "-"}</code></div>
                <div><span>监听端口</span><strong>{tomcat?.port ?? "-"}</strong></div>
                <div><span>运行用户</span><strong>{tomcat?.user ?? "-"}</strong></div>
              </div>
              {tomcat?.error && <div className="component-unavailable">{tomcat.error}</div>}

              <div className="middleware-actions">
                <button type="button" aria-label="启动 Tomcat" disabled={!tomcat?.available || busy || tomcat.status === "RUNNING"} onClick={() => requestAction("start")}><Play size={15} />启动</button>
                <button type="button" aria-label="停止 Tomcat" disabled={!tomcat?.available || busy || tomcat.status === "STOPPED"} onClick={() => requestAction("stop")}><Square size={14} />停止</button>
                <button type="button" className="primary" aria-label="重启 Tomcat" disabled={!tomcat?.available || busy} onClick={() => requestAction("restart")}><RotateCw size={15} />重启</button>
              </div>
              <div className="startup-flow" aria-label="Tomcat 操作进度" aria-live="polite">
                <div className="operation-caption"><strong>操作进度</strong></div>
                {displayed && (displayed.source === "WAR" || !data.operation) ? <div className="operation-caption">
                  <strong>{displayed.source === "WAR" ? "WAR 升级 · " : ""}{actionText[displayed.action.toLowerCase() as Action]} Tomcat</strong>
                  <span>{resultText[displayed.state] ?? displayed.state}</span>
                </div> : data.operation ? <>
                  <div className="operation-caption">
                    <strong>{actionText[data.operation.action.toLowerCase() as Action]} Tomcat</strong>
                    <span>{data.operation.message}</span>
                  </div>
                  {stages.map(stage => <div className={"startup-step startup-step--" + stage.status.toLowerCase()} key={stage.key}>
                    <span><StageIcon status={stage.status} /></span>
                    <div><b>{stageText[stage.key] ?? stage.key}</b><small>{stage.message}</small></div>
                  </div>)}
                </> : <div className="operation-caption"><span>暂无操作记录</span></div>}
              </div>
            </div>
            <div className="catalina-panel">
              <header><Terminal size={16} /><strong title={journalUnit}>{journalUnit ? "systemd 服务日志 · " + journalUnit : "catalina.out"}</strong>
                {displayed?.truncated && <small>最近 128 KiB</small>}
                <DownloadButton type="button" disabled={!displayed?.text} onClick={download}><Download size={15} />下载日志</DownloadButton>
              </header>
              {displayed?.text ? <pre>{displayed.text}</pre>
                : <div className="catalina-empty">{displayed?.state === "RUNNING" || pendingOperation ? (journalUnit ? "操作结束后读取本次服务日志…" : "正在读取本次操作日志…") : displayed?.notice || "暂无执行日志"}</div>}
            </div>
          </div>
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
