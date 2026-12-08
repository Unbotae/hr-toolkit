import PackageCatalina from "./PackageCatalina";
import { useCallback, useEffect, useRef, useState } from "react";
import { browserWindowId } from "../../app/unlockSession";
import { browserScope } from "../center/scope";
import { jsonHeaders, packageRequest, requestId } from "./packageRequests";
import "./centerPackages.css";

type Server = {
  nodeId: string;
  name: string;
  ip: string;
  middleware?: string;
  ready?: boolean;
  frontend?: boolean;
  war?: boolean;
  error?: string;
};
type Row = {
  applicationName?: string;
  id: string;
  nodeId: string;
  nodeName: string;
  ip: string;
  kind: string;
  operation: string;
  packageName?: string;
  version?: string;
  sha256?: string;
  status: string;
  message?: string;
  warning?: string;
  startedAt: string;
  finishedAt?: string;
  batchId?: string;
  current?: boolean;
  unverified?: boolean;
};
type Journal = { nodes: Server[]; records: Row[] };
type Target = {
  nodeId: string;
  name: string;
  ip: string;
  attempts: {
    id: string;
    command: string;
    status: string;
    message?: string;
    submissionPossible?: boolean;
    transferredBytes?: number | null;
    forwarding?: boolean;
    nodeStage?: string;
    warning?: string;
    startedAt: string;
  }[];
};
type Batch = {
  id: string;
  kind: string;
  name: string;
  sha256?: string;
  state: string;
  createdAt: string;
  cleanedAt?: string;
  index: number;
  size?: number;
  targets: Target[];
};
type Props = {
  page: "batch" | "upgrades";
  nodes: Array<{
    id?: string;
    nodeId?: string;
    name?: string;
    address?: string;
    ip?: string;
  }>;
  csrfToken?: string;
};
const root = "api/center/packages/";
const labels: Record<string, string> = {
  READY: "待开始",
  UPLOAD: "待上传",
  RUNNING: "执行中",
  CHECK: "待核对",
  FAILED: "失败",
  CONFIRM: "等待确认下一台",
  RECOVERED: "已回退，待重试",
  DONE: "已完成",
  ENDED: "已结束",
  SUCCEEDED: "成功",
  SUCCESS: "成功",
  NOT_ADMITTED: "未执行",
  PENDING: "待受理",
  INTERRUPTED: "已中断",
  START: "开始升级",
  NEXT: "确认并执行下一台",
  RESUME: "核对并继续当前台",
  ROLLBACK: "回退升级前版本",
  RESTART: "重启当前 WAR",
  RETRY: "重试原包",
  END: "结束批次",
  CLEAN: "清理批次上传包",
  FRONTEND: "前端 ZIP",
  WAR: "后端 WAR",
  INTERFACE: "接口 JAR",
  INJECT: "WAR 配置注入",
  UPGRADE: "升级",
  DEPLOY: "部署",
};
const label = (s: string) => labels[s] || s;
function byteSize(value: number) {
  if (value < 1024) return value + " B";
  if (value < 1048576) return (value / 1024).toLocaleString("zh-CN", { maximumFractionDigits: 1 }) + " KiB";
  return (value / 1048576).toLocaleString("zh-CN", { maximumFractionDigits: 1 }) + " MiB";
}
function TransferProgress({ attempt, total, node }: { attempt: Target["attempts"][number]; total?: number; node: string }) {
  const bytes = attempt.transferredBytes;
  if (bytes == null || !total) return null;
  const percent = Math.floor(bytes * 100 / total);
  const running = attempt.forwarding && bytes < total;
  const label = running ? "正在转发" : attempt.forwarding ? "等待程序包确认" : "节点已接收";
  return <div className="pkg-transfer" title={bytes.toLocaleString("zh-CN") + " / " + total.toLocaleString("zh-CN") + " 字节"}>
    <span>{label}　{byteSize(bytes)} / {byteSize(total)} · {percent}%</span>
    {running && <progress aria-label={"转发到" + node} value={bytes} max={total} />}
  </div>;
}
const when = (s?: string) => (s ? new Date(s).toLocaleString() : "—");
const message = (e: unknown) => (e instanceof Error ? e.message : "请求失败");
function controls(b: Batch) {
  switch (b.state) {
    case "READY":
      return ["START", "END"];
    case "UPLOAD":
      return ["END"];
    case "CONFIRM":
      return ["NEXT", "END"];
    case "FAILED":
      return [
        ...(b.kind === "WAR" ? ["RESTART"] : []),
        "ROLLBACK",
        "RETRY",
        "END",
      ];
    case "RECOVERED":
      return ["RETRY", "END"];
    case "CHECK":
      return [
        "RESUME",
        ...(b.targets[b.index].attempts.slice(-1)[0]?.submissionPossible
          ? []
          : ["END"]),
      ];
    case "DONE":
    case "ENDED":
      return b.sha256 && !b.cleanedAt ? ["CLEAN"] : [];
    case "RUNNING":
      return [];
    default:
      return [];
  }
}
export default function CenterPackagesPage({
  page,
  nodes,
  csrfToken = "",
}: Props) {
  const [data, setData] = useState<Journal>({ nodes: [], records: [] }),
    [list, setList] = useState<Batch[]>([]);
  const [selection, setSelection] = useState(""),
    [kind, setKind] = useState("FRONTEND"),
    [order, setOrder] = useState<string[]>([]);
  const [file, setFile] = useState<File | null>(null),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [filter, setFilter] = useState(() => browserScope().nodeId || ""),
    [detail, setDetail] = useState<Row | null>(null);
  const [auth, setAuth] = useState<{ batch: Batch; command: string } | null>(
      null,
    ),
    [password, setPassword] = useState("");
  const refreshVersion = useRef(0);
  const reload = useCallback(async () => {
    const version = ++refreshVersion.current;
    const [latest, batches] = await Promise.all([
      packageRequest<Journal>(root + "history"),
      packageRequest<Batch[]>(root + "batches"),
    ]);
    if (version !== refreshVersion.current) return;
    setData(latest);
    setList(batches);
  }, []);
  useEffect(() => {
    let active = true,
      timer: ReturnType<typeof setTimeout>;
    const poll = async () => {
      try {
        if (active) await reload();
      } catch (e) {
        if (active) setError(message(e));
      }
      if (active) timer = setTimeout(() => void poll(), 4000);
    };
    void poll();
    return () => {
      active = false;
      ++refreshVersion.current;
      clearTimeout(timer);
    };
  }, [reload]);
  const servers: Server[] = data.nodes.length
    ? data.nodes
    : nodes.map((n) => ({
        nodeId: n.id || n.nodeId || "",
        name: n.name || "",
        ip: n.ip || n.address || "",
      }));
  const batch = list.find((b) => b.id === selection) || list[0];
  const openBatch = list.find(
    (b) => b.kind === kind && !["DONE", "ENDED"].includes(b.state),
  );
  const rows = data.records.filter((r) => !filter || r.nodeId === filter);
  const reason = (n: Server) =>
    n.error ||
    (kind === "WAR" && n.middleware && n.middleware.toUpperCase() !== "TOMCAT"
      ? "仅支持 Tomcat"
      : !(kind === "WAR" ? n.war : n.frontend)
        ? "模块尚未验证"
        : "");
  async function create() {
    if (!file || !order.length) return;
    setBusy(true);
    setError("");
    const id = requestId();
    try {
      await packageRequest(root + "batches", {
        method: "POST",
        headers: jsonHeaders(csrfToken),
        body: JSON.stringify({
          id,
          kind,
          name: file.name,
          size: file.size,
          nodes: order,
        }),
      });
      setSelection(id);
      await upload(id, file);
      setFile(null);
      setOrder([]);
      await reload();
    } catch (e) {
      setError(message(e));
      await reload().catch(() => undefined);
    } finally {
      setBusy(false);
    }
  }
  async function upload(id: string, input: File) {
    await packageRequest(root + "batches/" + id + "/file", {
      method: "PUT",
      headers: {
        "Content-Type": "application/octet-stream",
        "X-CSRF-Token": csrfToken,
      },
      body: input,
    });
  }
  async function action(b: Batch, command: string, pwd?: string) {
    const target = b.targets[b.index + (command === "NEXT" ? 1 : 0)];
    if (!target) return;
    setBusy(true);
    setError("");
    try {
      await packageRequest(root + "batches/" + b.id + "/action", {
        method: "POST",
        headers: jsonHeaders(csrfToken),
        body: JSON.stringify({
          command,
          nodeId: target.nodeId,
          windowId: browserWindowId(),
          requestId: requestId(),
          password: pwd,
        }),
      });
      setAuth(null);
      setPassword("");
      await reload();
    } catch (e) {
      if (message(e) === "BATCH_UNLOCK_REQUIRED") {
        setAuth({ batch: b, command });
        setPassword("");
      } else setError(message(e));
    } finally {
      setBusy(false);
    }
  }
  return (
    <main className="center-packages">
      <header>
        <h1>{page === "batch" ? "批量程序包升级" : "程序包升级记录"}</h1>
        <button
          onClick={() => void reload().catch((e) => setError(message(e)))}
        >
          刷新
        </button>
      </header>
      {error && <p role="alert">{error}</p>}
      {page === "batch" ? (
        <>
          <section>
            <h2>新建批次</h2>
            <div className="pkg-fields">
              <label>
                包类型
                <select
                  value={kind}
                  onChange={(e) => {
                    setKind(e.target.value);
                    setOrder([]);
                    setFile(null);
                  }}
                >
                  <option value="FRONTEND">前端 ZIP</option>
                  <option value="WAR">后端 WAR</option>
                </select>
              </label>
              <label>
                程序包
                <input
                  key={kind}
                  type="file"
                  accept={kind === "WAR" ? ".war" : ".zip"}
                  onChange={(e) => setFile(e.target.files?.[0] || null)}
                />
              </label>
            </div>
            <table>
              <thead>
                <tr>
                  <th>次序</th>
                  <th>系统</th>
                  <th>节点连接地址</th>
                  <th>中间件</th>
                  <th>状态</th>
                </tr>
              </thead>
              <tbody>
                {servers.map((n) => (
                  <tr key={n.nodeId}>
                    <td>
                      <input
                        aria-label={n.name}
                        type="checkbox"
                        checked={order.includes(n.nodeId)}
                        disabled={!!reason(n) || busy}
                        onChange={(e) =>
                          setOrder(
                            e.target.checked
                              ? [...order, n.nodeId]
                              : order.filter((id) => id !== n.nodeId),
                          )
                        }
                      />
                      {order.includes(n.nodeId) &&
                        " " + (order.indexOf(n.nodeId) + 1)}
                    </td>
                    <td>{n.name}</td>
                    <td>{n.ip || "未记录"}</td>
                    <td>{n.middleware || "—"}</td>
                    <td>{reason(n) || "可选"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            {!servers.length && <p>暂无已登记服务器</p>}
            {openBatch && (
              <p>
                同类型批次仍在处理{" "}
                <button onClick={() => setSelection(openBatch.id)}>
                  {openBatch.name} · {label(openBatch.state)}
                </button>
              </p>
            )}
            <button
              className="pkg-primary"
              disabled={
                busy ||
                !!openBatch ||
                !file ||
                !order.length ||
                order.some(
                  (id) => !servers.find((n) => n.nodeId === id && !reason(n)),
                )
              }
              onClick={() => void create()}
            >
              创建批次
            </button>
          </section>
          {batch && (
            <section>
              <header>
                <h2>批次执行</h2>
                <select
                  aria-label="选择批次"
                  value={batch.id}
                  onChange={(e) => setSelection(e.target.value)}
                >
                  {list.map((b) => (
                    <option key={b.id} value={b.id}>
                      {b.name} · {when(b.createdAt)}
                    </option>
                  ))}
                </select>
              </header>
              <p>
                <strong>{batch.name}</strong>　{label(batch.state)}
                {batch.cleanedAt && (
                  <span>　上传包已清理 · {when(batch.cleanedAt)}</span>
                )}
              </p>
              {batch.state === "UPLOAD" && (
                <label>
                  重新上传同一文件{" "}
                  <input
                    type="file"
                    disabled={busy}
                    onChange={async (e) => {
                      const f = e.target.files?.[0];
                      if (!f) return;
                      setBusy(true);
                      try {
                        if (f.name !== batch.name)
                          throw Error("请选择本批次的原文件");
                        await upload(batch.id, f);
                        await reload();
                      } catch (fault) {
                        setError(message(fault));
                      } finally {
                        setBusy(false);
                      }
                    }}
                  />
                </label>
              )}
              <ol>
                {batch.targets.map((t) => (
                  <li key={t.nodeId}>
                    <strong>
                      {t.name}　连接地址：{t.ip || "未记录"}
                    </strong>
                    {!t.attempts.length
                      ? "　未执行"
                      : t.attempts.map((a) => (
                          <div key={a.id}>
                            {label(a.command)} · {label(a.status)}　
                            {when(a.startedAt)}　{a.message}
                            <TransferProgress attempt={a} total={batch.size} node={t.name} />
                            {a.nodeStage && a.status === "RUNNING" && <small>节点执行 · {a.nodeStage}</small>}
                            {a.warning && (
                              <small className="pkg-yellow">{a.warning}</small>
                            )}
                            {batch.kind === "WAR" &&
                              ["FAILED", "INTERRUPTED"].includes(a.status) && (
                                <button
                                  onClick={() => {
                                    const row = data.records.find(
                                      (r) =>
                                        r.nodeId === t.nodeId && r.id === a.id,
                                    ) || {
                                      id: a.id,
                                      nodeId: t.nodeId,
                                      nodeName: t.name,
                                      ip: t.ip,
                                      kind: batch.kind,
                                      operation: a.command,
                                      packageName: batch.name,
                                      status: a.status,
                                      message: a.message,
                                      startedAt: a.startedAt,
                                      batchId: batch.id,
                                    };
                                    setDetail(row);
                                  }}
                                >
                                  查看此台启动日志
                                </button>
                              )}
                          </div>
                        ))}
                  </li>
                ))}
              </ol>
              {batch.state === "FAILED" &&
                batch.kind === "WAR" &&
                batch.targets[batch.index].attempts
                  .filter((a) => ["FAILED", "INTERRUPTED"].includes(a.status))
                  .slice(-1)
                  .map((a) => (
                    <PackageCatalina
                      key={a.id}
                      recordId={a.id}
                      nodeId={batch.targets[batch.index].nodeId}
                    />
                  ))}
              <div className="pkg-fields">
                {controls(batch).map((cmd) => (
                  <button
                    key={cmd}
                    disabled={busy}
                    onClick={() => {
                      if (
                        (cmd !== "END" ||
                          window.confirm("结束此批次并保留各台结果？")) &&
                        (cmd !== "CLEAN" ||
                          window.confirm(
                            "清理主控保存的本批上传文件？节点版本与执行记录将保留。",
                          ))
                      )
                        void action(batch, cmd);
                    }}
                  >
                    {label(cmd)}
                  </button>
                ))}
              </div>
            </section>
          )}
        </>
      ) : (
        <section>
          <header>
            <label>
              系统{" "}
              <select
                value={filter}
                onChange={(e) => setFilter(e.target.value)}
              >
                <option value="">全部机器</option>
                {servers.map((n) => (
                  <option key={n.nodeId} value={n.nodeId}>
                    {n.name} · 连接地址：{n.ip || "未记录"}
                  </option>
                ))}
              </select>
            </label>
            <span>{rows.length} 条记录</span>
          </header>
          {servers
            .filter((n) => n.error && (!filter || filter === n.nodeId))
            .map((n) => (
              <p key={n.nodeId}>{n.name} 当前离线，显示上次读取的记录。</p>
            ))}
          {rows.length ? (
            <table>
              <thead>
                <tr>
                  {["时间", "系统 / 连接地址", "包", "来源", "操作", "结果"].map(
                    (t) => (
                      <th key={t}>{t}</th>
                    ),
                  )}
                </tr>
              </thead>
              <tbody>
                {rows.map((r) => (
                  <tr key={r.nodeId + r.id}>
                    <td>{when(r.startedAt)}</td>
                    <td>
                      {r.nodeName}{" "}
                      {r.applicationName && r.applicationName !== r.nodeName
                        ? "· " + r.applicationName
                        : ""}
                      <br />
                      {r.ip || "未记录"}
                    </td>
                    <td>
                      <button
                        onClick={() => {
                          setDetail(r);
                        }}
                      >
                        {r.packageName || r.version || label(r.kind)}
                      </button>
                      {r.current && (
                        <span className="pkg-yellow">当前使用</span>
                      )}
                      {r.unverified && (
                        <span className="pkg-red">此包未通过验证</span>
                      )}
                    </td>
                    <td>
                      {r.batchId ? "中控统一升级" : "本服务器升级"}
                    </td>
                    <td>{label(r.operation)}</td>
                    <td>
                      {label(r.status)}
                      {r.warning && (
                        <small className="pkg-yellow">{r.warning}</small>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          ) : (
            <p>暂无升级记录</p>
          )}
        </section>
      )}
      {auth && (
        <dialog open>
          <form
            onSubmit={(e) => {
              e.preventDefault();
              void action(auth.batch, auth.command, password);
            }}
          >
            <h2>批次二级校验</h2>
            <label>
              二级密码
              <input
                autoFocus
                type="password"
                autoComplete="current-password"
                value={password}
                onChange={(e) => setPassword(e.target.value)}
              />
            </label>
            <button disabled={busy || !password}>验证并继续</button>
            <button
              type="button"
              onClick={() => {
                setAuth(null);
                setPassword("");
              }}
            >
              取消
            </button>
            {error && <p role="alert">{error}</p>}
          </form>
        </dialog>
      )}
      {detail && (
        <dialog open>
          <header>
            <h2>升级记录详情</h2>
            <button
              onClick={() => {
                setDetail(null);
              }}
            >
              关闭
            </button>
          </header>
          <p>
            {detail.nodeName}　{detail.applicationName}　连接地址：{detail.ip || "未记录"}　
            {when(detail.startedAt)}
          </p>
          <p>
            {detail.packageName}　{label(detail.operation)}　
            {label(detail.status)}
          </p>
          <p>{detail.message}</p>
          {detail.warning && <p className="pkg-yellow">{detail.warning}</p>}
          <p>SHA-256　{detail.sha256 || "—"}</p>
          <p>{detail.batchId ? "中控统一升级 · 批次 " + detail.batchId : "本服务器升级"}</p>
          {detail.kind === "WAR" &&
            ["FAILED", "INTERRUPTED"].includes(detail.status) && (
              <PackageCatalina nodeId={detail.nodeId} recordId={detail.id} />
            )}
        </dialog>
      )}
    </main>
  );
}
