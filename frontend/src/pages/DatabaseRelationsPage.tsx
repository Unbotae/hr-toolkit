import {useEffect, useId, useMemo, useRef, useState, type KeyboardEvent} from "react";
import {AlertTriangle, ChevronRight, CircleAlert, Database, Focus, LoaderCircle, Search, ZoomIn, ZoomOut} from "lucide-react";
import {api} from "../api/client";
import "./DatabaseRelationsPage.css";

type View = Awaited<ReturnType<typeof api.databaseRelations>>;
type Edge = View["edges"][number];
type Direction = "both" | "upstream" | "downstream";
type Selection = {node: string} | {edge: number} | null;
const MAX_NODES = 50;
const MAX_EDGES = 250;
const NODE_WIDTH = 216;
const NODE_HEIGHT = 78;
const MIN_ZOOM = .01;
const typeLabels: Record<string, string> = {TABLE: "表", COLUMN: "字段", FIELD: "字段", PROCEDURE: "存储过程", FUNCTION: "函数", VIEW: "视图", TRIGGER: "触发器",
  SOURCE: "源对象", TARGET: "目标对象", UNKNOWN: "未知对象", PACKAGE: "程序包", PACKAGE_BODY: "程序包体", SYNONYM: "同义词", SEQUENCE: "序列", INDEX: "索引"};
const kindLabels: Record<string, string> = {DEPENDS: "依赖", DEPENDENCY: "依赖", CONTAINS: "包含", CODE_REFERENCE: "代码引用", CANDIDATE: "候选关系", POTENTIAL_REFERENCE: "候选引用", TRIGGER_ATTACHMENT: "触发器挂接",
  READ: "读取", WRITE: "写入", CALL: "调用", CALLS: "调用", REFERENCE: "引用", REFERENCES: "引用", FOREIGN_KEY: "外键", SELECT: "查询", INSERT: "插入", UPDATE: "更新", DELETE: "删除"};
const warningLabels: Record<string, string> = {DM_ONLY: "仅支持达梦数据库", METADATA_UNAVAILABLE: "元数据暂不可用", METADATA_INCOMPLETE: "元数据采集不完整",
  METADATA_FAILED: "元数据读取失败", METADATA_READ_FAILED: "元数据读取失败", METADATA_ACCESS_DENIED: "无权读取部分元数据"};
const typeLabel = (type: string) => typeLabels[type.trim().toUpperCase()] ?? (type || "未提供类型");
const kindLabel = (kind: string) => kindLabels[kind.trim().toUpperCase()] ?? (kind || "未提供关系类型");
const confidenceLabels: Record<string, string> = {resolved: "已确认", potential: "候选引用", configured: "触发配置"};
const confidenceLabel = (confidence: string) => confidenceLabels[confidence.trim().toLowerCase()] ?? (confidence || "未提供置信度");
const compare = (a: string, b: string) => a < b ? -1 : a > b ? 1 : 0;
function counts(values: string[]) {
  const result = new Map<string, number>();
  for (const value of values) result.set(value, (result.get(value) ?? 0) + 1);
  return [...result].sort(([a], [b]) => compare(a, b));
}

function graphLayout(view: View) {
  const canonical = (value: string) => value.trim().replace(/"/g, "").toUpperCase();
  const query = canonical(view.query);
  const root = view.nodes.find(node => canonical(node.name) === query || canonical(node.id) === query) ??
    view.nodes.find(node => canonical(node.name).endsWith(`.${query}`) || canonical(node.id).endsWith(`.${query}`)) ?? view.nodes[0];
  const nodes = root ? [root, ...view.nodes.filter(node => node.id !== root.id)].slice(0, MAX_NODES) : [];
  const ids = new Set(nodes.map(node => node.id));
  const validEdges = view.edges.map((edge, index) => ({...edge, index})).filter(edge => ids.has(edge.source) && ids.has(edge.target));
  const edges = validEdges.slice(0, MAX_EDGES);
  const neighbors = new Map<string, {id: string; step: number}[]>();
  for (const edge of edges) {
    neighbors.set(edge.source, [...(neighbors.get(edge.source) ?? []), {id: edge.target, step: 1}]);
    neighbors.set(edge.target, [...(neighbors.get(edge.target) ?? []), {id: edge.source, step: -1}]);
  }
  // First discovery fixes a layer, so cycles cannot keep pushing objects outward.
  const layers = new Map<string, number>();
  const queue = root ? [root.id] : [];
  if (root) layers.set(root.id, 0);
  for (let i = 0; i < queue.length; i++) {
    const id = queue[i];
    for (const neighbor of (neighbors.get(id) ?? []).sort((a, b) => compare(a.id, b.id))) {
      if (layers.has(neighbor.id)) continue;
      layers.set(neighbor.id, layers.get(id)! + neighbor.step);
      queue.push(neighbor.id);
    }
  }
  for (const node of nodes) if (!layers.has(node.id)) layers.set(node.id, 2);
  const columns = [...new Set(layers.values())].sort((a, b) => a - b);
  const groups = columns.map(layer => nodes.filter(node => layers.get(node.id) === layer).sort((a, b) => compare(a.name, b.name)));
  const height = Math.max(360, ...groups.map(group => group.length * 112 + 80));
  const placed = groups.flatMap((group, col) => group.map((node, row) => ({...node,
    x: 48 + col * 312, y: (height - group.length * 112) / 2 + row * 112})));
  return {nodes: placed, edges, rootId: root?.id, width: Math.max(540, columns.length * 312), height,
    omittedEdges: view.edges.length - edges.length};
}

function Evidence({edge, title}: {edge: Edge; title: string}) {
  return <article className="db-rel-evidence">
    <h3>{title}</h3>
    <dl><dt>关系类型</dt><dd title={edge.kind}>{kindLabel(edge.kind)}</dd><dt>证据来源</dt><dd>{edge.evidence || "未提供证据来源"}</dd>
      <dt>源代码行</dt><dd>{edge.line > 0 ? edge.line : "未提供行号"}</dd>
      <dt>置信度</dt><dd title={edge.confidence}>{confidenceLabel(edge.confidence)}</dd></dl>
    <pre aria-label="证据 SQL"><code>{edge.code || "未提供 SQL / 源代码"}</code></pre>
  </article>;
}

export function DatabaseRelationsPage({csrfToken, windowId, unlockToken}: {csrfToken: string; windowId: string; unlockToken: string}) {
  const [query, setQuery] = useState("");
  const [direction, setDirection] = useState<Direction>("both");
  const [view, setView] = useState<View | null>(null);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  const [filter, setFilter] = useState("");
  const [nodeFilter, setNodeFilter] = useState("");
  const [listMode, setListMode] = useState<"nodes" | "edges">("edges");
  const [selection, setSelection] = useState<Selection>(null);
  const [zoom, setZoom] = useState(1);
  const version = useRef(0);
  const busy = useRef(false);
  const viewport = useRef<HTMLDivElement>(null);
  const markerId = useId().replace(/:/g, "");
  const inputId = useId();
  const listId = useId();
  const graph = useMemo(() => view ? graphLayout(view) : null, [view]);
  const warningCount = (view?.warnings.length ?? 0) + Number(!!view?.truncated) +
    Number((view?.nodes.length ?? 0) > MAX_NODES) + Number(!!graph?.omittedEdges);
  const nodeMap = useMemo(() => new Map(view?.nodes.map(node => [node.id, node]) ?? []), [view]);
  const graphMap = useMemo(() => new Map(graph?.nodes.map(node => [node.id, node]) ?? []), [graph]);
  const name = (id: string) => nodeMap.get(id)?.name ?? id;
  const edgeTitle = (edge: Edge) => `${name(edge.source)} → ${name(edge.target)} · ${kindLabel(edge.kind)}`;
  const needle = filter.trim().toLowerCase();
  const matches = (view?.edges ?? []).map((edge, index) => ({edge, index})).filter(({edge}) =>
    !needle || [name(edge.source), name(edge.target), edge.kind, kindLabel(edge.kind), edge.evidence, edge.code, edge.confidence, confidenceLabel(edge.confidence), String(edge.line)].join(" ").toLowerCase().includes(needle));
  const nodeNeedle = nodeFilter.trim().toLowerCase();
  const matchingNodes = (view?.nodes ?? []).filter(node => !nodeNeedle ||
    [node.name, node.id, node.type, typeLabel(node.type)].join(" ").toLowerCase().includes(nodeNeedle));
  const selectedNode = selection && "node" in selection ? nodeMap.get(selection.node) : undefined;
  const evidence = view?.edges.map((edge, index) => ({edge, index})).filter(({edge, index}) => selection &&
    ("edge" in selection ? selection.edge === index : edge.source === selection.node || edge.target === selection.node)) ?? [];

  const invalidate = () => {
    version.current++;
    busy.current = false;
    setPending(false); setView(null); setError(""); setSelection(null); setFilter(""); setNodeFilter("");
  };
  useEffect(() => {
    invalidate();
    return () => {version.current++; busy.current = false;};
  }, [csrfToken, windowId, unlockToken]);
  useEffect(() => {
    const root = graph?.nodes.find(node => node.id === graph.rootId);
    const element = viewport.current;
    if (!root || !element) return;
    let active = true;
    const recenter = () => {
      if (!active) return;
      element.scrollLeft = Math.max(0, (root.x + NODE_WIDTH / 2) * zoom - element.clientWidth / 2);
      element.scrollTop = Math.max(0, (root.y + NODE_HEIGHT / 2) * zoom - element.clientHeight / 2);
    };
    recenter();
    const observer = typeof ResizeObserver === "undefined" ? null : new ResizeObserver(recenter);
    observer?.observe(element);
    return () => {active = false; observer?.disconnect();};
  }, [graph, zoom]);

  const load = async (requestedQuery = query) => {
    const nextQuery = requestedQuery.trim();
    if (!nextQuery || busy.current) return;
    const requestVersion = ++version.current;
    busy.current = true;
    setQuery(nextQuery); setPending(true); setError(""); setView(null); setSelection(null); setFilter(""); setNodeFilter("");
    try {
      const next = await api.databaseRelations(csrfToken, windowId, unlockToken, nextQuery, direction);
      if (requestVersion !== version.current) return;
      setView(next); setZoom(1); setListMode(next.edges.length ? "edges" : "nodes");
    } catch (reason) {
      if (requestVersion === version.current) setError(reason instanceof Error ? reason.message : "关系查询失败，请重试");
    } finally {
      if (requestVersion === version.current) {busy.current = false; setPending(false);}
    }
  };
  const fit = () => {
    if (!graph || !viewport.current) return;
    const {clientWidth, clientHeight} = viewport.current;
    if (clientWidth && clientHeight) setZoom(Math.max(MIN_ZOOM, Math.min(1, (clientWidth - 24) / graph.width, (clientHeight - 24) / graph.height)));
    viewport.current.scrollLeft = 0; viewport.current.scrollTop = 0;
  };
  const activate = (event: KeyboardEvent<SVGGElement>, next: Selection) => {
    if (event.key === "Enter" || event.key === " ") {event.preventDefault(); setSelection(next);}
  };
  const switchList = (event: KeyboardEvent<HTMLButtonElement>) => {
    let next: "nodes" | "edges";
    switch (event.key) {
      case "ArrowRight": case "ArrowLeft": next = listMode === "nodes" ? "edges" : "nodes"; break;
      case "Home": next = "nodes"; break;
      case "End": next = "edges"; break;
      default: return;
    }
    event.preventDefault();
    setListMode(next);
    event.currentTarget.parentElement?.querySelectorAll<HTMLButtonElement>("[role=tab]")[next === "nodes" ? 0 : 1]?.focus();
  };

  return <section className="db-rel-page">
    <header className="db-rel-heading"><h1>数据库关系</h1>{view && <span><Database size={15}/><span>{view.schema || "未提供模式"}</span><span>·</span><code>{view.query}</code></span>}</header>
    <form className="db-rel-query" onSubmit={event => {event.preventDefault(); void load();}}>
      <label className="db-rel-query-field" htmlFor={inputId}>查询对象
        <input id={inputId} value={query} placeholder="表 / 表.字段 / 存储过程" autoComplete="off" onChange={event => {invalidate(); setQuery(event.target.value);}}/>
      </label>
      <label>关系方向<select value={direction} onChange={event => {invalidate(); setDirection(event.target.value as Direction);}}>
        <option value="both">双向</option><option value="upstream">上游</option><option value="downstream">下游</option>
      </select></label>
      <button className="db-rel-primary" type="submit" disabled={pending || !query.trim()}>{pending ? <LoaderCircle size={16} className="db-rel-spinner"/> : <Search size={16}/>} {pending ? "查询中" : "查询关系"}</button>
    </form>
    {view && <div className="db-rel-summary">
      <span>{view.nodes.length} 个对象 · {view.edges.length} 条关系</span>
      <div aria-label="对象类型统计">{counts(view.nodes.map(node => typeLabel(node.type))).map(([type, count]) => <span key={type}>{type} {count}</span>)}</div>
      <div aria-label="关系类型统计">{counts(view.edges.map(edge => kindLabel(edge.kind))).map(([kind, count]) => <span key={kind}>{kind} {count}</span>)}</div>
    </div>}
    {view && warningCount > 0 &&
      <details className="db-rel-warnings" role="note">
        <summary><ChevronRight size={14}/><AlertTriangle size={16}/>覆盖范围与限制（{warningCount}项）</summary>
        <div className="db-rel-warning-details">
        {view.truncated && <p>服务端结果已截断，统计仅包含已返回数据。</p>}
        {view.nodes.length > MAX_NODES && <p>图中显示 50/{view.nodes.length} 个对象；全部返回对象可在对象清单中查看。</p>}
        {!!graph?.omittedEdges && <p>{graph.omittedEdges} 条关系未绘入图中，可在关系清单中查看证据。</p>}
        {view.warnings.map((warning, index) => <p key={index} title={warning}>{warningLabels[warning] ?? warning}</p>)}
        </div>
      </details>}
    {error && <div className="db-rel-error" role="alert"><CircleAlert size={16}/><span>{error}</span><button type="button" onClick={() => void load()}>重试</button></div>}
    {!view ? <div className="db-rel-state" role="status">{pending ? <><LoaderCircle size={20} className="db-rel-spinner"/>查询中</> : error ? "查询未完成" : "尚未查询关系"}</div> :
      !view.nodes.length ? <div className="db-rel-state" role="status">未找到匹配对象</div> :
      <div className="db-rel-workspace">
        <section className="db-rel-list" aria-label="对象与关系清单">
          <div className="db-rel-list-tabs" role="tablist" aria-label="清单类型">
            <button type="button" role="tab" id={`${listId}-nodes`} aria-controls={`${listId}-panel`} aria-selected={listMode === "nodes"} tabIndex={listMode === "nodes" ? 0 : -1} onKeyDown={switchList} onClick={() => setListMode("nodes")}>对象 {view.nodes.length}</button>
            <button type="button" role="tab" id={`${listId}-edges`} aria-controls={`${listId}-panel`} aria-selected={listMode === "edges"} tabIndex={listMode === "edges" ? 0 : -1} onKeyDown={switchList} onClick={() => setListMode("edges")}>关系 {view.edges.length}</button>
          </div>
          <div className="db-rel-list-panel" role="tabpanel" id={`${listId}-panel`} aria-labelledby={`${listId}-${listMode}`}>
            {listMode === "nodes" ? <section className="db-rel-list-panel" aria-label="对象清单">
              <div className="db-rel-panel-heading"><h2>对象清单</h2><span>{matchingNodes.length}/{view.nodes.length}</span></div>
              <label className="db-rel-filter"><Search size={14}/><input aria-label="筛选对象" value={nodeFilter} placeholder="筛选对象" onChange={event => setNodeFilter(event.target.value)}/></label>
              <div className="db-rel-list-scroll">
                {!matchingNodes.length && <p className="db-rel-empty">没有匹配的对象</p>}
                {matchingNodes.map(node => <div className="db-rel-node-row" key={node.id}>
                  <button type="button" className="db-rel-node-select" aria-label={`对象 ${node.name} · ${typeLabel(node.type)}`} aria-pressed={!!selection && "node" in selection && selection.node === node.id} onClick={() => setSelection({node: node.id})}>
                    <span className="db-rel-list-title">{node.name}</span><span className="db-rel-list-meta">{typeLabel(node.type)}</span>
                  </button>
                  <button type="button" className="db-rel-node-query" title={`查询 ${node.name}`} aria-label={`查询 ${node.name}`} onClick={() => void load(node.name)}><Search size={16}/></button>
                </div>)}
              </div>
            </section> : <section className="db-rel-list-panel" aria-label="关系清单">
              <div className="db-rel-panel-heading"><h2>关系清单</h2><span>{matches.length}/{view.edges.length}</span></div>
              <label className="db-rel-filter"><Search size={14}/><input aria-label="筛选关系" value={filter} placeholder="筛选关系" onChange={event => setFilter(event.target.value)}/></label>
              <div className="db-rel-list-scroll">
                {!matches.length && <p className="db-rel-empty">{view.edges.length ? "没有匹配的关系" : "未返回关系"}</p>}
                {matches.map(({edge, index}) => <button type="button" key={index} aria-label={edgeTitle(edge)} aria-pressed={!!selection && "edge" in selection && selection.edge === index}
                  onClick={() => setSelection({edge: index})}><span className="db-rel-list-title">{name(edge.source)} → {name(edge.target)}</span><span className="db-rel-list-meta"><span title={edge.kind}>{kindLabel(edge.kind)}</span><span title={edge.confidence}>{confidenceLabel(edge.confidence)}</span></span></button>)}
              </div>
            </section>}
          </div>
        </section>
        <section className="db-rel-graph" aria-label="关系图">
          <div className="db-rel-panel-heading"><h2>关系图</h2><div className="db-rel-zoom">
            <button type="button" title="缩小" aria-label="缩小" disabled={zoom <= MIN_ZOOM} onClick={() => setZoom(value => Math.max(MIN_ZOOM, Math.round((value - .2) * 100) / 100))}><ZoomOut size={16}/></button>
            <output aria-label="缩放比例">{Math.round(zoom * 100)}%</output>
            <button type="button" title="放大" aria-label="放大" disabled={zoom >= 2} onClick={() => setZoom(value => Math.min(2, Math.round((value + .2) * 100) / 100))}><ZoomIn size={16}/></button>
            <button type="button" title="适应画布" aria-label="适应画布" onClick={fit}><Focus size={16}/></button>
          </div></div>
          <div className="db-rel-viewport" ref={viewport} tabIndex={0} aria-label="关系图滚动区域">
            {graph && <svg aria-label="数据库对象关系图" width={graph.width * zoom} height={graph.height * zoom} viewBox={`0 0 ${graph.width} ${graph.height}`}>
              <defs><marker id={markerId} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M 0 0 L 10 5 L 0 10 z"/></marker></defs>
              {graph.edges.map(edge => {
                const from = graphMap.get(edge.source)!, to = graphMap.get(edge.target)!;
                const self = from.id === to.id;
                const forward = from.x < to.x;
                const x1 = from.x + (forward || self ? NODE_WIDTH : 0), y1 = from.y + NODE_HEIGHT / 2;
                const x2 = to.x + (forward ? 0 : NODE_WIDTH), y2 = to.y + NODE_HEIGHT / 2;
                const bend = 40 + (edge.index % 4) * 12;
                const path = self ? `M ${x1 - 30} ${from.y} C ${x1 + 48} ${from.y - 48}, ${x1 + 48} ${y1}, ${x1} ${y1}` :
                  `M ${x1} ${y1} C ${x1 + (forward ? bend : -bend)} ${y1}, ${x2 + (forward ? -bend : bend)} ${y2}, ${x2} ${y2}`;
                const selected = !!selection && ("edge" in selection ? selection.edge === edge.index : selection.node === edge.source || selection.node === edge.target);
                return <g key={edge.index} role="button" tabIndex={0} aria-label={`关系 ${edgeTitle(edge)}`} aria-pressed={selected} className={`db-rel-edge${selected ? " is-selected" : ""}`}
                  onClick={() => setSelection({edge: edge.index})} onKeyDown={event => activate(event, {edge: edge.index})}>
                  <title>{edgeTitle(edge)}</title><path className="db-rel-edge-hit" d={path}/><path className="db-rel-edge-line" d={path} markerEnd={`url(#${markerId})`}/>
                </g>;
              })}
              {graph.nodes.map(node => <g key={node.id} role="button" tabIndex={0} aria-label={`对象 ${node.name} · ${typeLabel(node.type)}`} aria-pressed={!!selection && "node" in selection && selection.node === node.id}
                className={`db-rel-node${node.id === graph.rootId ? " is-query" : ""}${selection && "node" in selection && selection.node === node.id ? " is-selected" : ""}`} transform={`translate(${node.x},${node.y})`}
                onClick={() => setSelection({node: node.id})} onKeyDown={event => activate(event, {node: node.id})}>
                <title>{node.name} · {typeLabel(node.type)}</title><rect width={NODE_WIDTH} height={NODE_HEIGHT} rx="4"/>
                <foreignObject x="12" y="8" width={NODE_WIDTH - 24} height={NODE_HEIGHT - 16}><div className="db-rel-node-text"><span>{typeLabel(node.type)}</span><strong>{node.name}</strong></div></foreignObject>
              </g>)}
            </svg>}
          </div>
        </section>
        <section className="db-rel-detail" aria-label="关系证据">
          <div className="db-rel-panel-heading"><h2>关系证据</h2><span>{evidence.length} 条</span></div>
          <div className="db-rel-detail-scroll">
            {!selection && <p className="db-rel-empty">尚未选择对象或关系</p>}
            {selectedNode && <div className="db-rel-object"><h3>{selectedNode.name}</h3><span>{typeLabel(selectedNode.type)}</span></div>}
            {selectedNode && !evidence.length && <p className="db-rel-empty">该对象没有返回关系证据</p>}
            {evidence.map(({edge, index}) => <Evidence key={index} edge={edge} title={edgeTitle(edge)}/>)}
          </div>
        </section>
      </div>}
  </section>;
}
