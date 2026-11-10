import {useEffect, useMemo, useRef, useState, Fragment, type ReactNode, type KeyboardEvent} from "react";
import {Play, Square, Search, Database, ChevronRight, ChevronDown, ChevronsDownUp, ChevronsUpDown, CircleAlert, X} from "lucide-react";
import {api, type SqlDebugNode, type SqlDebugRow, type SqlDebugView} from "../api/client";
import "./sql-debug.css";
import "./sql-debug-inline.css";
import {SqlDebugInspector, capturedErrors} from "./SqlDebugInspector";

type DisplayNode = Omit<SqlDebugNode, "count"> & {count: number | null};
const observed = (value: string) => value.trim() ? value : "未采集";
const kindLabels = new Map([
  ["ENTRY", "入口"], ["METHOD", "过程或函数"], ["SQL", "内部SQL"], ["DYNAMIC SQL", "动态SQL"],
]);
const kindLabel = (kind: string) => kindLabels.get(kind) ?? kind;
const nodeText = (node: DisplayNode) => [node.name, node.kind, kindLabel(node.kind), node.sql, node.parameters,
  node.returnValue, node.outputParameters, node.affectedRows, node.relationship, ...node.errors].join(" ").toLowerCase();
const rowText = (row: SqlDebugRow) => [row.id, row.time, row.session, row.sql, row.parameters,
  row.result, ...row.nestedSql.filter(Boolean), ...(row.errors ?? [])].join(" ").toLowerCase();

function nodesFor(row: SqlDebugRow): DisplayNode[] {
  if (row.nodes?.length) return row.nodes;
  return [{id: "__entry", parentId: null, kind: "ENTRY", name: "入口请求", sql: row.sql,
    level: 0, count: null, durationMs: row.durationMs, parameters: row.parameters,
    returnValue: "", outputParameters: "", affectedRows: "", errors: row.errors ?? []}];
}

function highlight(value: string, query: string): ReactNode {
  if (!query) return value;
  const lower = value.toLowerCase();
  const parts: ReactNode[] = [];
  let start = 0, index = lower.indexOf(query);
  while (index !== -1) {
    parts.push(value.slice(start, index), <mark key={index}>{value.slice(index, index + query.length)}</mark>);
    start = index + query.length;
    index = lower.indexOf(query, start);
  }
  parts.push(value.slice(start));
  return parts;
}

function callTree(nodes: DisplayNode[], query: string, entryMatches: boolean) {
  const byId = new Map(nodes.map(node => [node.id, node]));
  const children = new Map<string | null, DisplayNode[]>();
  for (const node of nodes) {
    const parent = node.parentId !== node.id && byId.has(node.parentId ?? "") ? node.parentId : null;
    children.set(parent, [...(children.get(parent) ?? []), node]);
  }
  const matches = new Set(nodes.filter(node => query && nodeText(node).includes(query)).map(node => node.id));
  const kept = new Set<string>();
  for (const id of matches) {
    let node = byId.get(id);
    const visited = new Set<string>();
    while (node && !visited.has(node.id)) {
      visited.add(node.id);
      kept.add(node.id);
      node = byId.get(node.parentId ?? "");
    }
  }
  const ordered: {node: DisplayNode; depth: number; parent: string | null}[] = [];
  const visited = new Set<string>();
  const visit = (node: DisplayNode, depth: number, parent: string | null) => {
    if (visited.has(node.id)) return;
    visited.add(node.id);
    ordered.push({node, depth, parent});
    for (const child of children.get(node.id) ?? []) visit(child, depth + 1, node.id);
  };
  for (const root of children.get(null) ?? []) visit(root, 0, null);
  // Keep incomplete or cyclic captures inspectable without inventing a parent.
  for (const node of nodes) if (!visited.has(node.id)) visit(node, 0, null);
  if (entryMatches) for (const {node, depth} of ordered) if (depth === 0) kept.add(node.id);
  return {ordered, kept};
}

function RequestDetail({row, query}: {row: SqlDebugRow; query: string}) {
  const nodes = useMemo(() => nodesFor(row), [row]);
  const tree = useMemo(() => callTree(nodes, query, rowText(row).includes(query)), [nodes, query, row]);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [expanded, setExpanded] = useState<Map<string, boolean>>(new Map());
  const visible = new Set<string>();
  const items = tree.ordered.filter(({node, depth, parent}) => {
    const shown = query ? tree.kept.has(node.id) : parent === null ||
      visible.has(parent) && (expanded.get(parent) ?? depth === 1);
    if (shown) visible.add(node.id);
    return shown;
  });
  const selected = items.find(({node}) => node.id === selectedId)?.node ?? items[0]?.node;
  const renderText = (text: string) => highlight(observed(text), query);
  const navigate = (event: KeyboardEvent<HTMLButtonElement>, index: number) => {
    const {node, depth, parent} = items[index];
    const hasChildren = items.some(item => item.parent === node.id) || tree.ordered.some(item => item.parent === node.id);
    const open = !!query || (expanded.get(node.id) ?? depth === 0);
    let target = index;
    switch (event.key) {
      case "ArrowDown": target = Math.min(index + 1, items.length - 1); break;
      case "ArrowUp": target = Math.max(index - 1, 0); break;
      case "Home": target = 0; break;
      case "End": target = items.length - 1; break;
      case "ArrowRight":
        if (hasChildren && !open) setExpanded(previous => new Map(previous).set(node.id, true));
        else { const child = items.findIndex(item => item.parent === node.id); if (child >= 0) target = child; }
        break;
      case "ArrowLeft":
        if (hasChildren && open && !query) setExpanded(previous => new Map(previous).set(node.id, false));
        else { const ancestor = items.findIndex(item => item.node.id === parent); if (ancestor >= 0) target = ancestor; }
        break;
      default: return;
    }
    event.preventDefault();
    setSelectedId(items[target].node.id);
    event.currentTarget.closest("ul")?.querySelectorAll<HTMLButtonElement>(".sql-debug-node-select")[target]?.focus();
  };
  return <>
    <section className="sql-debug-calls" aria-label="调用树区域">
      <div className="sql-debug-panel-heading"><h2>调用树</h2><span>{nodes.length} 个节点</span>
        <button title="展开全部" aria-label="展开全部" disabled={!!query} onClick={() => setExpanded(new Map(nodes.map(node => [node.id, true])))}><ChevronsUpDown size={16}/></button>
        <button title="收起全部" aria-label="收起全部" disabled={!!query} onClick={() => setExpanded(new Map(nodes.map(node => [node.id, false])))}><ChevronsDownUp size={16}/></button>
      </div>
      {!!row.errors?.length && <section className="sql-debug-root-errors" aria-label="入口异常记录">
        <h3><CircleAlert size={14}/>入口异常记录 · {row.errors.length} 条</h3>
        <p className="sql-debug-notice">异常记录不代表最终失败；提交状态未采集。</p>
        {row.errors.map((text, i) => <pre key={i}>{highlight(text, query)}</pre>)}
      </section>}
      <div className="sql-debug-tree-scroll">
        <div className="sql-debug-tree-columns"><span>调用 / SQL</span><span>原生次数</span><span>原生耗时</span></div>
        <ul role="tree" aria-label="调用树" className="sql-debug-tree">
          {items.map(({node, depth}, index) => {
            const hasChildren = tree.ordered.some(item => item.parent === node.id && (!query || tree.kept.has(item.node.id)));
            const open = !!query || (expanded.get(node.id) ?? depth === 0);
            return <li key={node.id} role="treeitem" aria-level={depth + 1} aria-selected={selected?.id === node.id}
              aria-expanded={hasChildren ? open : undefined} className={selected?.id === node.id ? "selected" : ""}>
              <div className="sql-debug-node-label" style={{paddingLeft: 8 + Math.min(depth, 12) * 16}}>
                {hasChildren ? <button title={`${open ? "收起" : "展开"} ${node.name || kindLabel(node.kind)}`} aria-label={`${open ? "收起" : "展开"} ${node.name || kindLabel(node.kind)}`}
                  disabled={!!query} onClick={() => setExpanded(previous => new Map(previous).set(node.id, !open))}>
                  {open ? <ChevronDown size={14}/> : <ChevronRight size={14}/>}</button> : <span className="sql-debug-tree-spacer"/>}
                <button className="sql-debug-node-select" onClick={() => setSelectedId(node.id)} onKeyDown={event => navigate(event, index)} title={node.sql || node.name}>
                  <span className="sql-debug-node-name">{highlight(node.name || kindLabel(node.kind) || "未采集", query)}</span>
                  <span className="sql-debug-node-kind">{highlight(kindLabel(node.kind), query)}</span>
                  <code>{highlight(node.sql, query)}</code>
                  {node.errors.length > 0 && <span className="sql-debug-node-errors"><CircleAlert size={12}/>{node.errors.length} 条异常记录</span>}
                </button>
              </div>
              <span className="sql-debug-number">{node.count ?? "未采集"}</span><span className="sql-debug-number">{node.durationMs.toFixed(2)} ms</span>
            </li>;
          })}
        </ul>
      </div>
    </section>
    <section className="sql-debug-detail" aria-label="节点详情">
      <div className="sql-debug-panel-heading"><h2>节点详情</h2></div>
      {selected && <div className="sql-debug-detail-content">
        <h3>{renderText(selected.name)}</h3>
        <dl><dt>节点类型</dt><dd>{renderText(kindLabel(selected.kind))}</dd><dt>会话</dt><dd>{renderText(row.session)}</dd>
          <dt>入口观察结果</dt><dd>{renderText(row.result)}</dd>
          <dt>原生次数</dt><dd>{selected.count ?? "未采集"}</dd><dt>原生耗时</dt><dd>{selected.durationMs.toFixed(2)} ms</dd>
          <dt>原生层级</dt><dd>{row.nodes?.length ? selected.level : "未采集"}</dd>
          {selected.relationship && <><dt>调用关系</dt><dd>{renderText(selected.relationship)}</dd></>}</dl>
        <h3>SQL / 过程调用</h3><pre>{renderText(selected.sql)}</pre>
        <h3>{selected.kind === "ENTRY" ? "入口参数原文" : "子调用参数"}</h3><pre>{renderText(selected.parameters)}</pre>
        <dl><dt>返回值</dt><dd>{renderText(selected.returnValue)}</dd><dt>输出参数</dt><dd>{renderText(selected.outputParameters)}</dd>
          <dt>影响行数</dt><dd>{renderText(selected.affectedRows)}</dd></dl>
        <h3>异常记录</h3>{selected.errors.length ? <>{!row.errors?.length && <p className="sql-debug-notice">异常记录不代表最终失败；提交状态未采集。</p>}
          {selected.errors.map((text, i) => <pre className="sql-debug-node-errors" key={i}>{highlight(text, query)}</pre>)}</> : <p className="sql-debug-notice">未采集到异常记录</p>}
        {!row.nodes?.length && row.nestedSql.some(Boolean) && <><h3>关联 SQL 原文（层级未采集）</h3>
          {row.nestedSql.filter(Boolean).map((text, i) => <pre key={i}>{highlight(text!, query)}</pre>)}</>}
      </div>}
    </section>
  </>;
}

export function SqlDebugPage({csrfToken, windowId, unlockToken}: {csrfToken: string; windowId: string; unlockToken: string}) {
  const [view, setView] = useState<SqlDebugView | null>(null);
  const [query, setQuery] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const request = useRef({version: 0, polling: false, busy: false, mounted: true});
  useEffect(() => {
    let active = true;
    request.current.mounted = true;
    const load = async () => {
      const state = request.current;
      if (state.busy || state.polling) return;
      state.polling = true;
      const version = state.version;
      try {
        const next = await api.sqlDebug(csrfToken, windowId, unlockToken);
        if (active && version === state.version) { setView(next); setError(""); }
      } catch (e) {
        if (active && version === state.version) setError(e instanceof Error ? e.message : "观察失败");
      } finally { state.polling = false; }
    };
    void load();
    const timer = setInterval(() => void load(), 2500);
    return () => { active = false; request.current.mounted = false; request.current.version++; clearInterval(timer); };
  }, [csrfToken, windowId, unlockToken]);
  const act = async (action: "start" | "stop") => {
    const state = request.current;
    if (state.busy) return;
    state.busy = true; state.version++; setBusy(true); setError("");
    try {
      const next = await api.sqlDebug(csrfToken, windowId, unlockToken, action);
      if (state.mounted) { setView(next); if (action === "start") setSelectedId(null); }
    } catch (e) { if (state.mounted) setError(e instanceof Error ? e.message : "观察失败"); }
    finally { state.busy = false; if (state.mounted) setBusy(false); }
  };
  const needle = query.trim().toLowerCase();
  const rows = useMemo(() => (view?.rows ?? []).filter(row => !needle || rowText(row).includes(needle) ||
    row.nodes?.some(node => nodeText(node).includes(needle))), [view, needle]);
  const selected = rows.find(row => row.id === selectedId) ?? (selectedId ? rows[0] : undefined);
  return <section className="sql-debug-page">
    <header className="sql-debug-heading"><h1>SQL 调试</h1><span><Database size={16}/>{view?.database ?? "当前绑定数据库"}</span></header>
    <div className="sql-debug-toolbar">
      <button className="primary" onClick={() => void act("start")} disabled={busy || view?.running}><Play size={15}/>开始观察</button>
      <button onClick={() => void act("stop")} disabled={busy || !view?.running}><Square size={15}/>停止</button>
      <span role="status" className={view?.running ? "sql-debug-live" : ""}>{busy ? "正在处理" : view?.running ? "观察中" : "未在观察"}</span>
      <label><Search size={16}/><input aria-label="搜索SQL或参数" value={query} onChange={e => setQuery(e.target.value)} placeholder="搜索 SQL、参数、节点名或异常"/>
        {query && <button aria-label="清空搜索" title="清空搜索" onClick={() => setQuery("")}><X size={14}/></button>}</label>
      <span>{rows.length} / {view?.total ?? 0} 条</span>
    </div>
    {error && <div role="alert" className="sql-debug-error">{error}</div>}
    {view?.message && <div className={view.failed ? "sql-debug-error" : "sql-debug-notice"} role={view.failed ? "alert" : undefined}>{view.message}</div>}
    <div className="sql-debug-table-scroll">
      <table className="sql-debug-records" aria-label="SQL 采集记录">
        <colgroup><col className="index"/><col className="time"/><col/><col className="match"/><col className="duration"/></colgroup>
        <thead><tr><th>#</th><th>采集时间</th><th>SQL 摘要</th><th>{needle ? "命中位置" : "异常"}</th><th>耗时</th></tr></thead>
        <tbody>{rows.map((row,index) => <Fragment key={row.id}>
          <tr className={"sql-debug-record" + (selected?.id === row.id ? " selected" : "")}>
            <td><button aria-label={(selected?.id === row.id ? "收起" : "展开") + "记录 " + (index+1)} aria-expanded={selected?.id === row.id}
              onClick={() => setSelectedId(selected?.id === row.id ? null : row.id)}>{selected?.id === row.id ? <ChevronDown size={13}/> : <ChevronRight size={13}/>}<span>{index+1}</span></button></td>
            <td><time title={row.time}>{row.time.replace(/^\d{4}-\d{2}-\d{2}[T ]/,"")}</time></td>
            <td className="sql-debug-summary"><button aria-expanded={selected?.id === row.id} title={row.sql}
              onClick={() => setSelectedId(selected?.id === row.id ? null : row.id)}>{highlight(row.sql.replace(/\s+/g," "),needle)}</button></td>
            <td className="sql-debug-hit">{needle ? [row.sql.toLowerCase().includes(needle) && "SQL",row.parameters.toLowerCase().includes(needle) && "参数",
              row.nodes?.some(node => nodeText(node).includes(needle)) && "子调用",capturedErrors(row).some(text => text.toLowerCase().includes(needle)) && "异常"].filter(Boolean).join("、") || "原始信息" :
              capturedErrors(row).length ? capturedErrors(row).length + " 条" : "—"}</td>
            <td className="sql-debug-duration">{row.durationMs.toFixed(2)} ms</td>
          </tr>
          {selected?.id === row.id && <tr className="sql-debug-expanded"><td colSpan={5}>
            <SqlDebugInspector row={row} query={needle} onClose={() => setSelectedId(null)}><RequestDetail row={row} query={needle}/></SqlDebugInspector>
          </td></tr>}
        </Fragment>)}</tbody>
      </table>
      {!rows.length && <div className="sql-debug-empty">{view?.failed ? "未能读取观察记录" : needle ? "未匹配到已采集文本；未采集或占位参数中的值无法搜索。" : view?.running ? "等待符合条件的 SQL" : "暂无观察记录"}</div>}
    </div>
    {!!view?.coverage?.length && <details className="sql-debug-coverage"><summary>采集范围 · {view.coverage.length} 项</summary>
      {view.coverage.map((text, i) => <p key={i}>{highlight(text, needle)}</p>)}
    </details>}
  </section>;
}
