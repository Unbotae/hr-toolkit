import { useEffect, useState } from "react";
import { centerApi, type CenterNode } from "./centerClient";
import { nodePage } from "./scope";
import type { ExecutionRecordPage } from "../../api/client";
function NodeRecords({ node, keyword }: { node: CenterNode; keyword: string }) {
  const [page, setPage] = useState(1),
    [result, setResult] = useState<ExecutionRecordPage | null>(null),
    [error, setError] = useState("");
  useEffect(() => {
    let stale = false;
    setResult(null);
    setError("");
    centerApi
      .records(
        node.id,
        new URLSearchParams({ keyword, page: String(page), pageSize: "25" }),
      )
      .then(
        (v) => {
          if (!stale) setResult(v);
        },
        (e) => {
          if (!stale) setError(e.message);
        },
      );
    return () => {
      stale = true;
    };
  }, [node.id, page, keyword]);
  return (
    <section className="center-records">
      <header>
        <h2>{node.name}</h2>
        <a href={nodePage(node.id, "records")}>打开节点执行记录</a>
      </header>
      {error ? (
        <p role="alert">{error}</p>
      ) : !result ? (
        <p>正在读取记录</p>
      ) : (
        <>
          <p>共 {result.total} 条</p>
          {result.records.map((r) => (
            <div key={r.id}>
              <time>{new Date(r.startedAt).toLocaleString()}</time>
              <a
                href={nodePage(
                  node.id,
                  "records?record=" + encodeURIComponent(r.id),
                )}
              >
                {r.operation}
              </a>
              <span>{r.target}</span>
              <strong>
                {r.result === "SUCCEEDED"
                  ? "成功"
                  : r.result === "FAILED"
                    ? "失败"
                    : "中断"}
              </strong>
            </div>
          ))}
          {result.total > 25 && (
            <footer>
              <button
                disabled={page <= 1}
                onClick={() => setPage((v) => v - 1)}
              >
                上一页
              </button>
              <span>第 {page} 页</span>
              <button
                disabled={page * 25 >= result.total}
                onClick={() => setPage((v) => v + 1)}
              >
                下一页
              </button>
            </footer>
          )}
        </>
      )}
    </section>
  );
}
export function CenterRecords({ nodes }: { nodes: CenterNode[] }) {
  const [selected, setSelected] = useState(""),
    [key, setKey] = useState(""),
    [query, setQuery] = useState(""),
    [revision, setRevision] = useState(0);
  return (
    <>
      <h1>执行记录</h1>
      <form
        className="center-toolbar"
        onSubmit={(e) => {
          e.preventDefault();
          setQuery(key.trim());
          setRevision((x) => x + 1);
        }}
      >
        <label>
          系统
          <select
            value={selected}
            onChange={(e) => setSelected(e.target.value)}
          >
            <option value="">全部系统</option>
            {nodes
              .filter((n) => n.registered)
              .map((n) => (
                <option key={n.id} value={n.id}>
                  {n.name}
                </option>
              ))}
          </select>
        </label>
        <label>
          关键字
          <input value={key} onChange={(e) => setKey(e.target.value)} />
        </label>
        <button>查询</button>
      </form>
      {nodes
        .filter((n) => n.registered && (!selected || selected === n.id))
        .map((n) => (
          <NodeRecords key={n.id + "-" + revision} node={n} keyword={query} />
        ))}
      {!nodes.some((n) => n.registered) && <p>尚无已登记的系统</p>}
    </>
  );
}
