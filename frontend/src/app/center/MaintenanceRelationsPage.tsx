import { useEffect, useId, useRef, useState, type FormEvent } from "react";
import { AlertCircle, Check, Clock, LoaderCircle, RefreshCw } from "lucide-react";
import {
  isSourceObject, maintenanceRelationsApi, maintenanceRequestId, maintenanceWindowSession, type MaintenanceWindowSession,
  type RelationsJob, type RelationsJobStatus, type RelationsSubmission, type RelationsTarget,
  type RelationObject, type RelationsMode, type RelationsQuery, type RelationsResult,
} from "../../api/maintenanceRelations";

type Props = { nodeId: string; csrfToken: string };
type EntryWork =
  | { kind: "draft"; request: RelationsSubmission }
  | ({ kind: "job"; taskId: string; result: RelationsJob | null } & RelationsTarget);
type SourceContext = { object: RelationObject; target: RelationsTarget; schema: string };
type RelationsSession = { access: MaintenanceWindowSession; entries: Map<string, EntryWork> };
type Issue = { message: string; blocksRequests?: boolean };

let relationsSession: RelationsSession | undefined;

function sessionFor(csrfToken: string): RelationsSession {
  const access = maintenanceWindowSession(csrfToken);
  if (relationsSession?.access !== access) relationsSession = { access, entries: new Map() };
  return relationsSession;
}

function errorCode(reason: unknown) {
  return (reason as { code?: string })?.code;
}

function blockingIssue(code: string | undefined, access: MaintenanceWindowSession): Issue | undefined {
  switch (code) {
    case "AUTH_REQUIRED":
    case "SESSION_EXPIRED":
      access.proof = null;
      return { message: "登录已失效，请重新登录", blocksRequests: true };
    case "CSRF_REJECTED":
      access.proof = null;
      return { message: "安全校验失败，请刷新页面后重试", blocksRequests: true };
    case "MAINTENANCE_WINDOW_CLOSED":
      access.proof = null;
      return { message: "维护窗口已关闭", blocksRequests: true };
    case "ACCESS_DENIED":
      return { message: "当前服务器的数据库关系操作未获授权", blocksRequests: true };
    default:
      return undefined;
  }
}

function isLive(status: RelationsJobStatus | undefined) {
  return status === undefined || status === "QUEUED" || status === "DISPATCHED";
}

const labels: Record<RelationsJobStatus, string> = {
  QUEUED: "等待派发", DISPATCHED: "已派发", SUCCEEDED: "读取完成", FAILED_SAFE: "读取失败",
  UNKNOWN: "结果未确认", EXPIRED_BEFORE_DISPATCH: "派发前已过期",
};

const relationKinds: Record<string, string> = {
  DEPENDENCY: "依赖",
  FOREIGN_KEY: "外键",
  FOREIGN_KEY_UPDATE: "外键更新影响",
  VIEW_REFERENCE: "视图引用",
  TRIGGER_ATTACHMENT: "触发器挂接",
};
const objectTypes: Record<string, string> = {
  TABLE: "表", COLUMN: "字段", VIEW: "视图", PROCEDURE: "存储过程", FUNCTION: "函数", TRIGGER: "触发器",
};

function AnalysisResult({ result, target, nodeId, csrfToken }: Props & { result: RelationsResult; target: RelationsTarget }) {
  const [object, setObject] = useState<RelationObject | null>(null);
  const [mysqlSourceTarget, setMysqlSourceTarget] = useState<string | null>(null);
  const sourceScope = result.databaseType === "MYSQL" && result.analysis === "references"
    && result.nodes.some(node => node.sourceAvailable === true && isSourceObject(node)) ? JSON.stringify([nodeId, target.targetId, target.settingsRevision]) : null;
  useEffect(() => {
    if (!sourceScope) return;
    const controller = new AbortController();
    void maintenanceRelationsApi.targets(nodeId, controller.signal, "source").then(targets => {
      if (!controller.signal.aborted) {
        setMysqlSourceTarget(targets.some(item => item.targetId === target.targetId
          && item.settingsRevision === target.settingsRevision) ? sourceScope : null);
      }
    }, () => { if (!controller.signal.aborted) setMysqlSourceTarget(null); });
    return () => controller.abort();
  }, [nodeId, sourceScope, target.targetId, target.settingsRevision]);
  const mysqlSourceAllowed = sourceScope !== null && mysqlSourceTarget === sourceScope;

  const sourcePanelId = useId();
  const sourceHeading = useRef<HTMLHeadingElement>(null);
  const sourceTrigger = useRef<HTMLButtonElement | null>(null);
  useEffect(() => { if (object) sourceHeading.current?.focus(); }, [object]);
  const byId = new Map(result.nodes.map(node => [node.id, node]));
  const root = result.rootId ? byId.get(result.rootId)?.name : undefined;
  return <><section className="maintenance-relations-task maintenance-relations-result">
    <h2>{result.analysis === "update" ? "字段影响结果" : "对象引用结果"}</h2>
    <p><strong>{root ?? result.query}</strong><span className="maintenance-relations-schema">{result.schema}</span></p>
    {!result.nodes.length && <p className="center-empty">本次读取未找到匹配对象</p>}
    {!root && result.nodes.length > 0 && <p>匹配到多个对象，请用表名和字段名缩小范围。</p>}
    {result.databaseType === "MYSQL" && <p>
      {result.analysis === "update" ? "MySQL 字段影响按 1 层外键更新关系展示。" : "MySQL 对象引用依据可见的数据库字典。"}
    </p>}
    {result.truncated && <p role="status">结果仅覆盖本次读取到的范围。</p>}
    {result.nodes.length > 0 && <ul className="maintenance-relations-objects" aria-label="相关对象">
      {result.nodes.map(node => <li key={node.id}>
        <span>{objectTypes[node.type] ?? node.type}</span><code>{node.name}</code>
        {(result.databaseType === "DM" || (mysqlSourceAllowed && node.sourceAvailable === true))
          && isSourceObject(node) && <button type="button" className="center-button maintenance-relations-source-link"
          aria-label={`查看源码 ${node.name}`} aria-controls={object ? sourcePanelId : undefined}
          aria-expanded={object?.name === node.name && object.type === node.type} onClick={event => {
            sourceTrigger.current = event.currentTarget;
            setObject({ name: node.name, type: node.type });
          }}>查看源码</button>}
      </li>)}
    </ul>}
    {result.edges.length > 0 && <div className="maintenance-relations-evidence">
      <table>
        <thead><tr><th scope="col">来源</th><th scope="col">目标</th><th scope="col">关系</th><th scope="col">依据</th></tr></thead>
        <tbody>{result.edges.map((edge, index) => <tr key={index}>
          <td><code>{byId.get(edge.source)?.name ?? edge.source}</code></td>
          <td><code>{byId.get(edge.target)?.name ?? edge.target}</code></td>
          <td>{relationKinds[edge.kind] ?? edge.kind}</td><td>{edge.evidence}</td>
        </tr>)}</tbody>
      </table>
    </div>}
    {root && !result.edges.length && <p className="center-empty">本次读取未发现关联</p>}
    {result.warnings.length > 0 && <details open={result.truncated}>
      <summary>采集说明（{result.warnings.length}）</summary>
      <ul>{result.warnings.map((warning, index) => <li key={index}>{warning}</li>)}</ul>
    </details>}
  </section>
    {object && <section id={sourcePanelId} className="maintenance-relations-task maintenance-relations-source">
      <div className="maintenance-relations-source-heading">
        <h2 ref={sourceHeading} tabIndex={-1}>对象源码 <code>{object.name}</code></h2>
        <button type="button" className="center-button" onClick={() => {
          setObject(null);
          sourceTrigger.current?.focus();
        }}>关闭源码</button>
      </div>
      <RelationsWorkspace key={JSON.stringify([object.name, object.type])} nodeId={nodeId} csrfToken={csrfToken}
        mode="source" source={{ object, target, schema: result.schema }} />
    </section>}
  </>;
}

function TaskStatus({ job, issue, retry }: {
  job: Extract<EntryWork, { kind: "job" }>; issue: Issue | null; retry: () => void;
}) {
  const status = job.result?.status;
  const label = job.result?.reason === "SCOPE_MISMATCH" ? "数据库范围不一致，任务未执行" : status && labels[status];
  const live = isLive(status);
  const tone = issue ? "warning" : live ? "pending" : status === "SUCCEEDED" ? "success" : "warning";
  const Icon = { pending: Clock, success: Check, warning: AlertCircle }[tone];
  return <div className="maintenance-relations-task">
    <h2>最近任务</h2>
    <dl className="maintenance-relations-details">
      <div><dt>数据库目标</dt><dd>{job.targetId}</dd></div>
      <div><dt>状态</dt><dd>
        <span className={`maintenance-relations-state maintenance-relations-state--${tone}`} role="status">
          <Icon size={16} aria-hidden="true" />
          {label ?? (issue ? "状态待查询" : "正在查询任务状态")}
        </span>
      </dd></div>
      {status === "SUCCEEDED" && job.result?.tableCount != null && <div><dt>可见表数量</dt><dd>{job.result?.tableCount?.toLocaleString("zh-CN")} 张</dd></div>}
    </dl>
    {issue && <div className="center-error" role="alert">
      {issue.message}
      {!issue.blocksRequests && <button type="button" className="center-button" onClick={retry}>重试查询状态</button>}
    </div>}
  </div>;
}

export function MaintenanceRelationsPage(props: Props) {
  return <RelationsModes key={JSON.stringify([props.nodeId, props.csrfToken])} {...props} />;
}

function RelationsModes(props: Props) {
  const [mode, setMode] = useState<RelationsMode>("overview");
  return <div className="maintenance-relations">
    <div className="maintenance-relations-modes" role="group" aria-label="数据库关系视图">
      <button type="button" className="center-button" aria-pressed={mode === "overview"}
        onClick={() => setMode("overview")}>表数量概览</button>
      <button type="button" className="center-button" aria-pressed={mode === "analysis"}
        onClick={() => setMode("analysis")}>关系分析</button>
    </div>
    <RelationsWorkspace key={mode} {...props} mode={mode} />
  </div>;
}

function RelationsWorkspace({ nodeId, csrfToken, mode, source }: Props & { mode: RelationsMode; source?: SourceContext }) {
  const [session] = useState(() => sessionFor(csrfToken));
  const { access } = session;
  const entryKey = JSON.stringify([nodeId, mode, source?.target.targetId, source?.target.settingsRevision,
    source?.schema, source?.object.type, source?.object.name]);
  const [work, setWork] = useState<EntryWork | null>(() => {
    const prior = session.entries.get(entryKey);
    if (mode !== "overview" && prior?.kind === "job") return { ...prior, result: null };
    return prior ?? null;
  });
  const [query, setQuery] = useState<RelationsQuery>({
    query: "", analysis: "update", direction: "both", depth: 2, candidates: false,
  });
  const [targets, setTargets] = useState<RelationsTarget[] | null>(null);
  const [selectedId, setSelectedId] = useState("");
  const [targetVersion, setTargetVersion] = useState(0);
  const [targetIssue, setTargetIssue] = useState<Issue | null>(null);
  const [actionIssue, setActionIssue] = useState<Issue | null>(null);
  const [statusIssue, setStatusIssue] = useState<Issue | null>(null);
  const [challenge, setChallenge] = useState(false);
  const [pending, setPending] = useState<"unlock" | "submit" | "lock" | null>(null);
  const [lockIssue, setLockIssue] = useState<Issue | null>(null);
  const action = useRef<AbortController | null>(null);
  const passwordInput = useRef<HTMLInputElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const restoreFocus = useRef(false);
  const challengeId = useId();

  const blocked = [targetIssue, actionIssue, statusIssue, lockIssue].find(issue => issue?.blocksRequests);
  const draft = work?.kind === "draft" ? work.request : null;
  const job = work?.kind === "job" ? work : null;
  const target = source
    ? targets?.find(item => item.targetId === source.target.targetId && item.settingsRevision === source.target.settingsRevision)
    : targets?.find(item => item.targetId === selectedId) ?? targets?.[0];
  const page = target ? job?.result?.sourcePage : null;
  const nextPage = page?.sourceVersion && page.nextLine !== null && page.nextOffset !== null
    ? { line: page.nextLine, offset: page.nextOffset, sourceVersion: page.sourceVersion } : null;
  const live = !!job && isLive(job.result?.status);
  const pollTaskId = live && !statusIssue && !blocked && (!source || target) ? job.taskId : null;
  const pollTarget = pollTaskId ? job?.targetId : undefined;
  const pollRevision = pollTaskId ? job?.settingsRevision : undefined;
  const sourceName = source?.object.name;
  const sourceType = source?.object.type;
  const sourceSchema = source?.schema;

  useEffect(() => () => action.current?.abort(), []);

  useEffect(() => {
    if (challenge && !pending) passwordInput.current?.focus();
    else if (!challenge && restoreFocus.current) {
      restoreFocus.current = false;
      trigger.current?.focus();
    }
  }, [challenge, pending]);

  useEffect(() => {
    const controller = new AbortController();
    void maintenanceRelationsApi.targets(nodeId, controller.signal, mode).then(
      result => { if (!controller.signal.aborted) setTargets(result); },
      reason => {
        if (!controller.signal.aborted) setTargetIssue(blockingIssue(errorCode(reason), access)
          ?? { message: "数据库目标清单读取失败" });
      },
    );
    return () => controller.abort();
  }, [nodeId, access, targetVersion, mode]);

  useEffect(() => {
    if (!pollTaskId || !pollTarget || pollRevision === undefined) return;
    const controller = new AbortController();
    let timer: number | undefined;
    const poll = async () => {
      try {
        const result = await maintenanceRelationsApi.job(nodeId, pollTaskId, controller.signal, mode);
        if (controller.signal.aborted) return;
        if (result.sourcePage && (result.sourcePage.name !== sourceName || result.sourcePage.type !== sourceType
            || result.sourcePage.schema !== sourceSchema)) {
          setStatusIssue({ message: "源码结果与所选对象或数据库模式不一致" });
          return;
        }
        const next: EntryWork = { kind: "job", targetId: pollTarget, settingsRevision: pollRevision, taskId: pollTaskId, result };
        session.entries.set(entryKey, mode === "overview" ? next : { ...next, result: null });
        setWork(next);
        if (isLive(result.status)) timer = window.setTimeout(() => void poll(), 1500);
      } catch (reason) {
        if (controller.signal.aborted) return;
        const code = errorCode(reason);
        setStatusIssue(blockingIssue(code, access) ?? {
          message: code === "TASK_NOT_FOUND" ? "该任务已不可查看" : "任务状态读取失败",
        });
      }
    };
    void poll();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [nodeId, pollTaskId, pollTarget, pollRevision, session, access, entryKey, mode, sourceName, sourceType, sourceSchema]);

  function saveWork(next: EntryWork | null) {
    if (next) session.entries.set(entryKey, next);
    else session.entries.delete(entryKey);
    setWork(next);
  }

  function refreshTargets() {
    setTargets(null);
    setTargetIssue(null);
    setTargetVersion(version => version + 1);
  }

  async function perform(password?: string) {
    const selection = draft ?? target;
    if (action.current || blocked || !selection || (source && !target)) return;
    const controller = new AbortController();
    const { signal } = controller;
    action.current = controller;
    setActionIssue(null);
    let phase: "unlock" | "submit" = password === undefined ? "submit" : "unlock";
    setPending(phase);
    try {
      if (password !== undefined) {
        const proof = await maintenanceRelationsApi.unlock(access.windowId, password, csrfToken, signal);
        if (signal.aborted) return;
        access.proof = proof;
      }
      if (!access.proof) return;
      phase = "submit";
      setChallenge(false);
      setPending(phase);
      const input = draft ?? { ...selection, requestKey: maintenanceRequestId(), windowId: access.windowId,
        ...(mode === "analysis" ? { query: {
          ...query,
          query: query.query.trim(),
          ...(target?.databaseType === "MYSQL" ? {
            candidates: false,
            depth: query.analysis === "update" ? 1 : query.depth,
          } : {}),
        } } : {}),
        ...(source ? { object: { ...source.object, ...(nextPage ?? { line: 0, offset: 0 }) } } : {}),
      };
      saveWork({ kind: "draft", request: input });
      const taskId = await maintenanceRelationsApi.submit(nodeId, input, csrfToken, access.proof, signal);
      if (signal.aborted) return;
      setStatusIssue(null);
      saveWork({ kind: "job", targetId: input.targetId, settingsRevision: input.settingsRevision, taskId, result: null });
    } catch (reason) {
      if (signal.aborted) return;
      const code = errorCode(reason);
      const stop = blockingIssue(code, access);
      if (stop) {
        setChallenge(false);
        setActionIssue(stop);
      } else if (phase === "unlock") {
        const message = code === "UNLOCK_DENIED" ? "二级密码校验失败，或当前账号的解锁权限已变更"
          : code === "UNLOCK_CAPACITY_REACHED" ? "当前解锁窗口数量已达上限"
          : "解锁请求失败，请重试";
        setActionIssue({ message });
      } else if (code === "UNLOCK_DENIED") {
        access.proof = null;
        setChallenge(true);
        setActionIssue({ message: "解锁已失效，请重新输入二级密码" });
      } else if (code === "TARGET_UNAVAILABLE" || code === "TARGET_BUSY" || code === "IDEMPOTENCY_CONFLICT"
          || code === "INVALID_MAINTENANCE_REQUEST") {
        saveWork(null);
        if (code === "TARGET_UNAVAILABLE") refreshTargets();
        const message = code === "TARGET_UNAVAILABLE" ? "数据库目标已变更，请确认目标后重试"
          : code === "TARGET_BUSY" ? "数据库目标已有任务，请稍后重试"
          : code === "INVALID_MAINTENANCE_REQUEST" ? "请检查对象名称和分析选项"
          : "请求标识已用于其他任务，请重新发起读取";
        setActionIssue({ message });
      } else {
        setActionIssue({ message: "提交结果未确认，可以使用原请求确认" });
      }
    } finally {
      if (!signal.aborted) {
        action.current = null;
        setPending(null);
      }
    }
  }

  async function lock() {
    if (action.current) return;
    const controller = new AbortController();
    action.current = controller;
    access.proof = null;
    setLockIssue(null);
    setPending("lock");
    try {
      await maintenanceRelationsApi.lock(access.windowId, csrfToken, controller.signal);
      if (!controller.signal.aborted) restoreFocus.current = true;
    } catch (reason) {
      if (!controller.signal.aborted) setLockIssue(blockingIssue(errorCode(reason), access) ?? {
        message: "本页已锁定，服务端锁定结果未确认",
      });
    } finally {
      if (!controller.signal.aborted) {
        action.current = null;
        setPending(null);
      }
    }
  }

  function start() {
    setLockIssue(null);
    setActionIssue(null);
    if (access.proof) void perform();
    else setChallenge(true);
  }

  function unlock(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const field = passwordInput.current;
    if (!field?.value) return;
    const password = field.value;
    field.value = "";
    void perform(password);
  }

  function cancel() {
    restoreFocus.current = true;
    setChallenge(false);
    setActionIssue(null);
  }

  if (blocked) return <div className="center-error" role="alert">{blocked.message}</div>;

  const targetId = draft?.targetId ?? target?.targetId;
  const unknownForTarget = job?.result?.status === "UNKNOWN" && job.targetId === targetId;
  const actionText = pending === "submit" ? "提交中" : draft ? "确认提交结果"
    : source ? (nextPage ? "读取下一段" : page?.changed ? "从头读取" : "读取源码")
    : mode === "analysis" ? "分析关系" : "读取表数量";
  const analysisQuery = draft?.query ?? query;
  const mysql = target?.databaseType === "MYSQL";
  const controlsLocked = !!draft || live || challenge || !!pending;
  const canLock = !!access.proof || pending === "lock" || !!lockIssue;

  return <div>
    {!targets && !targetIssue && <p className="center-empty" role="status">正在读取数据库目标</p>}
    {targetIssue && <div className="center-error" role="alert">{targetIssue.message}
      <button type="button" className="center-button" onClick={refreshTargets}>重试读取目标</button>
    </div>}
    {targets && !target && (!draft || source) && <div className="maintenance-relations-empty">
      <p className="center-empty" role="status">{source
        ? "原分析所用的数据库目标当前无法读取源码，请刷新目标后重新分析。"
        : "当前服务器暂无可用数据库目标"}</p>
      <button type="button" className="icon-button" aria-label="刷新数据库目标" title="刷新数据库目标" onClick={refreshTargets}>
        <RefreshCw size={16} aria-hidden="true" />
      </button>
    </div>}
    {!source && (targetId || canLock) && <div className="maintenance-relations-controls">
      {targetId && <label className="center-node-select">数据库目标
        <select value={targetId} disabled={controlsLocked} onChange={event => {
          setSelectedId(event.target.value);
          setActionIssue(null);
        }}>
          {draft && !targets?.some(item => item.targetId === targetId) && <option value={targetId}>{targetId}</option>}
          {targets?.map(item => <option key={item.targetId} value={item.targetId}>{item.targetId}</option>)}
        </select>
      </label>}
      {targetId && mode === "overview" && !challenge && <button ref={trigger} type="button" className="center-button center-button--primary"
        disabled={!!pending || live || unknownForTarget} onClick={start}>
        {pending === "submit" && <LoaderCircle className="center-spin" size={16} aria-hidden="true" />}
        {actionText}
      </button>}
      {canLock && !challenge && <button type="button" className="center-button"
        disabled={!!pending} onClick={() => void lock()}>
        {pending === "lock" ? "正在锁定" : lockIssue ? "重试锁定" : "锁定当前窗口"}
      </button>}
    </div>}
    {targetId && mode === "analysis" && <div className="maintenance-relations-analysis">
      <div className="maintenance-relations-query-fields">
        <label className="center-node-select">对象或字段
          <input value={analysisQuery.query} maxLength={512} placeholder="例如 A01.EMPLOYEE_ID"
            disabled={controlsLocked} onChange={event => {
              setQuery({ ...query, query: event.target.value });
              setActionIssue(null);
            }} />
        </label>
        <label className="center-node-select">分析方式
          <select value={analysisQuery.analysis} disabled={controlsLocked} onChange={event => {
            const analysis = event.target.value as RelationsQuery["analysis"];
            setQuery({ ...query, analysis, depth: Math.min(query.depth, analysis === "update" ? 6 : 3) });
            setActionIssue(null);
          }}>
            <option value="update">字段影响</option>
            <option value="references">对象引用</option>
          </select>
        </label>
        {analysisQuery.analysis === "references" && <label className="center-node-select">引用方向
          <select value={analysisQuery.direction} disabled={controlsLocked} onChange={event =>
            setQuery({ ...query, direction: event.target.value as RelationsQuery["direction"] })}>
            <option value="both">双向</option><option value="upstream">上游</option><option value="downstream">下游</option>
          </select>
        </label>}
        {mysql && analysisQuery.analysis === "update" ? <p>按一层外键关系分析</p> :
        <label className="center-node-select">分析深度
          <select value={analysisQuery.depth} disabled={controlsLocked} onChange={event =>
            setQuery({ ...query, depth: Number(event.target.value) })}>
            {Array.from({ length: analysisQuery.analysis === "update" ? 6 : 3 }, (_, index) =>
              <option key={index} value={index + 1}>{index + 1} 层</option>)}
          </select>
        </label>}
      </div>
      <div className="maintenance-relations-analysis-actions">
        {!mysql && analysisQuery.analysis === "references" && <label>
          <input type="checkbox" checked={analysisQuery.candidates} disabled={controlsLocked} onChange={event =>
            setQuery({ ...query, candidates: event.target.checked })} /> 包含候选引用
        </label>}
        {!challenge && <button ref={trigger} type="button" className="center-button center-button--primary"
          disabled={!!pending || live || unknownForTarget || (!draft && !query.query.trim())} onClick={start}>
          {pending === "submit" && <LoaderCircle className="center-spin" size={16} aria-hidden="true" />}
          {actionText}
        </button>}
      </div>
    </div>}
    {source && target && <>
      {page?.changed && <p className="center-empty" role="status">源码定义已变更，请从头读取。</p>}
      {page && !page.changed && <>
        <p className="maintenance-relations-source-position">
          {page.line === 0 ? "起始段" : `从字典第 ${page.line} 行读取`}
          {page.offset > 0 && `，该行偏移 ${page.offset}`}
        </p>
        {page.text ? <pre className="maintenance-relations-source-text" tabIndex={0} aria-label="源码内容">
          <code>{page.text}</code>
        </pre> : <p className="center-empty">未读取到该位置的对象源码</p>}
        {page.limited && <p role="status">源码超过读取上限，当前显示的源码不完整。</p>}
        {page.nextLine !== null && !nextPage && <p role="status">当前执行节点无法校验源码版本，续读不可用。</p>}
      </>}
      {!challenge && (!page || page.changed || nextPage || draft) && <button ref={trigger} type="button" className="center-button center-button--primary"
        disabled={!!pending || live || unknownForTarget} onClick={start}>{actionText}</button>}
    </>}
    {challenge && <form className="maintenance-relations-challenge" onSubmit={unlock}>
      <div className="maintenance-relations-controls">
        <label>二级密码
          <input ref={passwordInput} type="password" autoComplete="off" required disabled={!!pending}
            aria-describedby={actionIssue ? challengeId : undefined} />
        </label>
        <button type="submit" className="center-button center-button--primary" disabled={!!pending}>
          {pending === "unlock" && <LoaderCircle className="center-spin" size={16} aria-hidden="true" />}
          {pending === "unlock" ? "解锁中" : draft ? "解锁并确认" : "解锁并读取"}
        </button>
        <button type="button" className="center-button" disabled={!!pending} onClick={cancel}>取消</button>
      </div>
      {actionIssue && <p className="center-error" id={challengeId} role="alert">{actionIssue.message}</p>}
    </form>}
    {!challenge && actionIssue && <p className="center-error" role="alert">{actionIssue.message}</p>}
    {lockIssue && <p className="center-error" role="alert">{lockIssue.message}</p>}
    {!challenge && draft && !pending && !actionIssue && <p className="center-empty" role="status">上次提交结果未确认</p>}
    {job && (!source || target) && (!(job.result?.data || page) || statusIssue) &&
      <TaskStatus job={job} issue={statusIssue} retry={() => setStatusIssue(null)} />}
    {job?.result?.data && !statusIssue && <AnalysisResult key={job.taskId} result={job.result.data}
      nodeId={nodeId} csrfToken={csrfToken} target={{ targetId: job.targetId, settingsRevision: job.settingsRevision }} />}
  </div>;
}
