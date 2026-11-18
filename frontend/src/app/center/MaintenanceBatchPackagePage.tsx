import { useEffect, useRef, useState, type FormEvent } from "react";
import { Link, useSearchParams } from "react-router-dom";
import type { CenterApi, CenterNode } from "../../api/center";
import { request } from "../../api/client";
import { maintenanceRequestId, maintenanceWindowApi, maintenanceWindowSession } from "../../api/maintenanceRelations";
import type { PublicationKind } from "./MaintenancePackagePage";
import "./maintenance-relations.css";

const labels = { frontend: "前端包", war: "WAR 包", interface: "接口包" };
const states = {
  WAITING: "尚未提交", QUEUED: "等待节点领取", DISPATCHED: "执行中", SUCCEEDED: "发布成功",
  FAILED_SAFE: "发布失败", UNKNOWN: "结果待核查", EXPIRED_BEFORE_DISPATCH: "派发前已过期",
};
const batchStates = { READY: "可提交下一台", RUNNING: "正在执行或等待释放占用", PAUSED: "批次已暂停",
  SUCCEEDED: "全部完成", CLOSED: "批次已关闭" };
type Target = { entryNodeId: string; targetId: string; settingsRevision: number };
type Version = { sha256: string; sizeBytes: number; name: string };
type Batch = { batchId: string; source: Pick<Version, "sha256" | "sizeBytes">; status: keyof typeof batchStates;
  steps: (Target & { position: number; status: keyof typeof states; taskId?: string; reviewed?: true })[] };
const operationPath = (entry: string, operation: string) => "api/maintenance/nodes/" + encodeURIComponent(entry) + "/" + operation;
const targetKey = (target: Target) => JSON.stringify([target.entryNodeId, target.targetId]);
const uuid = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/;
const batchPath = (kind: PublicationKind) => "api/maintenance/package-batches/" + kind;

export function MaintenanceBatchPackagePage({ api, csrfToken, kinds }: {
  api: CenterApi; csrfToken: string; kinds: readonly PublicationKind[];
}) {
  const [query, setQuery] = useSearchParams();
  const requested = kinds.find(kind => kind === query.get("kind"));
  const [selected, select] = useState<PublicationKind>();
  const kind = requested ?? (selected && kinds.includes(selected) ? selected : kinds[0]);
  const batchId = query.get("batch");
  const [nodes, setNodes] = useState<CenterNode[]>();
  const [loadError, setLoadError] = useState(false);
  const [reload, refresh] = useState(0);
  useEffect(() => {
    let active = true;
    setLoadError(false);
    void api.operatorNodes().then(result => { if (active) setNodes(result); })
      .catch(() => { if (active) setLoadError(true); });
    return () => { active = false; };
  }, [api, reload]);
  return <section className="center-operator" aria-label="服务器批量操作工作区">
    <header className="center-page-header"><h1>服务器批量操作</h1></header>
    {batchId && requested && uuid.test(batchId) ? <>
      <button className="center-button" type="button" onClick={() => setQuery({})}>新建批次</button>
      <BatchProgress key={requested + batchId} kind={requested} batchId={batchId} nodes={nodes ?? []} csrfToken={csrfToken} />
    </> : batchId ? <p role="alert">批次链接无效或当前账号无法访问。</p> : <>
      <label className="center-node-select">包类型<select value={kind} onChange={event => select(event.target.value as PublicationKind)}>
        {kinds.map(value => <option key={value} value={value}>{labels[value]}</option>)}
      </select></label>
      {loadError ? <p role="alert">服务器清单读取失败。 <button className="center-button" onClick={() => refresh(value => value + 1)}>重新读取</button></p>
        : !nodes ? <p role="status">正在读取服务器清单</p>
          : <BatchPlan key={kind} kind={kind} nodes={nodes} csrfToken={csrfToken}
            open={id => setQuery({ kind, batch: id })} />}
    </>}
  </section>;
}

function BatchPlan({ kind, nodes, csrfToken, open }: {
  kind: PublicationKind; nodes: CenterNode[]; csrfToken: string; open: (batchId: string) => void;
}) {
  const [catalog, setCatalog] = useState<{ targets: Target[]; versions: Version[]; unavailable: number }>();
  const [loadError, setLoadError] = useState(false);
  const [reload, refresh] = useState(0);
  const [candidate, setCandidate] = useState("");
  const [ordered, setOrdered] = useState<Target[]>([]);
  const [selected, setSelected] = useState("");
  const [batchId, setBatchId] = useState("");
  const version = catalog?.versions.find(item => item.sha256 === selected) ?? catalog?.versions[0];
  useEffect(() => {
    const controller = new AbortController();
    setCatalog(undefined);
    setLoadError(false);
    const operation = kind === "frontend" ? "frontend-source" : kind + "-publish";
    void Promise.all(nodes.map(async node => {
      try {
        const result = await request<{ targets: Omit<Target, "entryNodeId">[] }>(
          operationPath(node.id, operation + "-targets"), { signal: controller.signal });
        return result.targets.map(target => ({ ...target, entryNodeId: node.id }));
      } catch { return null; }
    })).then(async groups => {
      if (controller.signal.aborted) return;
      const targets = groups.flatMap(group => group ?? []);
      const versions = targets.length ? (await request<{ versions: Version[] }>(
        operationPath(targets[0].entryNodeId, kind + "-source-versions"), { signal: controller.signal })).versions : [];
      if (!controller.signal.aborted) setCatalog({ targets, versions, unavailable: groups.filter(group => group === null).length });
    }).catch(() => { if (!controller.signal.aborted) setLoadError(true); });
    return () => controller.abort();
  }, [kind, nodes, reload]);

  function changeOrder(next: Target[]) {
    setOrdered(next);
    setBatchId("");
  }
  function move(index: number, offset: number) {
    const next = ordered.slice();
    const destination = index + offset;
    [next[index], next[destination]] = [next[destination], next[index]];
    changeOrder(next);
  }
  const available = catalog?.targets.filter(target => !ordered.some(item => targetKey(item) === targetKey(target))) ?? [];
  const choice = available.find(target => targetKey(target) === candidate) ?? available[0];
  return <div className="maintenance-relations-controls">
    {loadError && <p role="alert">发布目标或安装包读取失败。</p>}
    {(!catalog || catalog.unavailable > 0) && <button type="button" className="center-button"
      onClick={() => refresh(value => value + 1)}>刷新可选目标和安装包</button>}
    {!catalog && !loadError && <p role="status">正在读取发布目标和安装包</p>}
    {catalog && catalog.unavailable > 0 && <p role="status">有 {catalog.unavailable} 台服务器未返回可用目标。</p>}
    {catalog && !version && <p>该类型暂无可用安装包。先到<Link to="/packages">程序包升级</Link>上传一次。</p>}
    {version && <label className="center-node-select">主控安装包<select value={version.sha256}
      onChange={event => { setSelected(event.target.value); setBatchId(""); }}>
      {catalog?.versions.map(item => <option key={item.sha256} value={item.sha256}>
        {item.name} · {item.sha256.slice(0, 8)}
      </option>)}
    </select></label>}
    {catalog && <div className="maintenance-batch-form">
      <div className="maintenance-relations-controls">
        <label className="center-node-select">发布目标<select value={choice ? targetKey(choice) : ""} disabled={!choice}
          onChange={event => setCandidate(event.target.value)}>
          {!choice && <option value="">暂无其他目标</option>}
          {available.map(target => <option key={targetKey(target)} value={targetKey(target)}>{targetLabel(nodes, target)}</option>)}
        </select></label>
        <button className="center-button" type="button" disabled={!choice} onClick={() => choice && changeOrder([...ordered, choice])}>加入批次</button>
      </div>
      <ol aria-label="执行顺序" className="maintenance-batch-steps">
        {ordered.map((target, index) => <li key={targetKey(target)}>
          <span>{targetLabel(nodes, target)}</span>
          <button className="center-button" type="button" disabled={index === 0} onClick={() => move(index, -1)}>上移</button>
          <button className="center-button" type="button" disabled={index === ordered.length - 1} onClick={() => move(index, 1)}>下移</button>
          <button className="center-button" type="button" onClick={() => changeOrder(ordered.filter(item => item !== target))}>移除</button>
        </li>)}
      </ol>
      <BatchAction key={selected + JSON.stringify(ordered)} csrfToken={csrfToken} label="创建批次"
        disabled={!version || ordered.length < 2 || ordered.some(step => !catalog.targets.some(current =>
          targetKey(step) === targetKey(current) && step.settingsRevision === current.settingsRevision))}
        run={async (headers, windowId, signal) => {
          if (!version) return;
          const id = batchId || newBatchId();
          try {
            const result = await request<{ batchId: string }>(batchPath(kind), { method: "POST", headers, signal,
              body: JSON.stringify({ batchId: id, source: { sha256: version.sha256, sizeBytes: version.sizeBytes },
                targets: ordered, windowId }) });
            if (result.batchId !== id) throw new Error("批次回执不一致，请重试");
            if (!signal.aborted) open(id);
          } finally {
            if (!signal.aborted) setBatchId(id);
          }
        }} />
      {batchId && <Link to={"?kind=" + kind + "&batch=" + batchId}>查看已提交批次</Link>}
    </div>}
  </div>;
}

function newBatchId() {
  const chars = maintenanceRequestId();
  return chars.slice(0, 8) + "-" + chars.slice(8, 12) + "-4" + chars.slice(13, 16) + "-8" + chars.slice(17, 20) + "-" + chars.slice(20);
}

function targetLabel(nodes: CenterNode[], target: Target) {
  return (nodes.find(node => node.id === target.entryNodeId)?.name ?? target.entryNodeId) + " · " + target.targetId;
}

function BatchProgress({ kind, batchId, nodes, csrfToken }: {
  kind: PublicationKind; batchId: string; nodes: CenterNode[]; csrfToken: string;
}) {
  const [batch, setBatch] = useState<Batch>();
  const [error, setError] = useState("");
  const [reload, refresh] = useState(0);
  const [confirmClose, setConfirmClose] = useState(false);
  const path = batchPath(kind) + "/" + batchId;
  useEffect(() => {
    const controller = new AbortController();
    let timer: number | undefined;
    setError("");
    const read = async () => {
      try {
        const result = await request<Batch>(path, { signal: controller.signal });
        if (controller.signal.aborted) return;
        if (result.batchId !== batchId || !Object.prototype.hasOwnProperty.call(batchStates, result.status)) {
          throw new Error("批次回执不一致");
        }
        setBatch(result);
        if (result.status === "RUNNING" || result.steps.some(step => step.status === "QUEUED" || step.status === "DISPATCHED")) {
          timer = window.setTimeout(() => void read(), 1500);
        }
      } catch { if (!controller.signal.aborted) setError("批次状态读取失败，请重试。"); }
    };
    void read();
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [path, batchId, reload]);
  const next = batch?.status === "READY" && batch.steps.find(step => step.status === "WAITING");
  return <div className="maintenance-batch-form">
    {error && <p role="alert">{error}</p>}
    {!batch && !error && <p role="status">正在读取批次</p>}
    {batch && <>
      <h2>{labels[kind]}批次</h2>
      <p role="status">{batchStates[batch.status]}</p>
      <ol aria-label="执行进度" className="maintenance-batch-steps">{batch.steps.map(step =>
        <li key={step.position}>
          <strong>{targetLabel(nodes, step)}</strong>
          <span>{step.status === "UNKNOWN" && step.reviewed ? "结果未知，已核查并解除占用" : states[step.status]}</span>
          {step.taskId && <details><summary>任务编号</summary><code>{step.taskId}</code></details>}
        </li>)}</ol>
      {batch.status === "PAUSED" && <p>{batch.steps.some(step => step.reviewed)
        ? "请按核查结果关闭原批次，再为仍需发布的目标创建新批次。"
        : "核对该台的发布结果后再安排后续任务。"}</p>}
      {next && !error && !confirmClose && <BatchAction key={next.position} csrfToken={csrfToken} label="确认发布下一台"
        run={async (headers, windowId, signal) => {
          await request(path + "/steps/" + next.position, { method: "POST", headers, signal,
            body: JSON.stringify({ entryNodeId: next.entryNodeId, windowId }) });
          if (!signal.aborted) {
            setBatch(undefined);
            refresh(value => value + 1);
          }
        }} />}
    </>}
    {batch && !error && batch.status !== "CLOSED" && batch.status !== "SUCCEEDED" &&
      (confirmClose ? <section aria-label="确认关闭">
        <p>关闭后停止提交剩余服务器，已提交的任务继续收尾。</p>
        <BatchAction csrfToken={csrfToken} label="确认关闭批次" run={async (headers, windowId, signal) => {
          const result = await request<{ batchId: string }>(path + "/close", { method: "POST", headers, signal,
            body: JSON.stringify({ windowId }) });
          if (result.batchId !== batchId) throw new Error("关闭回执不一致，请刷新确认");
          if (!signal.aborted) {
            setConfirmClose(false);
            setBatch(undefined);
            refresh(value => value + 1);
          }
        }} />
        <button className="center-button" type="button" onClick={() => setConfirmClose(false)}>取消关闭</button>
      </section> : <button className="center-button" type="button" onClick={() => setConfirmClose(true)}>关闭批次</button>)}
    <button className="center-button" type="button" onClick={() => refresh(value => value + 1)}>刷新批次状态</button>
  </div>;
}

function BatchAction({ csrfToken, label, disabled, run }: {
  csrfToken: string; label: string; disabled?: boolean;
  run: (headers: Record<string, string>, windowId: string, signal: AbortSignal) => Promise<void>;
}) {
  const [busy, setBusy] = useState(false);
  const [unlock, setUnlock] = useState(false);
  const [password, setPassword] = useState("");
  const [error, setError] = useState("");
  const pending = useRef<AbortController>();
  useEffect(() => () => pending.current?.abort(), []);
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (disabled || pending.current) return;
    const access = maintenanceWindowSession(csrfToken);
    if (!access.proof && !unlock) { setUnlock(true); return; }
    const controller = new AbortController();
    pending.current = controller;
    setBusy(true);
    setError("");
    setPassword("");
    try {
      if (password) access.proof = await maintenanceWindowApi.unlock(access.windowId, password, csrfToken, controller.signal);
      if (controller.signal.aborted || !access.proof) return;
      setUnlock(false);
      await run({ "X-CSRF-Token": csrfToken, "X-Unlock-Token": access.proof }, access.windowId, controller.signal);
    } catch (failure) {
      if (controller.signal.aborted) return;
      if ((failure as { code?: string })?.code === "UNLOCK_DENIED") { access.proof = null; setUnlock(true); }
      setError(failure instanceof Error ? failure.message : "请求失败，请核对批次状态后重试。");
    } finally {
      pending.current = undefined;
      if (!controller.signal.aborted) setBusy(false);
    }
  }
  return <form className="maintenance-relations-controls" onSubmit={event => void submit(event)}>
    {unlock && <label className="center-node-select">二级密码<input type="password" autoComplete="current-password"
      value={password} onChange={event => setPassword(event.target.value)} required /></label>}
    <button className="center-button center-button--primary" type="submit"
      disabled={disabled || busy}>{busy ? "正在提交" : label}</button>
    {error && <p role="alert">{error}</p>}
  </form>;
}
