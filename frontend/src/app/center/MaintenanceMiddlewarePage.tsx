import { useEffect, useRef, useState, type FormEvent } from "react";
import { request } from "../../api/client";
import { maintenanceRequestId, maintenanceWindowApi, maintenanceWindowSession } from "../../api/maintenanceRelations";

const actions = { start: "启动", stop: "停止", restart: "重启" } as const;
type Action = keyof typeof actions;
type Target = { targetId: string; settingsRevision: number };
type Draft = Target & { action: Action; requestKey: string };
type Job = Draft & { taskId: string; status?: string; reviewed?: boolean };
type Work = Draft | Job;
const labels: Record<string, string> = {
  QUEUED: "等待派发", DISPATCHED: "已派发", SUCCEEDED: "服务管理器已完成操作",
  FAILED_SAFE: "操作未执行", UNKNOWN: "结果未知，请核查服务状态", EXPIRED_BEFORE_DISPATCH: "任务在派发前已过期",
};
const id = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
const terminal = (status?: string) => !!status && status !== "QUEUED" && status !== "DISPATCHED";
let session: { access: ReturnType<typeof maintenanceWindowSession>; entries: Map<string, Work> } | undefined;

export function MaintenanceMiddlewarePage(props: { nodeId: string; csrfToken: string }) {
  return <Workspace key={JSON.stringify([props.nodeId, props.csrfToken])} {...props} />;
}

function Workspace({ nodeId, csrfToken }: { nodeId: string; csrfToken: string }) {
  const [state] = useState(() => {
    const access = maintenanceWindowSession(csrfToken);
    if (session?.access !== access) session = { access, entries: new Map() };
    return session;
  });
  const { access } = state;
  const [work, setWork] = useState<Work | undefined>(() => state.entries.get(nodeId));
  const [targets, setTargets] = useState<Array<Target & { action: Action }> | null>(null);
  const [selected, setSelected] = useState("");
  const [challenge, setChallenge] = useState<Draft>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [targetError, setTargetError] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const [pollError, setPollError] = useState(false);
  const pending = useRef<AbortController | null>(null);
  const base = `api/maintenance/nodes/${encodeURIComponent(nodeId)}/middleware-`;
  const job = work && "taskId" in work ? work : undefined;
  const draft = work && !("taskId" in work) ? work : undefined;
  const pollId = job && !terminal(job.status) && !pollError ? job.taskId : undefined;
  const pollAction = pollId ? job?.action : undefined;
  const targetId = draft?.targetId ?? (targets?.some(target => target.targetId === selected) ? selected : targets?.[0]?.targetId);
  const blocked = busy || !!challenge || !!draft || (!!job && !terminal(job.status));

  function save(next: Work) {
    state.entries.set(nodeId, next);
    setWork(next);
  }

  useEffect(() => () => pending.current?.abort(), []);
  useEffect(() => {
    const controller = new AbortController();
    void Promise.all((Object.keys(actions) as Action[]).map(async action => {
      const result = await request<{ targets: Target[] }>(`${base}${action}-targets`, { signal: controller.signal });
      if (!Array.isArray(result?.targets)) throw new Error("Invalid targets");
      return result.targets.map(target => {
        if (typeof target?.targetId !== "string" || !id.test(target.targetId)
            || !Number.isSafeInteger(target.settingsRevision) || target.settingsRevision < 1) throw new Error("Invalid target");
        return { targetId: target.targetId, settingsRevision: target.settingsRevision, action };
      });
    })).then(
      lists => { if (!controller.signal.aborted) setTargets(lists.flat()); },
      () => { if (!controller.signal.aborted) setTargetError(true); },
    );
    return () => controller.abort();
  }, [base, refresh]);

  useEffect(() => {
    if (!pollId || !pollAction) return;
    const controller = new AbortController();
    let timer: number | undefined;
    const poll = async () => {
      try {
        const result = await request<{ taskId: string; status: string; outcome: string | null; reviewed?: true }>(
          `${base}${pollAction}-jobs/${encodeURIComponent(pollId)}`, { signal: controller.signal });
        if (controller.signal.aborted) return;
        if (result?.taskId !== pollId || !Object.prototype.hasOwnProperty.call(labels, result.status)
            || (result.reviewed !== undefined && (result.reviewed !== true || result.status !== "UNKNOWN"))
            || result.outcome !== (["SUCCEEDED", "FAILED_SAFE", "UNKNOWN"].includes(result.status) ? result.status : null)) {
          throw new Error("Invalid status");
        }
        const current = state.entries.get(nodeId);
        if (!current || !("taskId" in current) || current.taskId !== pollId) return;
        const next = { ...current, status: result.status, reviewed: result.reviewed };
        state.entries.set(nodeId, next);
        setWork(next);
        if (!terminal(result.status)) timer = window.setTimeout(() => void poll(), 1500);
      } catch {
        if (!controller.signal.aborted) setPollError(true);
      }
    };
    void poll();
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [base, nodeId, pollAction, pollId, state]);

  async function submit(input: Draft, password?: string) {
    if (pending.current) return;
    const controller = new AbortController();
    const { signal } = controller;
    pending.current = controller;
    setBusy(true);
    setError("");
    let submitting = false;
    try {
      if (password !== undefined) {
        const proof = await maintenanceWindowApi.unlock(access.windowId, password, csrfToken, signal);
        if (signal.aborted) return;
        access.proof = proof;
      }
      if (!access.proof) { setChallenge(input); return; }
      submitting = true;
      setChallenge(undefined);
      save(input);
      const { targetId, settingsRevision, requestKey } = input;
      const reply = await request<{ taskId: string }>(`${base}${input.action}-jobs`, {
        method: "POST", signal, headers: { "X-CSRF-Token": csrfToken, "X-Unlock-Token": access.proof },
        body: JSON.stringify({ targetId, settingsRevision, requestKey, windowId: access.windowId }),
      });
      if (signal.aborted) return;
      if (typeof reply?.taskId !== "string" || !id.test(reply.taskId)) throw new Error("Invalid task ID");
      setPollError(false);
      save({ ...input, taskId: reply.taskId });
    } catch (reason) {
      if (signal.aborted) return;
      const code = (reason as { code?: string })?.code;
      if (code === "UNLOCK_DENIED") {
        access.proof = null;
        setChallenge(input);
        setError("请重新输入二级密码");
      } else if (code === "MAINTENANCE_WINDOW_CLOSED" || code === "AUTH_REQUIRED" || code === "SESSION_EXPIRED" || code === "CSRF_REJECTED") {
        access.proof = null;
        setChallenge(undefined);
        setError(code === "MAINTENANCE_WINDOW_CLOSED" ? "维护窗口已关闭" : "登录或安全凭据已失效，请刷新页面");
      } else if (!submitting) {
        setError("解锁失败，请检查二级密码后重试");
      } else if (code === "TARGET_UNAVAILABLE" || code === "TARGET_BUSY") {
        state.entries.delete(nodeId);
        setWork(undefined);
        setTargets(null);
        setTargetError(false);
        setRefresh(value => value + 1);
        setError(code === "TARGET_BUSY" ? "目标已有任务，请先核查任务状态" : "服务目标已变更，请重新选择");
      } else {
        setError("提交结果未确认，可以使用原请求确认");
      }
    } finally {
      if (!signal.aborted) { pending.current = null; setBusy(false); }
    }
  }

  function unlock(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const field = event.currentTarget.elements.namedItem("secondary") as HTMLInputElement;
    const password = field.value;
    field.value = "";
    if (challenge && password) void submit(challenge, password);
  }

  return <div className="maintenance-relations">
    {targetError ? <div className="center-error" role="alert">服务目标读取失败
      <button type="button" className="center-button" onClick={() => {
        setTargetError(false); setRefresh(value => value + 1);
      }}>重试读取目标</button>
    </div> : !targets ? <p role="status">正在读取服务目标</p>
      : !targets.length && <p className="center-empty" role="status">当前服务器暂无可用的 Tomcat 控制动作</p>}
    {!!targets?.length && <div className="maintenance-relations-controls">
      <label className="center-node-select">服务目标
        <select value={targetId} disabled={blocked} onChange={event => setSelected(event.target.value)}>
          {[...new Set(targets.map(target => target.targetId))].map(target => <option key={target}>{target}</option>)}
        </select>
      </label>
      {targets.filter(target => target.targetId === targetId).map(target => (
        <button key={target.action} type="button" className="center-button"
          disabled={blocked || (job?.status === "UNKNOWN" && !job.reviewed && job.targetId === targetId)}
          onClick={() => setChallenge({ ...target, requestKey: maintenanceRequestId() })}>
          {actions[target.action]}
        </button>
      ))}
    </div>}
    {draft && !challenge && <button type="button" className="center-button" disabled={busy}
      onClick={() => void submit(draft)}>确认提交结果</button>}
    {challenge && <form className="maintenance-relations-challenge" onSubmit={unlock}>
      <p>确认{actions[challenge.action]} {challenge.targetId}？</p>
      <div className="maintenance-relations-controls">
        <label>二级密码<input name="secondary" type="password" autoComplete="off" required disabled={busy} /></label>
        <button className="center-button center-button--primary" type="submit" disabled={busy}>
          {busy ? "处理中" : `解锁并${actions[challenge.action]}`}
        </button>
        <button className="center-button" type="button" disabled={busy} onClick={() => setChallenge(undefined)}>取消</button>
      </div>
    </form>}
    {error && <p className="center-error" role="alert">{error}</p>}
    {job && <div className="maintenance-relations-task">
      <h2>最近任务</h2>
      <dl className="maintenance-relations-details">
        <div><dt>服务目标</dt><dd>{job.targetId}</dd></div>
        <div><dt>动作</dt><dd>{actions[job.action]}</dd></div>
        <div><dt>状态</dt><dd role="status">{job.reviewed ? "结果未知，已核查并解除占用" : job.status ? labels[job.status] : "正在查询任务状态"}</dd></div>
      </dl>
      {(pollError || (job.status === "UNKNOWN" && !job.reviewed)) &&
        <button type="button" className="center-button" onClick={() => {
          setPollError(false);
          save({ ...job, status: undefined });
        }}>重新查询状态</button>}
    </div>}
  </div>;
}
