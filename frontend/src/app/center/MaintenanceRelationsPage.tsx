import { useEffect, useId, useRef, useState, type FormEvent } from "react";
import { AlertCircle, Check, Clock, LoaderCircle, RefreshCw } from "lucide-react";
import {
  maintenanceRelationsApi, type RelationsJob, type RelationsJobStatus, type RelationsSubmission, type RelationsTarget,
} from "../../api/maintenanceRelations";
import "./maintenance-relations.css";

type Props = { nodeId: string; csrfToken: string };
type EntryWork =
  | { kind: "draft"; request: RelationsSubmission }
  | { kind: "job"; targetId: string; taskId: string; result: RelationsJob | null };
type WindowSession = { csrfToken: string; windowId: string; proof: string | null; entries: Map<string, EntryWork> };
type Issue = { message: string; blocksRequests?: boolean };

let windowSession: WindowSession | undefined;

function randomId() {
  const bytes = window.crypto.getRandomValues(new Uint8Array(16));
  return Array.from(bytes, byte => byte.toString(16).padStart(2, "0")).join("");
}

function sessionFor(csrfToken: string): WindowSession {
  if (windowSession?.csrfToken !== csrfToken) {
    windowSession = { csrfToken, windowId: randomId(), proof: null, entries: new Map() };
  }
  return windowSession;
}

function errorCode(reason: unknown) {
  return (reason as { code?: string })?.code;
}

function blockingIssue(code: string | undefined, session: WindowSession): Issue | undefined {
  switch (code) {
    case "AUTH_REQUIRED":
    case "SESSION_EXPIRED":
      session.proof = null;
      return { message: "登录已失效，请重新登录", blocksRequests: true };
    case "CSRF_REJECTED":
      session.proof = null;
      return { message: "安全校验失败，请刷新页面后重试", blocksRequests: true };
    case "MAINTENANCE_WINDOW_CLOSED":
      session.proof = null;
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
      {status === "SUCCEEDED" && <div><dt>可见表数量</dt><dd>{job.result?.tableCount?.toLocaleString("zh-CN")} 张</dd></div>}
    </dl>
    {issue && <div className="center-error" role="alert">
      {issue.message}
      {!issue.blocksRequests && <button type="button" className="center-button" onClick={retry}>重试查询状态</button>}
    </div>}
  </div>;
}

export function MaintenanceRelationsPage(props: Props) {
  return <RelationsWorkspace key={JSON.stringify([props.nodeId, props.csrfToken])} {...props} />;
}

function RelationsWorkspace({ nodeId, csrfToken }: Props) {
  const [session] = useState(() => sessionFor(csrfToken));
  const [work, setWork] = useState<EntryWork | null>(() => session.entries.get(nodeId) ?? null);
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
  const target = targets?.find(item => item.targetId === selectedId) ?? targets?.[0];
  const live = !!job && isLive(job.result?.status);
  const pollTaskId = live && !statusIssue && !blocked ? job.taskId : null;
  const pollTarget = pollTaskId ? job?.targetId : undefined;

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
    void maintenanceRelationsApi.targets(nodeId, controller.signal).then(
      result => { if (!controller.signal.aborted) setTargets(result); },
      reason => {
        if (!controller.signal.aborted) setTargetIssue(blockingIssue(errorCode(reason), session)
          ?? { message: "数据库目标清单读取失败" });
      },
    );
    return () => controller.abort();
  }, [nodeId, session, targetVersion]);

  useEffect(() => {
    if (!pollTaskId || !pollTarget) return;
    const controller = new AbortController();
    let timer: number | undefined;
    const poll = async () => {
      try {
        const result = await maintenanceRelationsApi.job(nodeId, pollTaskId, controller.signal);
        if (controller.signal.aborted) return;
        const next: EntryWork = { kind: "job", targetId: pollTarget, taskId: pollTaskId, result };
        session.entries.set(nodeId, next);
        setWork(next);
        if (isLive(result.status)) timer = window.setTimeout(() => void poll(), 1500);
      } catch (reason) {
        if (controller.signal.aborted) return;
        const code = errorCode(reason);
        setStatusIssue(blockingIssue(code, session) ?? {
          message: code === "TASK_NOT_FOUND" ? "该任务已不可查看" : "任务状态读取失败",
        });
      }
    };
    void poll();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [nodeId, pollTaskId, pollTarget, session]);

  function saveWork(next: EntryWork | null) {
    if (next) session.entries.set(nodeId, next);
    else session.entries.delete(nodeId);
    setWork(next);
  }

  function refreshTargets() {
    setTargets(null);
    setTargetIssue(null);
    setTargetVersion(version => version + 1);
  }

  async function perform(password?: string) {
    const selection = draft ?? target;
    if (action.current || blocked || !selection) return;
    const controller = new AbortController();
    const { signal } = controller;
    action.current = controller;
    setActionIssue(null);
    let phase: "unlock" | "submit" = password === undefined ? "submit" : "unlock";
    setPending(phase);
    try {
      if (password !== undefined) {
        const proof = await maintenanceRelationsApi.unlock(session.windowId, password, csrfToken, signal);
        if (signal.aborted) return;
        session.proof = proof;
      }
      if (!session.proof) return;
      phase = "submit";
      setChallenge(false);
      setPending(phase);
      const input = draft ?? { ...selection, requestKey: randomId(), windowId: session.windowId };
      saveWork({ kind: "draft", request: input });
      const taskId = await maintenanceRelationsApi.submit(nodeId, input, csrfToken, session.proof, signal);
      if (signal.aborted) return;
      setStatusIssue(null);
      saveWork({ kind: "job", targetId: input.targetId, taskId, result: null });
    } catch (reason) {
      if (signal.aborted) return;
      const code = errorCode(reason);
      const stop = blockingIssue(code, session);
      if (stop) {
        setChallenge(false);
        setActionIssue(stop);
      } else if (phase === "unlock") {
        const message = code === "UNLOCK_DENIED" ? "二级密码校验失败，或当前账号的解锁权限已变更"
          : code === "UNLOCK_CAPACITY_REACHED" ? "当前解锁窗口数量已达上限"
          : "解锁请求失败，请重试";
        setActionIssue({ message });
      } else if (code === "UNLOCK_DENIED") {
        session.proof = null;
        setChallenge(true);
        setActionIssue({ message: "解锁已失效，请重新输入二级密码" });
      } else if (code === "TARGET_UNAVAILABLE" || code === "TARGET_BUSY" || code === "IDEMPOTENCY_CONFLICT") {
        saveWork(null);
        if (code === "TARGET_UNAVAILABLE") refreshTargets();
        const message = code === "TARGET_UNAVAILABLE" ? "数据库目标已变更，请确认目标后重试"
          : code === "TARGET_BUSY" ? "数据库目标已有任务，请稍后重试"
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
    session.proof = null;
    setLockIssue(null);
    setPending("lock");
    try {
      await maintenanceRelationsApi.lock(session.windowId, csrfToken, controller.signal);
      if (!controller.signal.aborted) restoreFocus.current = true;
    } catch (reason) {
      if (!controller.signal.aborted) setLockIssue(blockingIssue(errorCode(reason), session) ?? {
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
    if (session.proof) void perform();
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
  const actionText = pending === "submit" ? "提交中" : draft ? "确认提交结果" : "读取表数量";
  const canLock = !!session.proof || pending === "lock" || !!lockIssue;

  return <div className="maintenance-relations">
    {!targets && !targetIssue && <p className="center-empty" role="status">正在读取数据库目标</p>}
    {targetIssue && <div className="center-error" role="alert">{targetIssue.message}
      <button type="button" className="center-button" onClick={refreshTargets}>重试读取目标</button>
    </div>}
    {targets && !targets.length && !draft && <div className="maintenance-relations-empty">
      <p className="center-empty" role="status">当前服务器暂无可用数据库目标</p>
      <button type="button" className="icon-button" aria-label="刷新数据库目标" title="刷新数据库目标" onClick={refreshTargets}>
        <RefreshCw size={16} aria-hidden="true" />
      </button>
    </div>}
    {(targetId || canLock) && <div className="maintenance-relations-controls">
      {targetId && <label className="center-node-select">数据库目标
        <select value={targetId} disabled={!!draft || live || challenge || !!pending} onChange={event => {
          setSelectedId(event.target.value);
          setActionIssue(null);
        }}>
          {draft && !targets?.some(item => item.targetId === targetId) && <option value={targetId}>{targetId}</option>}
          {targets?.map(item => <option key={item.targetId} value={item.targetId}>{item.targetId}</option>)}
        </select>
      </label>}
      {targetId && !challenge && <button ref={trigger} type="button" className="center-button center-button--primary"
        disabled={!!pending || live || unknownForTarget} onClick={start}>
        {pending === "submit" && <LoaderCircle className="center-spin" size={16} aria-hidden="true" />}
        {actionText}
      </button>}
      {canLock && !challenge && <button type="button" className="center-button"
        disabled={!!pending} onClick={() => void lock()}>
        {pending === "lock" ? "正在锁定" : lockIssue ? "重试锁定" : "锁定当前窗口"}
      </button>}
    </div>}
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
    {job && <TaskStatus job={job} issue={statusIssue} retry={() => setStatusIssue(null)} />}
  </div>;
}
