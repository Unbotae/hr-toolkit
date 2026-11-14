import { useEffect, useRef, useState, type FormEvent } from "react";
import { request, type SqlDebugRow } from "../../api/client";
import { maintenanceWindowApi, maintenanceWindowSession, type RelationsTarget } from "../../api/maintenanceRelations";
import "./maintenance-sql.css";

function highlight(text: string, needle: string) {
  const at = needle ? text.toLowerCase().indexOf(needle.toLowerCase()) : -1;
  return at < 0 ? text : <>{text.slice(0, at)}<mark>{text.slice(at, at + needle.length)}</mark>{text.slice(at + needle.length)}</>;
}

type ObservationTarget = RelationsTarget & { ready: boolean };

type Page = {
  sessionId: string; snapshotId: string; running: boolean; total: number; matched: number;
  rows: SqlDebugRow[]; nextOffset: number | null; oversizeRow?: number; message?: string;
};

export function MaintenanceSqlPage({ nodeId, csrfToken }: { nodeId: string; csrfToken: string }) {
  const access = maintenanceWindowSession(csrfToken);
  const base = `api/maintenance/nodes/${encodeURIComponent(nodeId)}/sql-observation`;
  const [targets, setTargets] = useState<ObservationTarget[] | null>(null);
  const [targetRefresh, setTargetRefresh] = useState(0);
  const [loadingTargets, setLoadingTargets] = useState(true);
  const [targetId, setTargetId] = useState("");
  const [page, setPage] = useState<Page | null>(null);
  const [stopped, setStopped] = useState(false);
  const [query, setQuery] = useState("");
  const [appliedQuery, setAppliedQuery] = useState("");
  const [expanded, setExpanded] = useState("");
  const [error, setError] = useState("");
  const [challenge, setChallenge] = useState(false);
  const [busy, setBusy] = useState(false);
  const pending = useRef<AbortController | null>(null);
  const target = targets?.find(item => item.targetId === targetId) ?? targets?.[0];

  useEffect(() => {
    const controller = new AbortController();
    setLoadingTargets(true);
    request<{ targets: ObservationTarget[] }>(`${base}-targets`, { signal: controller.signal })
      .then(result => {
        if (!controller.signal.aborted) { setTargets(result.targets); setError(""); }
      })
      .catch(reason => {
        if (!controller.signal.aborted) { setTargets([]); setError(String(reason.message ?? reason)); }
      })
      .finally(() => { if (!controller.signal.aborted) setLoadingTargets(false); });
    return () => controller.abort();
  }, [base, targetRefresh]);
  useEffect(() => () => pending.current?.abort(), [base]);

  async function run(action: "START" | "SNAPSHOT" | "CONTINUE" | "STOP", password?: string) {
    if (!target || pending.current || (action === "START" && (target.ready !== true || loadingTargets))) return;
    if (!access.proof && password === undefined) { setChallenge(true); return; }
    const controller = new AbortController();
    pending.current = controller;
    setBusy(true);
    setError("");
    try {
      if (password !== undefined) {
        access.proof = await maintenanceWindowApi.unlock(access.windowId, password, csrfToken, controller.signal);
        if (controller.signal.aborted) return;
        setChallenge(false);
      }
      const args = action === "CONTINUE" ? { snapshotId: page?.snapshotId, offset: page?.nextOffset }
        : action === "SNAPSHOT" ? { query: query.trim() } : {};
      const result = await request<Page>(base, { method: "POST", signal: controller.signal,
        headers: { "X-CSRF-Token": csrfToken, "X-Unlock-Token": access.proof ?? "" },
        body: JSON.stringify({ targetId: target.targetId, settingsRevision: target.settingsRevision, windowId: access.windowId, action, arguments: args,
          ...(action === "START" ? {} : { sessionId: page?.sessionId }) }) });
      if (controller.signal.aborted) return;
      if (action === "STOP") setStopped(true);
      else {
        if (!Array.isArray(result.rows) || typeof result.sessionId !== "string") throw new Error("观察结果格式无效");
        if (action !== "CONTINUE") setAppliedQuery(action === "SNAPSHOT" ? query.trim() : "");
        setPage(result); setExpanded(""); setStopped(false);
      }
    } catch (reason) {
      if (controller.signal.aborted) return;
      const failure = reason as { code?: string; message?: string };
      if (failure.code === "UNLOCK_DENIED" || failure.code === "ACCESS_DENIED" || failure.code === "SESSION_EXPIRED") {
        access.proof = null;
        setPage(null);
      } else if (failure.code === "TARGET_UNAVAILABLE" || failure.code === "OBSERVATION_UNAVAILABLE") {
        setStopped(true);
      }
      setError(failure.message ?? "SQL 调试请求失败");
    } finally {
      pending.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  function unlock(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const password = String(new FormData(form).get("password") ?? "");
    form.reset();
    void run("START", password);
  }

  return <section className="maintenance-sql" aria-label="SQL 调试">
    <div className="maintenance-sql-controls">
      <label>数据库目标 <select value={target?.targetId ?? ""} disabled={busy || (!!page && !stopped)}
        onChange={event => { setTargetId(event.target.value); setPage(null); }}>
        {!target && <option value="">{targets ? "暂无可用目标" : "正在读取目标"}</option>}
        {targets?.map(item => <option key={item.targetId}>{item.targetId}</option>)}
      </select></label>
      <button className="center-button center-button--primary" disabled={target?.ready !== true || loadingTargets || busy || (!!page && !stopped)}
        onClick={() => void run("START")}>开始观察</button>
      <button className="center-button" disabled={!page || stopped || busy} onClick={() => void run("STOP")}>停止观察</button>
      <button className="center-button" disabled={loadingTargets || busy || (!!page && !stopped)}
        onClick={() => setTargetRefresh(previous => previous + 1)}>刷新目标</button>
      <span role="status">{target && target.ready !== true ? "等待执行节点连接" : busy ? "正在处理" : page?.running && !stopped ? "观察中" : "未在观察"}</span>
    </div>
    {challenge && <form className="maintenance-sql-controls" onSubmit={unlock}>
      <label>二级密码 <input type="password" name="password" autoComplete="off" required /></label>
      <button className="center-button" disabled={busy || target?.ready !== true || loadingTargets}>解锁并开始</button>
      <button className="center-button" type="button" onClick={() => setChallenge(false)}>取消</button>
    </form>}
    {error && <p className="center-error" role="alert">{error}</p>}
    {page?.message && <p>{page.message}</p>}
    <form className="maintenance-sql-controls" onSubmit={event => { event.preventDefault(); void run("SNAPSHOT"); }}>
      <label>搜索 SQL 或参数 <input type="search" value={query} maxLength={256}
        onChange={event => setQuery(event.target.value)} /></label>
      <button className="center-button" disabled={!page || stopped || busy}>刷新结果</button>
      {page && <span>{page.matched} / {page.total} 条</span>}
    </form>
    {page?.oversizeRow !== undefined && <p role="status">有一条记录超过单页容量，后续记录可继续翻页。</p>}
    {page?.rows.length ? <table className="maintenance-sql-table">
      <thead><tr><th scope="col">采集时间</th><th scope="col">SQL 摘要</th><th scope="col">耗时</th></tr></thead>
      {page.rows.map(row => <tbody key={row.id}>
        <tr className={expanded === row.id ? "is-expanded" : undefined}>
          <td>{row.time}</td>
          <td><button className="maintenance-sql-summary" aria-expanded={expanded === row.id}
            onClick={() => setExpanded(expanded === row.id ? "" : row.id)}><code>{highlight(row.sql, appliedQuery)}</code></button></td>
          <td className="maintenance-sql-duration">{row.durationMs.toFixed(2)} ms</td>
        </tr>
        {expanded === row.id && <tr><td colSpan={3} className="maintenance-sql-detail">
          <h3>SQL</h3><pre>{highlight(row.sql, appliedQuery)}</pre>
          {!!row.parameters && row.parameters !== "未采集到可读绑定参数" && <><h3>采集到的参数</h3><pre>{highlight(row.parameters, appliedQuery)}</pre></>}
          {(row.nodes?.length || row.nestedSql.some(Boolean)) ? <details><summary>调用链</summary>
            {(row.nodes?.length ? row.nodes.slice(1).map(node => node.sql || node.name) : row.nestedSql.filter(Boolean))
              .map((sql, index) => <pre key={index}>{sql}</pre>)}
          </details> : null}
          {!!row.errors?.length && <details><summary>异常记录（{row.errors.length}）</summary>
            {row.errors.map((message, index) => <pre key={index}>{message}</pre>)}</details>}
          <details><summary>原始信息</summary><p>会话 {row.session} · {row.result}</p></details>
        </td></tr>}
      </tbody>)}
    </table> : <p role="status">{page ? "暂无匹配的观察记录" : "开始观察后，在业务系统重现操作，再刷新结果。"}</p>}
    {page?.nextOffset != null && !stopped && <div><button className="center-button" disabled={busy}
      onClick={() => void run("CONTINUE")}>下一页</button></div>}
  </section>;
}
