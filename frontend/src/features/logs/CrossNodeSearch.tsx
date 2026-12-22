import { DownloadButton } from "../../components/DownloadButton";
import { useEffect, useRef, useState } from "react";
import {
  CircleStop,
  Download,
  ExternalLink,
  Search,
  Trash2,
} from "lucide-react";
import {
  type LogSearchHit,
  type LogSearchRequest,
  type LogSearchView,
} from "../../api/client";
import { logConnectionEndpoint, type LogNode, type LogReadClient } from "./centerLogClient";

type Props = {
  initialScope?: string;
  nodes: LogNode[];
  client: (id: string) => LogReadClient;
  csrfToken: string;
  onOpen: (node: LogNode, hit: LogSearchHit) => void;
};
type Source = { node: LogNode; types: string[]; error: string };
type Progress = { node: LogNode; view?: LogSearchView; message: string };
type Running = {
  cancelled: boolean;
  jobs: Map<string, string>;
  stops: Map<string, Promise<LogSearchView>>;
};
function dateToday() {
  const d = new Date();
  return [
    d.getFullYear(),
    String(d.getMonth() + 1).padStart(2, "0"),
    String(d.getDate()).padStart(2, "0"),
  ].join("-");
}
const message = (e: unknown) => (e instanceof Error ? e.message : "请求失败");
const running = (view: LogSearchView) =>
  view.state === "RUNNING" || view.state === "STOPPING";
async function download(api: LogReadClient, hit: LogSearchHit) {
  const url = URL.createObjectURL(await api.downloadHistoryLog(hit.fileId));
  try {
    const a = document.createElement("a");
    a.href = url;
    a.download = hit.fileName;
    a.click();
  } finally {
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
}

export function CrossNodeSearch({ initialScope = "", nodes, client, csrfToken, onOpen }: Props) {
  const [sources, setSources] = useState<Source[]>([]);
  const [request, setRequest] = useState<LogSearchRequest>(() => ({
    keyword: "",
    type: "error",
    dateFrom: dateToday(),
    dateTo: dateToday(),
    caseSensitive: false,
    exact: false,
  }));
  const [selected, setSelected] = useState(initialScope);
  const [progress, setProgress] = useState<Progress[]>([]);
  const [active, setActive] = useState(false);
  const [error, setError] = useState("");
  const owner = useRef<Running | null>(null);
  const [loading, setLoading] = useState(true);
  const stopOne = (batch: Running, nodeId: string, jobId: string) => {
    let pending = batch.stops.get(nodeId);
    if (!pending) {
      pending = client(nodeId).stopLogSearch(jobId, csrfToken);
      batch.stops.set(nodeId, pending);
    }
    return pending;
  };
  useEffect(() => {
    let open = true;
    setLoading(true);
    Promise.all(
      nodes.map(async (node): Promise<Source> => {
        if (!node.available) return { node, types: [], error: node.reason };
        try {
          const { files } = await client(node.id).historyLogFiles();
          return {
            node,
            types: [...new Set(files.map((f) => f.type))],
            error: "",
          };
        } catch (e) {
          return { node, types: [], error: message(e) };
        }
      }),
    ).then((list) => {
      if (!open) return;
      setSources(list);
      setLoading(false);
    });
    return () => {
      open = false;
    };
  }, [nodes, client]);
  useEffect(
    () => () => {
      const previous = owner.current;
      owner.current = null;
      if (previous) {
        previous.cancelled = true;
        previous.jobs.forEach(
          (job, id) => void stopOne(previous, id, job).catch(() => undefined),
        );
      }
    },
    [client, csrfToken],
  );
  const visible = sources.filter((s) => !selected || s.node.id === selected);
  const types = [...new Set(visible.flatMap((s) => s.types))].sort();
  useEffect(() => {
    if (loading) return;
    const available = sources.filter((s) => !selected || s.node.id === selected).flatMap((s) => s.types).sort();
    setRequest((current) => {
      const type = available.includes(current.type) ? current.type : available[0] || "";
      return type === current.type ? current : { ...current, type };
    });
  }, [sources, selected, loading]);
  const change = <K extends keyof LogSearchRequest>(
    k: K,
    v: LogSearchRequest[K],
  ) => setRequest((r) => ({ ...r, [k]: v }));
  const update = (batch: Running, id: string, next: Partial<Progress>) => {
    if (owner.current === batch)
      setProgress((rows) =>
        rows.map((row) => (row.node.id === id ? { ...row, ...next } : row)),
      );
  };
  const run = async (batch: Running, s: Source, query: LogSearchRequest) => {
    const id = s.node.id;
    if (s.error || !s.types.includes(query.type)) {
      update(batch, id, { message: s.error || "该系统没有此类型的日志" });
      return;
    }
    let taskId = "";
    try {
      const api = client(id);
      let view = await api.startLogSearch(query, csrfToken);
      taskId = view.id;
      batch.jobs.set(id, taskId);
      update(batch, id, { view, message: "" });
      while (running(view)) {
        if (batch.cancelled) {
          try {
            view = await stopOne(batch, id, taskId);
          } catch (e) {
            update(batch, id, { message: "停止请求未确认：" + message(e) });
            return;
          }
          if (owner.current !== batch) return;
          update(batch, id, {
            view,
            message: running(view) ? "正在停止" : view.error || "",
          });
          if (!running(view)) break;
        }
        await new Promise((resolve) => setTimeout(resolve, 350));
        if (owner.current !== batch) return;
        view = await api.logSearchView(taskId);
        update(batch, id, {
          view,
          message:
            running(view) && batch.cancelled ? "正在停止" : view.error || "",
        });
      }
    } catch (e) {
      let detail = "";
      if (taskId) {
        try {
          await stopOne(batch, id, taskId);
        } catch (stopError) {
          detail = "停止请求未确认：" + message(stopError);
        }
      }
      update(batch, id, {
        message: [message(e), detail].filter(Boolean).join("；"),
      });
    } finally {
      batch.jobs.delete(id);
    }
  };
  const start = async () => {
    if (owner.current || loading) return;
    const query = { ...request, keyword: request.keyword.trim() };
    if (
      !query.keyword ||
      query.keyword.length > 200 ||
      !query.type ||
      !query.dateFrom ||
      !query.dateTo ||
      query.dateTo < query.dateFrom ||
      (Date.parse(query.dateTo) - Date.parse(query.dateFrom)) / 86400000 > 366
    ) {
      setError("请选择日志类型、有效日期范围和不超过 200 字的关键字");
      return;
    }
    const batch: Running = {
      cancelled: false,
      jobs: new Map(),
      stops: new Map(),
    };
    owner.current = batch;
    setError("");
    setActive(true);
    setProgress(visible.map((s) => ({ node: s.node, message: "正在检索" })));
    await Promise.all(visible.map((s) => run(batch, s, query)));
    if (owner.current === batch) {
      owner.current = null;
      setActive(false);
    }
  };
  const stop = async () => {
    const batch = owner.current;
    if (!batch || batch.cancelled) return;
    batch.cancelled = true;
    await Promise.all(
      [...batch.jobs].map(async ([id, job]) => {
        try {
          const view = await stopOne(batch, id, job);
          if (batch.jobs.has(id))
            update(batch, id, {
              view,
              message: running(view) ? "正在停止" : view.error || "",
            });
        } catch (e) {
          update(batch, id, { message: "停止请求未确认：" + message(e) });
        }
      }),
    );
  };
  return (
    <div className="log-search-workbench center-log-search">
      <form
        className="search-filterbar"
        onSubmit={(e) => {
          e.preventDefault();
          void start();
        }}
      >
        <label>
          检索范围
          <select
            aria-label="检索范围"
            value={selected}
            disabled={active}
            onChange={(e) => {
              const id = e.target.value;
              setSelected(id);
            }}
          >
            <option value="">全部系统</option>
            {nodes.map((n) => (
              <option key={n.id} value={n.id}>
                {n.name}
              </option>
            ))}
          </select>
        </label>
        <label>
          日志类型
          <select
            aria-label="检索日志类型"
            disabled={active}
            value={request.type}
            onChange={(e) => change("type", e.target.value)}
          >
            {types.map((t) => (
              <option key={t}>{t}</option>
            ))}
          </select>
        </label>
        <label>
          开始日期
          <input
            type="date"
            value={request.dateFrom}
            disabled={active}
            onChange={(e) => change("dateFrom", e.target.value)}
          />
        </label>
        <label>
          结束日期
          <input
            type="date"
            value={request.dateTo}
            disabled={active}
            onChange={(e) => change("dateTo", e.target.value)}
          />
        </label>
        <label className="search-keyword">
          <span>关键字</span>
          <div>
            <Search size={15} />
            <input
              aria-label="检索关键字"
              disabled={active}
              value={request.keyword}
              maxLength={200}
              onChange={(e) => change("keyword", e.target.value)}
            />
          </div>
        </label>
        <label className="search-check">
          <input
            type="checkbox"
            checked={request.caseSensitive}
            disabled={active}
            onChange={(e) => change("caseSensitive", e.target.checked)}
          />
          区分大小写
        </label>
        <label className="search-check">
          <input
            type="checkbox"
            checked={request.exact}
            disabled={active}
            onChange={(e) => change("exact", e.target.checked)}
          />
          整行匹配
        </label>
        <div className="search-actions">
          <button
            className="is-primary"
            disabled={
              active || loading || !types.length || !request.keyword.trim()
            }
          >
            <Search size={15} />
            检索
          </button>
          <button type="button" disabled={!active} onClick={() => void stop()}>
            <CircleStop size={15} />
            停止
          </button>
          <button
            type="button"
            disabled={active}
            onClick={() => {
              setProgress([]);
              setError("");
              setRequest((r) => ({
                ...r,
                keyword: "",
                caseSensitive: false,
                exact: false,
              }));
            }}
          >
            <Trash2 size={15} />
            清空
          </button>
        </div>
      </form>
      {error && (
        <div role="alert" className="log-error">
          {error}
        </div>
      )}
      <header className="search-results-header">
        <strong>检索结果</strong>
        <span>
          {loading
            ? "正在读取节点日志类型"
            : progress.length
              ? progress.reduce(
                  (n, r) => n + (r.view?.matches.length || 0),
                  0,
                ) + " 条命中"
              : "尚未检索"}
        </span>
      </header>
      <div className="search-result-list">
        {!progress.length &&
          visible
            .filter((s) => s.error)
            .map((s) => (
              <p key={s.node.id}>
                {s.node.name} · {s.error}
              </p>
            ))}
        {progress.map(({ node, view, message: detail }) => (
          <section key={node.id} aria-label={node.name + "检索结果"}>
            <h3>
              {node.name} <small>{logConnectionEndpoint(node.address)}</small>
            </h3>
            <p>
              {detail ||
                (view
                  ? running(view)
                    ? "正在检索"
                    : view.state === "STOPPED"
                      ? "已停止"
                      : view.state === "FAILED"
                        ? "检索失败"
                        : "检索完成"
                  : "正在检索")}{" "}
              {view &&
                ` · ${view.scannedFiles}/${view.totalFiles} 个文件 · ${view.matches.length} 条命中${view.truncated ? "（达到节点上限）" : ""}`}
            </p>
            {view?.matches.map((hit) => (
              <article
                className="search-result-row"
                key={JSON.stringify([node.id, hit.fileId, hit.offset])}
              >
                <div className="search-result-meta">
                  <strong>{hit.fileName}</strong>
                  <span>{hit.timestamp || hit.logDate}</span>
                  <span>第 {hit.lineNumber} 行</span>
                </div>
                <div className="search-result-context">
                  {hit.before && (
                    <code className="is-context">{hit.before}</code>
                  )}
                  <code className="is-hit">{hit.line}</code>
                  {hit.after && <code className="is-context">{hit.after}</code>}
                </div>
                <div className="search-result-actions">
                  <button onClick={() => onOpen(node, hit)}>
                    <ExternalLink size={14} />
                    打开上下文
                  </button>
                  <DownloadButton
                    onClick={() =>
                      download(client(node.id), hit).catch((e) =>
                        setError(message(e)),
                      )
                    }
                  >
                    <Download size={14} />
                    下载文件
                  </DownloadButton>
                </div>
              </article>
            ))}
          </section>
        ))}
      </div>
    </div>
  );
}
