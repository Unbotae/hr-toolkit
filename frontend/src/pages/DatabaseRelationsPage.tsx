import { DownloadButton } from "../components/DownloadButton";
import {useCallback, useEffect, useId, useMemo, useRef, useState, type KeyboardEvent} from "react";
import {ArrowLeft, ArrowRight, ChevronRight, CircleAlert, Database, Download, Focus, Info, List, LoaderCircle, PanelRight, RefreshCw, Search, X, ZoomIn, ZoomOut} from "lucide-react";
import {api} from "../api/client";
import {assignmentLabel, confidenceLabel, impactLayout, kindLabel, nodeOperationsLabel, operationLabel, relationsCsv, sameRelationGroup, triggerLabel, type Analysis, type RelationsView, type VisualRelationEdge} from "./DatabaseRelationsPage.helpers";
import "./DatabaseRelationsPage.css";

type View = RelationsView;
type Edge = View["edges"][number];
type Direction = "both" | "upstream" | "downstream";
type Selection = {node: string} | {edge: number} | null;
type ViewPane = "graph" | "proof";
const MAX_NODES = 7;
const MAX_EDGES = 250;
const NODE_WIDTH = 160;
const NODE_HEIGHT = 72;
const NODE_GAP = 24;
const MIN_ZOOM = .8;
const typeLabels: Record<string, string> = {TABLE: "表", COLUMN: "字段", FIELD: "字段", PROCEDURE: "存储过程", FUNCTION: "函数", VIEW: "视图", TRIGGER: "触发器",
  SOURCE: "源对象", TARGET: "目标对象", UNKNOWN: "未知对象", UNRESOLVED: "未解析目标", EXTERNAL_TABLE: "外部或未解析表", PACKAGE: "程序包", PACKAGE_BODY: "程序包体", SYNONYM: "同义词", SEQUENCE: "序列", INDEX: "索引"};
const warningLabels: Record<string, string> = {DM_ONLY: "仅支持达梦数据库", METADATA_UNAVAILABLE: "元数据暂不可用", METADATA_INCOMPLETE: "元数据采集不完整",
  METADATA_FAILED: "元数据读取失败", METADATA_READ_FAILED: "元数据读取失败", METADATA_ACCESS_DENIED: "无权读取部分元数据"};
const typeLabel = (type: string) => typeLabels[type.trim().toUpperCase()] ?? (type || "未提供类型");
const compare = (a: string, b: string) => a < b ? -1 : a > b ? 1 : 0;
function counts(values: string[]) {
  const result = new Map<string, number>();
  for (const value of values) result.set(value, (result.get(value) ?? 0) + 1);
  return [...result].sort(([a], [b]) => compare(a, b));
}

function graphLayout(view: View, limit: number, selection: Selection, nodeFilter: string, objectType: string) {
  const canonical = (value: string) => value.trim().replace(/"/g, "").toUpperCase();
  const query = canonical(view.query);
  const root = view.nodes.find(node => node.id === view.rootId) ?? view.nodes.find(node => canonical(node.name) === query || canonical(node.id) === query) ??
    view.nodes.find(node => canonical(node.name).endsWith(`.${query}`) || canonical(node.id).endsWith(`.${query}`)) ?? view.nodes[0];
  const selectedIds = selection ? "node" in selection ? [selection.node] : [view.edges[selection.edge]?.source, view.edges[selection.edge]?.target] : [];
  const ranked = [...view.nodes].sort((a, b) => Number(selectedIds.includes(b.id)) - Number(selectedIds.includes(a.id)) || (a.distance ?? 0) - (b.distance ?? 0));
  const eligible = ranked.filter(node => node.id !== root?.id && (!objectType || node.type === objectType) &&
    (!nodeFilter || `${node.name} ${node.id} ${typeLabel(node.type)}`.toLowerCase().includes(nodeFilter.trim().toLowerCase())));
  const nodes = root ? [root, ...eligible].slice(0, limit) : eligible.slice(0, limit);
  const ids = new Set(nodes.map(node => node.id));
  const validEdges = view.edges.map((edge, index) => ({...edge, index})).filter(edge => ids.has(edge.source) && ids.has(edge.target));
  const edges: VisualRelationEdge[] = validEdges.slice(0, MAX_EDGES);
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
  // Keep a dense star balanced across both sides rather than a single tall dependency column.
  const left = nodes.filter(node => node.id !== root?.id && (layers.get(node.id) ?? 0) < 0);
  const right = nodes.filter(node => node.id !== root?.id && !left.includes(node));
  while (Math.abs(left.length - right.length) > 1) (left.length > right.length ? right : left).push((left.length > right.length ? left : right).pop()!);
  const groups = [left, root ? [root] : [], right];
  const span = (length: number) => length * NODE_HEIGHT + Math.max(0, length - 1) * NODE_GAP;
  const height = Math.max(310, ...groups.map(group => span(group.length) + 32));
  const placed = groups.flatMap((group, col) => group.map((node, row) => ({...node,
    x: 16 + col * (NODE_WIDTH + NODE_GAP), y: (height - span(group.length)) / 2 + row * (NODE_HEIGHT + NODE_GAP)})));
  return {nodes: placed, edges, rootId: root?.id, width: 3 * NODE_WIDTH + 2 * NODE_GAP + 32, height,
    omittedEdges: view.edges.length - edges.length};
}

function firstEvidence(view: View): Selection {
  const trigger = view.edges.findIndex(edge => edge.kind.toUpperCase() === "TRIGGER_ATTACHMENT");
  return view.edges.length ? {edge: trigger >= 0 ? trigger : 0} : null;
}

function Evidence({edge, title, analysis}: {edge: Edge; title: string; analysis: Analysis}) {
  return <article className="db-rel-evidence">
    <h3>{title}</h3>
    <dl><dt>关系类型</dt><dd title={edge.kind}>{kindLabel(edge.kind)}</dd><dt>证据来源</dt><dd>{edge.evidence || "未提供证据来源"}</dd>
      <dt>源代码行</dt><dd>{edge.line > 0 ? edge.line : "未提供行号"}</dd>
      <dt>置信度</dt><dd title={edge.confidence}>{confidenceLabel(edge.confidence, analysis)}</dd>
      {edge.operation && <><dt>操作</dt><dd>{operationLabel(edge.operation)}</dd></>}
      {!!Object.keys(edge.parameterBindings ?? {}).length && <><dt>参数绑定</dt><dd><ul className="db-rel-bindings" aria-label="参数与传入表达式">
        {Object.entries(edge.parameterBindings!).map(([parameter, expression]) => <li key={parameter}><code>{parameter}</code>{" ← "}<code>{expression}</code></li>)}
      </ul></dd></>}
      {!!edge.arguments?.length && <><dt>传入实参</dt><dd><ol className="db-rel-arguments" aria-label="传入实参">{edge.arguments.map((argument, index) => <li key={index}><code>{argument}</code></li>)}</ol></dd></>}
      {edge.kind === "UNRESOLVED" && <><dt>解析状态</dt><dd>目标表与字段未解析，不能据此确定实际写入对象；未执行。</dd></>}
      {!!edge.columns?.length && <><dt>目标字段</dt><dd>{edge.columns.join(", ")}</dd></>}
      {edge.condition && <><dt>分支条件</dt><dd>条件成立时：{edge.condition}</dd></>}
      {edge.kind === "WRITE_ROW_ASSIGNMENT" && <><dt>赋值表达式</dt><dd>{assignmentLabel(edge.assignments) || "未提供赋值表达式"}</dd>
        <dt>赋值范围</dt><dd>当前触发行的 :NEW 值；不是另一条 UPDATE SQL，未执行。</dd></>}
      {/^WRITE_/.test(edge.kind) && edge.kind !== "WRITE_ROW_ASSIGNMENT" && <><dt>{edge.kind === "WRITE_INSERT" && !edge.predicate ? "记录范围" : "WHERE"}</dt><dd>{edge.predicate || (edge.kind === "WRITE_INSERT" ? "新增记录" : "未提供行筛选条件，影响范围待确认")}</dd>
        <dt>赋值表达式</dt><dd>{assignmentLabel(edge.assignments) || "未提供赋值表达式"}</dd></>}
      {edge.triggerEvent && <><dt>触发事件</dt><dd title={edge.triggerEvent}>{triggerLabel(edge.triggerEvent)}</dd></>}
      {edge.triggerTiming && <><dt>触发时机</dt><dd title={edge.triggerTiming}>{triggerLabel(edge.triggerTiming)}</dd></>}
      {edge.triggerStatus && <><dt>触发状态</dt><dd title={edge.triggerStatus}>{triggerLabel(edge.triggerStatus)}</dd></>}
    </dl>
    <pre aria-label="证据 SQL"><code>{edge.code || "未提供 SQL / 源代码"}</code></pre>
  </article>;
}

type Props = {csrfToken: string; windowId: string; unlockToken: string};
type Entry = {query: string; analysis: Analysis; direction: Direction; depth: number; candidates: boolean; view: View};
type Workspace = {query?: string; analysis?: Analysis; listsOpen?: boolean; proofOpen?: boolean; direction?: Direction; depth?: number; candidates?: boolean; view?: View | null;
  filter?: string; nodeFilter?: string; objectType?: string; limit?: number; zoom?: number; selection?: Selection; listMode?: "nodes" | "edges"; viewPane?: ViewPane; history?: Entry[]; cursor?: number};
const workspaces = new Map<string, {identity: string; bindingId?: string; state: Workspace}>();

function revokesAccess(reason: unknown) {
  if (!reason || typeof reason !== "object") return false;
  const error = reason as {status?: number; code?: string; message?: string};
  return error.status === 401 || error.status === 403 || /CONFIG_DRIFT|UNLOCK|BINDING/.test(error.code ?? "") ||
    (error.code === "VALIDATION_ERROR" && /授权已失效|数据库绑定已变化|数据库配置已变更|数据库配置已变化|关系服务已关闭/.test(error.message ?? ""));
}
const errorMessage = (reason: unknown) => reason instanceof Error ? reason.message : "关系查询失败，请重试";

export function DatabaseRelationsPage(props: Props) {
  const identity = JSON.stringify([props.csrfToken, props.unlockToken]);
  if (workspaces.get(props.windowId)?.identity !== identity) workspaces.delete(props.windowId);
  return <RelationsContext key={`${props.windowId}:${identity}`} {...props} identity={identity}/>;
}

function RelationsContext(props: Props & {identity: string}) {
  const {csrfToken, windowId, unlockToken, identity} = props;
  const [verified, setVerified] = useState<{bindingId: string; memory: Workspace} | null>(null);
  const [checking, setChecking] = useState(true);
  const [unsupported, setUnsupported] = useState(false);
  const [error, setError] = useState("");
  const [attempt, setAttempt] = useState(0);
  const active = useRef(false);
  const denied = useRef(false);
  const probeVersion = useRef(0);
  const currentBinding = useRef<string | null>(null);
  const revoke = useCallback((reason: unknown) => {
    if (!active.current) return;
    denied.current = true;
    probeVersion.current++;
    currentBinding.current = null;
    if (workspaces.get(windowId)?.identity === identity) workspaces.delete(windowId);
    setVerified(null); setUnsupported(false); setChecking(false); setError(errorMessage(reason));
  }, [windowId, identity]);

  useEffect(() => {
    active.current = true; denied.current = false;
    let inFlight = false;
    const probe = async () => {
      if (inFlight || denied.current) return;
      inFlight = true;
      const requestVersion = ++probeVersion.current;
      try {
        const context = await api.databaseRelationsContext(csrfToken, windowId, unlockToken);
        if (!active.current || requestVersion !== probeVersion.current) return;
        if (context.databaseType !== undefined && context.databaseType.trim().toLowerCase() !== "dm") {
          if (workspaces.get(windowId)?.identity === identity) workspaces.delete(windowId);
          currentBinding.current = null;
          setVerified(null); setUnsupported(true); setChecking(false); setError("");
          return;
        }
        setUnsupported(false);
        if (!context.bindingId) {
          revoke(Object.assign(new Error("数据库绑定校验失败，请重试"), {code: "BINDING_INVALID"}));
          return;
        }
        if (currentBinding.current !== context.bindingId) {
          let saved = workspaces.get(windowId);
          if (!saved || saved.identity !== identity || saved.bindingId !== context.bindingId) {
            saved = {identity, bindingId: context.bindingId, state: {}};
            workspaces.set(windowId, saved);
            if (workspaces.size > 4) workspaces.delete(workspaces.keys().next().value!);
          }
          currentBinding.current = context.bindingId;
          setVerified({bindingId: context.bindingId, memory: saved.state});
        }
        setChecking(false); setError("");
      } catch (reason) {
        if (!active.current || requestVersion !== probeVersion.current) return;
        if (revokesAccess(reason)) revoke(reason);
        else {
          setChecking(false);
          const status = reason && typeof reason === "object" ? (reason as {status?: number}).status : undefined;
          if (!currentBinding.current || (status !== undefined && status < 500)) setError(errorMessage(reason));
        }
      } finally {inFlight = false;}
    };
    void probe();
    const focus = () => {void probe();};
    window.addEventListener("focus", focus);
    const timer = window.setInterval(focus, 30_000);
    return () => {active.current = false; probeVersion.current++; window.clearInterval(timer); window.removeEventListener("focus", focus);};
  }, [csrfToken, windowId, unlockToken, identity, attempt, revoke]);

  const retry = () => {setChecking(true); setError(""); setAttempt(value => value + 1);};
  return <div className="db-rel-context">
    {error && <div className="db-rel-error" role="alert"><CircleAlert size={16}/><span>{error}</span><button type="button" onClick={retry}>重试校验</button></div>}
    {verified ? <RelationsWorkspace key={verified.bindingId} {...props} memory={verified.memory} bindingId={verified.bindingId} onRevoke={revoke}/> :
      <section className="db-rel-page"><header className="db-rel-heading"><h1>数据库关系</h1></header><div className="db-rel-state" role="status">{checking ? "正在校验数据库绑定" : unsupported ? "数据库关系目前仅支持达梦数据库" : "数据库绑定未校验"}</div></section>}
  </div>;
}

function RelationsWorkspace({csrfToken, windowId, unlockToken, memory, bindingId, onRevoke}: Props & {memory: Workspace; bindingId: string; onRevoke: (reason: unknown) => void}) {
  const [query, setQuery] = useState(memory.query ?? "");
  const [analysis, setAnalysis] = useState<Analysis>(memory.analysis ?? "update");
  const [listsOpen, setListsOpen] = useState(memory.listsOpen ?? false);
  const [proofOpen, setProofOpen] = useState(memory.proofOpen ?? false);
  const [direction, setDirection] = useState<Direction>(memory.direction ?? "both");
  const [depth, setDepth] = useState(memory.depth ?? (memory.analysis === "references" ? 1 : 4));
  const [candidates, setCandidates] = useState(memory.candidates ?? true);
  const [history, setHistory] = useState<Entry[]>(memory.history ?? []);
  const [cursor, setCursor] = useState(memory.cursor ?? -1);
  const [view, setView] = useState<View | null>(memory.view ?? null);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  const [filter, setFilter] = useState(memory.filter ?? "");
  const [nodeFilter, setNodeFilter] = useState(memory.nodeFilter ?? "");
  const [objectType, setObjectType] = useState(memory.objectType ?? "");
  const [limit, setLimit] = useState(memory.limit ?? (memory.analysis === "references" ? MAX_NODES : 48));
  const [listMode, setListMode] = useState<"nodes" | "edges">(memory.listMode ?? "edges");
  const [viewPane, setViewPane] = useState<ViewPane>(memory.viewPane ?? "graph");
  const [source, setSource] = useState<{text:string; loading?:boolean; truncated?:boolean; error?:boolean} | null>(null);
  const sourceEpoch = useRef(0);
  const closeSource = () => { sourceEpoch.current++; setSource(null); };
  const [selection, setSelection] = useState<Selection>(memory.selection ?? null);
  const [zoom, setZoom] = useState(memory.zoom ?? 1);
  const autoFit = useRef(memory.zoom === undefined);
  const version = useRef(0);
  const alive = useRef(true);
  const busy = useRef(false);
  const viewport = useRef<HTMLDivElement>(null);
  const markerId = useId().replace(/:/g, "");
  const inputId = useId();
  const listId = useId();
  const paneId = useId();
  const ambiguous = view?.rootId === null && view.nodes.length > 1 && !view.edges.length;
  const graph = useMemo(() => view && !ambiguous ? analysis === "update" ? impactLayout(view, limit) : graphLayout(view, limit, selection, nodeFilter, objectType) : null, [view, analysis, ambiguous, limit, selection, nodeFilter, objectType]);
  const nodeWidth = analysis === "update" ? 220 : NODE_WIDTH;
  const nodeHeight = analysis === "update" ? 116 : NODE_HEIGHT;
  const minZoom = analysis === "update" ? .65 : MIN_ZOOM;
  const warningCount = (view?.warnings.length ?? 0) + Number(!!view?.truncated) +
    Number(!!graph && (view?.nodes.length ?? 0) > graph.nodes.length) + Number(!!graph?.omittedEdges);
  const nodeMap = useMemo(() => new Map(view?.nodes.map(node => [node.id, node]) ?? []), [view]);
  const graphMap = useMemo(() => new Map(graph?.nodes.map(node => [node.id, node]) ?? []), [graph]);
  const name = (id: string) => nodeMap.get(id)?.name ?? id;
  const edgeTitle = (edge: Edge) => `${name(edge.source)} → ${name(edge.target)} · ${kindLabel(edge.kind)}`;
  const needle = filter.trim().toLowerCase();
  const matches = (view?.edges ?? []).map((edge, index) => ({edge, index})).filter(({edge}) =>
    !needle || [name(edge.source), name(edge.target), edge.kind, kindLabel(edge.kind), edge.evidence, edge.code, edge.confidence, confidenceLabel(edge.confidence, analysis), edge.condition, edge.predicate, assignmentLabel(edge.assignments), ...Object.keys(edge.parameterBindings ?? {}), ...Object.values(edge.parameterBindings ?? {}), ...(edge.arguments ?? []), String(edge.line)].join(" ").toLowerCase().includes(needle));
  const nodeNeedle = nodeFilter.trim().toLowerCase();
  const matchingNodes = (view?.nodes ?? []).filter(node => (!objectType || node.type === objectType) && (!nodeNeedle ||
    [node.name, node.id, node.type, typeLabel(node.type)].join(" ").toLowerCase().includes(nodeNeedle)));
  const selectedNode = selection && "node" in selection ? nodeMap.get(selection.node) : undefined;
  const selectedEdge = selection && "edge" in selection ? view?.edges[selection.edge] : undefined;
  const isSelectedEdge = (edge: Edge, index: number) => !!selection && "edge" in selection &&
    (analysis === "update" ? sameRelationGroup(edge, selectedEdge) : selection.edge === index);
  const connected = new Set<string>();
  if (selection) {
    if ("node" in selection) connected.add(selection.node);
    view?.edges.forEach((edge, index) => {
      if ("edge" in selection ? isSelectedEdge(edge, index) : edge.source === selection.node || edge.target === selection.node) {
        connected.add(edge.source); connected.add(edge.target);
      }
    });
  }
  const evidence = view?.edges.map((edge, index) => ({edge, index})).filter(({edge, index}) => selection &&
    ("edge" in selection ? isSelectedEdge(edge, index) : edge.source === selection.node || edge.target === selection.node)) ?? [];

  const openSource = async () => {
    if (!selectedNode) return;
    const epoch = ++sourceEpoch.current;
    setSource({text:"正在读取源码", loading:true});
    setViewPane("graph");
    try {
      const result = await api.databaseRelationSource(csrfToken, windowId, unlockToken, selectedNode.id);
      if (!alive.current || epoch !== sourceEpoch.current) return;
      if (result.bindingId !== bindingId) {
        onRevoke(Object.assign(new Error("数据库绑定已变化，请重新校验"), {code:"BINDING_CHANGED"}));
        return;
      }
      setSource({text:result.source || "当前对象没有可读取的源码", truncated:result.truncated});
    } catch (reason) {
      if (!alive.current || epoch !== sourceEpoch.current) return;
      if (revokesAccess(reason)) onRevoke(reason);
      else setSource({text:errorMessage(reason), error:true});
    }
  };
  const invalidate = () => {
    closeSource();
    version.current++;
    busy.current = false;
    setPending(false); setView(null); setError(""); setSelection(null); setFilter(""); setNodeFilter("");
  };
  useEffect(() => {alive.current = true; return () => {alive.current = false; version.current++; busy.current = false;};}, []);
  useEffect(() => {
    // Route memory is deliberately bounded and never written to browser storage.
    const size = JSON.stringify({view, history}).length;
    Object.assign(memory, {query, analysis, listsOpen, proofOpen, direction, depth, candidates, view: size <= 4_000_000 ? view : null,
      history: size <= 4_000_000 ? history : [], cursor: size <= 4_000_000 ? cursor : -1,
      filter, nodeFilter, objectType, limit, zoom, selection, listMode, viewPane});
  }, [memory, query, analysis, listsOpen, proofOpen, direction, depth, candidates, view, history, cursor, filter, nodeFilter, objectType, limit, zoom, selection, listMode, viewPane]);
  useEffect(() => {
    const root = graph?.nodes.find(node => node.id === graph.rootId);
    const element = viewport.current;
    if (!graph || !root || !element) return;
    const {width, height} = graph;
    let active = true;
    const recenter = () => {
      if (!active) return;
      const scale = autoFit.current && element.clientWidth > 0 && element.clientHeight > 0 ?
        Math.max(minZoom, Math.min(1, (element.clientWidth - 16) / width, (element.clientHeight - 16) / height)) : zoom;
      if (scale !== zoom) setZoom(scale);
      element.scrollLeft = Math.max(0, (root.x + nodeWidth / 2) * scale - element.clientWidth / 2);
      element.scrollTop = Math.max(0, (root.y + nodeHeight / 2) * scale - element.clientHeight / 2);
    };
    recenter();
    const observer = typeof ResizeObserver === "undefined" ? null : new ResizeObserver(recenter);
    observer?.observe(element);
    return () => {active = false; observer?.disconnect();};
  }, [graph, zoom, nodeWidth, nodeHeight, minZoom]);

  const load = async (requestedQuery = query, refresh = false) => {
    const nextQuery = requestedQuery.trim();
    if (!nextQuery || busy.current) return;
    closeSource();
    const requestVersion = ++version.current;
    busy.current = true;
    setQuery(nextQuery); setPending(true); setError(""); setView(null); setSelection(null); setFilter(""); setNodeFilter("");
    try {
      const options = {analysis, depth, candidates: analysis === "update" ? false : candidates, refresh};
      const response = await api.databaseRelations(csrfToken, windowId, unlockToken, nextQuery, analysis === "update" ? "both" : direction, options);
      const next: View = {...response, analysis};
      if (requestVersion !== version.current) return;
      if (next.bindingId !== bindingId) {
        version.current++;
        onRevoke(Object.assign(new Error("数据库绑定已变化，请重新校验"), {code: "BINDING_CHANGED"}));
        return;
      }
      autoFit.current = true;
      setView(next); setSelection(analysis === "update" ? null : firstEvidence(next)); setProofOpen(false); setZoom(1); setViewPane("graph"); setListMode(next.edges.length ? "edges" : "nodes");
      const entries = [...history.slice(0, cursor + 1), {query: nextQuery, analysis, direction, depth, candidates, view: next}].slice(-10);
      while (entries.length > 1 && JSON.stringify(entries).length > 3_000_000) entries.shift();
      if (JSON.stringify(entries).length <= 3_000_000) {setHistory(entries); setCursor(entries.length - 1);}
      else {setHistory([]); setCursor(-1);}
    } catch (reason) {
      if (!alive.current) return;
      if (revokesAccess(reason)) {version.current++; onRevoke(reason);}
      else if (requestVersion === version.current) setError(errorMessage(reason));
    } finally {
      if (requestVersion === version.current) {busy.current = false; setPending(false);}
    }
  };
  const navigate = (index: number) => {
    const entry = history[index];
    if (!entry) return;
    invalidate(); setCursor(index); setQuery(entry.query); setAnalysis(entry.analysis); setDirection(entry.direction); setDepth(entry.depth); setLimit(entry.analysis === "update" ? 48 : MAX_NODES); setListsOpen(false); setProofOpen(false);
    autoFit.current = true;
    setCandidates(entry.candidates); setView(entry.view); setSelection(entry.analysis === "update" ? null : firstEvidence(entry.view)); setZoom(1); setViewPane("graph"); setObjectType("");
    setListMode(entry.view.edges.length ? "edges" : "nodes");
  };
  const download = () => {
    if (!view) return;
    const url = URL.createObjectURL(new Blob([relationsCsv(view)], {type: "text/csv;charset=utf-8"}));
    const anchor = document.createElement("a");
    anchor.href = url; anchor.download = "database-relations.csv";
    document.body.append(anchor); anchor.click(); anchor.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  };
  const fit = () => {
    if (!graph || !viewport.current) return;
    autoFit.current = true;
    const {clientWidth, clientHeight} = viewport.current;
    if (clientWidth && clientHeight) setZoom(Math.max(minZoom, Math.min(1, (clientWidth - 16) / graph.width, (clientHeight - 16) / graph.height)));
    viewport.current.scrollLeft = 0; viewport.current.scrollTop = 0;
  };
  const activate = (event: KeyboardEvent<SVGGElement>, next: Selection) => {
    if (event.key === "Enter" || event.key === " ") {event.preventDefault(); select(next);}
  };
  const select = (next: Selection) => {closeSource(); setSelection(next); setProofOpen(!!next);};
  const changeAnalysis = (next: Analysis) => {
    if (next === analysis) return;
    invalidate(); setAnalysis(next); setDepth(next === "update" ? 4 : 1); setListsOpen(false); setProofOpen(false); setObjectType(""); setLimit(next === "update" ? 48 : MAX_NODES); setViewPane("graph");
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
  const switchView = (event: KeyboardEvent<HTMLButtonElement>) => {
    let next: ViewPane;
    switch (event.key) {
      case "ArrowRight": case "ArrowLeft": next = viewPane === "graph" ? "proof" : "graph"; break;
      case "Home": next = "graph"; break;
      case "End": next = "proof"; break;
      default: return;
    }
    event.preventDefault(); setViewPane(next);
    event.currentTarget.parentElement?.querySelectorAll<HTMLButtonElement>("[role=tab]")[next === "graph" ? 0 : 1]?.focus();
  };

  return <section className="db-rel-page" data-analysis={analysis}>
    <div className="db-rel-compact-top">
    <header className="db-rel-heading"><h1>数据库关系</h1>
      <div className="db-rel-modes" role="tablist" aria-label="分析模式">{(["update", "references"] as const).map(mode =>
        <button key={mode} type="button" role="tab" aria-selected={analysis === mode} tabIndex={analysis === mode ? 0 : -1} onClick={() => changeAnalysis(mode)}
          onKeyDown={event => {if (["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) {event.preventDefault(); const next = event.key === "Home" ? "update" : event.key === "End" ? "references" : analysis === "update" ? "references" : "update"; changeAnalysis(next); (event.currentTarget.parentElement?.children[next === "update" ? 0 : 1] as HTMLElement)?.focus();}}}>{mode === "update" ? "修改影响" : "对象引用"}</button>)}</div>
      {view && <span><Database size={15}/><span>{view.schema || "未提供模式"}</span><span>·</span><code>{view.query}</code><span>{view.nodes.length} 个对象 · {view.edges.length} 条关系</span></span>}
    </header>
    <form className="db-rel-query" onSubmit={event => {event.preventDefault(); void load();}}>
      <div className="db-rel-history">
        <button type="button" title="后退" aria-label="后退" disabled={cursor <= 0} onClick={() => navigate(cursor - 1)}><ArrowLeft size={16}/></button>
        <button type="button" title="前进" aria-label="前进" disabled={cursor < 0 || cursor >= history.length - 1} onClick={() => navigate(cursor + 1)}><ArrowRight size={16}/></button>
      </div>
      <label className="db-rel-query-field" htmlFor={inputId}>查询对象
        <input id={inputId} value={query} placeholder={analysis === "update" ? "例：A01.A0190" : "表 / 表.字段 / 存储过程"} autoComplete="off" onChange={event => {invalidate(); setQuery(event.target.value);}}/>
      </label>
      {analysis === "references" && <label title="箭头由引用方指向被引用对象">关系方向<select value={direction} onChange={event => {invalidate(); setDirection(event.target.value as Direction);}}>
        <option value="both">双向</option><option value="upstream">引用此对象</option><option value="downstream">此对象引用</option>
      </select></label>}
      <label>关系深度<select value={depth} onChange={event => {invalidate(); setDepth(Number(event.target.value));}}>
        {(analysis === "update" ? [2, 4, 6] : [1, 2, 3]).map(value => <option key={value} value={value}>{value} 层</option>)}
      </select></label>
      {analysis === "references" && <label className="db-rel-candidates"><input type="checkbox" checked={candidates} onChange={event => {invalidate(); setCandidates(event.target.checked);}}/>包含候选引用</label>}
      <button className="db-rel-primary" type="submit" disabled={pending || !query.trim()}>{pending ? <LoaderCircle size={16} className="db-rel-spinner"/> : <Search size={16}/>} {pending ? "查询中" : "查询关系"}</button>
      <button type="button" className="db-rel-icon" title="刷新快照" aria-label="刷新快照" disabled={pending || !query.trim()} onClick={() => void load(query, true)}><RefreshCw size={16}/></button>
      <DownloadButton type="button" className="db-rel-icon" title="导出全部返回关系 CSV" aria-label="导出全部返回关系 CSV" disabled={pending || !view} onClick={download}><Download size={16}/></DownloadButton>
      {view && <details className="db-rel-diagnostics" role="note">
        <summary title="覆盖范围与限制" aria-label="覆盖范围与限制"><Info size={16}/>{warningCount > 0 && <span>{warningCount}</span>}</summary>
        <div className="db-rel-diagnostics-drawer">
        <h2>覆盖范围与限制（{warningCount}项）</h2>
    <div className="db-rel-summary">
      <span>{view.nodes.length} 个对象 · {view.edges.length} 条关系</span>
      <div aria-label="对象类型统计">{counts(view.nodes.map(node => typeLabel(node.type))).map(([type, count]) => <span key={type}>{type} {count}</span>)}</div>
      <div aria-label="关系类型统计">{counts(view.edges.map(edge => kindLabel(edge.kind))).map(([kind, count]) => <span key={kind}>{kind} {count}</span>)}</div>
    </div>
    <div className="db-rel-coverage" aria-label="快照覆盖">
      {view.snapshotAt && <span>快照 <time dateTime={view.snapshotAt}>{Number.isNaN(Date.parse(view.snapshotAt)) ? view.snapshotAt : new Date(view.snapshotAt).toLocaleString("zh-CN", {hour12: false})}</time>{view.cached ? " · 缓存" : ""}</span>}
      {view.coverage && <><span>对象 {view.coverage.objects} · 字段 {view.coverage.columns} · 源码 {view.coverage.sources} / {view.coverage.sourceCharacters} 字符</span>
        {(view.coverage.unmappedSources ?? 0) > 0 && <span>未关联 {view.coverage.unmappedSources}</span>}
        <span>{view.coverage.sourceComplete ? "源码完整" : "源码不完整"} · {view.coverage.nativeComplete ? "原生依赖完整" : "原生依赖不完整"}</span></>}
      {!ambiguous && <span className="db-rel-legend">{analysis === "update" ? "静态修改影响，未执行数据库操作；条件与动态调用仍需核对。" : "实线：元数据 / 源码引用 · 虚线：候选引用"}</span>}
    </div>
        <div className="db-rel-warning-details">
        {view.truncated && <p>服务端结果已截断，统计仅包含已返回数据。</p>}
        {graph && view.nodes.length > graph.nodes.length && <p>图中显示 {graph.nodes.length}/{view.nodes.length} 个对象；全部返回对象可在对象清单中查看。</p>}
        {!!graph?.omittedEdges && <p>{graph.omittedEdges} 条关系未绘入图中，可在关系清单中查看证据。</p>}
        {view.warnings.map((warning, index) => <p key={index} title={warning}>{warningLabels[warning] ?? warning}</p>)}
        </div>
        </div>
      </details>}
    </form>
    </div>
    {error && <div className="db-rel-error" role="alert"><CircleAlert size={16}/><span>{error}</span><button type="button" onClick={() => void load()}>重试</button></div>}
    {!view ? <div className="db-rel-state" role="status">{pending ? <><LoaderCircle size={20} className="db-rel-spinner"/>查询中</> : error ? "查询未完成" : "尚未查询关系"}</div> :
      !view.nodes.length ? <div className="db-rel-state" role="status">未找到匹配对象</div> :
      ambiguous ? <section className="db-rel-chooser" aria-label="选择匹配对象">
        <div className="db-rel-panel-heading"><h2>选择匹配对象</h2><span>{matchingNodes.length}/{view.nodes.length}</span></div>
        <label className="db-rel-filter"><Search size={14}/><input aria-label="筛选对象" value={nodeFilter} placeholder="筛选完整对象名" onChange={event => setNodeFilter(event.target.value)}/></label>
        <div className="db-rel-list-scroll">
          {!matchingNodes.length && <p className="db-rel-empty">没有匹配的对象</p>}
          {matchingNodes.map(node => <button type="button" key={node.id} aria-label={`查询 ${node.name}`} disabled={pending} onClick={() => void load(node.name)}>
            <span className="db-rel-chooser-name">{node.name}</span><span className="db-rel-list-meta">{typeLabel(node.type)}</span><ChevronRight size={16}/>
          </button>)}
        </div>
      </section> :
      <div className="db-rel-workspace" data-view={viewPane} data-list={analysis === "references" || listsOpen ? "open" : "closed"} data-proof={analysis === "references" || proofOpen ? "open" : "closed"}>
        <section className="db-rel-list" aria-label="对象与关系清单" hidden={analysis === "update" && !listsOpen}>
          <div className="db-rel-list-tabs" role="tablist" aria-label="清单类型">
            <button type="button" role="tab" id={`${listId}-nodes`} aria-controls={`${listId}-panel`} aria-selected={listMode === "nodes"} tabIndex={listMode === "nodes" ? 0 : -1} onKeyDown={switchList} onClick={() => setListMode("nodes")}>对象 {view.nodes.length}</button>
            <button type="button" role="tab" id={`${listId}-edges`} aria-controls={`${listId}-panel`} aria-selected={listMode === "edges"} tabIndex={listMode === "edges" ? 0 : -1} onKeyDown={switchList} onClick={() => setListMode("edges")}>关系 {view.edges.length}</button>
          </div>
          <div className="db-rel-list-panel" role="tabpanel" id={`${listId}-panel`} aria-labelledby={`${listId}-${listMode}`}>
            {listMode === "nodes" ? <section className="db-rel-list-panel" aria-label="对象清单">
              <div className="db-rel-panel-heading"><h2>对象清单</h2><span>{matchingNodes.length}/{view.nodes.length}</span></div>
              <label className="db-rel-filter"><Search size={14}/><input aria-label="筛选对象" value={nodeFilter} placeholder="筛选对象" onChange={event => setNodeFilter(event.target.value)}/></label>
              <label className="db-rel-type-filter">对象类型<select aria-label="对象类型" value={objectType} onChange={event => setObjectType(event.target.value)}>
                <option value="">全部类型</option>{[...new Set(view.nodes.map(node => node.type))].map(type => <option key={type} value={type}>{typeLabel(type)}</option>)}
              </select></label>
              {!view.rootId && !view.edges.length && view.nodes.length > 1 && <p className="db-rel-ambiguity">匹配到多个对象，请选择完整对象名查询。</p>}
              <div className="db-rel-list-scroll">
                {!matchingNodes.length && <p className="db-rel-empty">没有匹配的对象</p>}
                {matchingNodes.map(node => <div className="db-rel-node-row" key={node.id}>
                  <button type="button" className="db-rel-node-select" aria-label={`对象 ${node.name} · ${typeLabel(node.type)}`} aria-pressed={!!selection && "node" in selection && selection.node === node.id} onClick={() => select({node: node.id})}>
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
                {matches.map(({edge, index}) => <button type="button" key={index} aria-label={edgeTitle(edge)} aria-pressed={isSelectedEdge(edge, index)}
                  onClick={() => select({edge: index})}><span className="db-rel-list-title">{name(edge.source)} → {name(edge.target)}</span><span className="db-rel-list-meta"><span title={edge.kind}>{kindLabel(edge.kind)}</span><span title={edge.confidence}>{confidenceLabel(edge.confidence, analysis)}</span></span></button>)}
              </div>
            </section>}
          </div>
        </section>
          <div className="db-rel-panel-heading db-rel-view-bar" hidden={!!source}><h2>{analysis === "update" ? "修改影响链" : "关系图"}</h2>
            <div className="db-rel-panel-toggles">
              <button type="button" title="对象与关系清单" aria-label="对象与关系清单" aria-expanded={listsOpen} onClick={() => setListsOpen(value => !value)}><List size={16}/></button>
              <button type="button" title="关系证据" aria-label="打开证据" aria-expanded={proofOpen} onClick={() => {setProofOpen(value => !value); setViewPane("graph");}}><PanelRight size={16}/></button>
            </div>
            <div className="db-rel-view-tabs" role="tablist" aria-label="关系视图">
              <button type="button" role="tab" aria-controls={`${paneId}-graph`} aria-selected={viewPane === "graph"} tabIndex={viewPane === "graph" ? 0 : -1} onKeyDown={switchView} onClick={() => setViewPane("graph")}>关系图</button>
              <button type="button" role="tab" aria-controls={`${paneId}-proof`} aria-selected={viewPane === "proof"} tabIndex={viewPane === "proof" ? 0 : -1} onKeyDown={switchView} onClick={() => setViewPane("proof")}>关系证据</button>
            </div>
            <span className="db-rel-proof-count">{evidence.length} 条</span>
          <div className="db-rel-graph-tools"><label>图中对象<select aria-label="图中对象数量" value={limit} onChange={event => setLimit(Number(event.target.value))}>
            <option value={7}>7</option><option value={12}>12</option><option value={24}>24</option><option value={48}>48</option>
          </select></label><span>{graph?.nodes.length}/{view.nodes.length}</span>
            <button type="button" title="全部对象" aria-label="全部对象" onClick={() => {setListMode("nodes"); setListsOpen(true);}}><List size={14}/></button>
            {selection && <button type="button" title="清除选择" aria-label="清除选择" onClick={() => select(null)}><X size={14}/></button>}
          </div>
            <div className="db-rel-zoom">
            <button type="button" title="缩小" aria-label="缩小" disabled={zoom <= minZoom} onClick={() => {autoFit.current = false; setZoom(value => Math.max(minZoom, Math.round((value - .2) * 100) / 100));}}><ZoomOut size={16}/></button>
            <output aria-label="缩放比例">{Math.round(zoom * 100)}%</output>
            <button type="button" title="放大" aria-label="放大" disabled={zoom >= 2} onClick={() => {autoFit.current = false; setZoom(value => Math.min(2, Math.round((value + .2) * 100) / 100));}}><ZoomIn size={16}/></button>
            <button type="button" title="适应画布" aria-label="适应画布" onClick={fit}><Focus size={16}/></button>
          </div></div>
        <section id={`${paneId}-graph`} className="db-rel-graph" aria-label="关系图">
          {source && <section className="db-rel-source" aria-label="对象源码">
            <header><strong>{selectedNode?.name}</strong><button type="button" onClick={closeSource}><ArrowLeft size={14}/>返回关系图</button></header>
            {source.truncated && <p>源码超出读取上限，已显示前段内容。</p>}
            <pre tabIndex={0} aria-busy={!!source.loading} role={source.error ? "alert" : undefined}>{source.text}</pre>
          </section>}
          <div className="db-rel-viewport" hidden={!!source} ref={viewport} tabIndex={0} aria-label="关系图滚动区域" onKeyDown={event => {if (event.key === "Escape") select(null);}}>
            {graph && <svg aria-label="数据库对象关系图" width={graph.width * zoom} height={graph.height * zoom} viewBox={`0 0 ${graph.width} ${graph.height}`}>
              <defs><marker id={markerId} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M 0 0 L 10 5 L 0 10 z"/></marker></defs>
              {graph.edges.map(edge => {
                const from = graphMap.get(edge.source)!, to = graphMap.get(edge.target)!;
                const self = from.id === to.id;
                const forward = from.x < to.x;
                const lane = edge.laneOffset ?? 0;
                const anchorOffset = Math.max(12 - nodeHeight / 2, Math.min(nodeHeight / 2 - 12, lane));
                const x1 = from.x + (forward || self ? nodeWidth : 0), y1 = from.y + nodeHeight / 2 + anchorOffset;
                const x2 = to.x + (forward ? 0 : nodeWidth), y2 = to.y + nodeHeight / 2 + anchorOffset;
                const bend = 40 + (edge.index % 4) * 12;
                const path = self ? `M ${x1 - 30} ${from.y} C ${x1 + 48} ${from.y - 48}, ${x1 + 48} ${y1}, ${x1} ${y1}` :
                  `M ${x1} ${y1} C ${x1 + (forward ? bend : -bend)} ${y1}, ${x2 + (forward ? -bend : bend)} ${y2}, ${x2} ${y2}`;
                const selected = !!selection && ("edge" in selection ? isSelectedEdge(edge, edge.index) : selection.node === edge.source || selection.node === edge.target);
                const candidate = /potential|candidate/i.test(`${edge.kind} ${edge.confidence}`);
                return <g key={edge.index} role="button" tabIndex={0} aria-label={`关系 ${edgeTitle(edge)}`} aria-pressed={selected} className={`db-rel-edge${selected ? " is-selected" : selection ? " is-dimmed" : ""}${candidate ? " is-candidate" : ""}`}
                  onClick={() => select({edge: edge.index})} onKeyDown={event => activate(event, {edge: edge.index})}>
                  <title>{edgeTitle(edge)}{edge.conditional ? " · 条件成立时，详见证据" : ""}</title><path className="db-rel-edge-hit" d={path}/><path className="db-rel-edge-line" d={path} markerEnd={`url(#${markerId})`}/>
                  {analysis === "update" && <text className="db-rel-edge-label" x={self ? x1 + 25 : (x1 + x2) / 2} y={self ? from.y - 24 + lane : Math.min(from.y, to.y) + nodeHeight / 2 + lane - 10} textAnchor="middle">{/^WRITE_/.test(edge.kind) ? operationLabel(edge.kind.slice(6)) : kindLabel(edge.kind)}{(edge.groupCount ?? 1) > 1 ? ` · ${edge.groupCount}处` : ""}</text>}
                </g>;
              })}
              {graph.nodes.map(node => <g key={node.id} role="button" tabIndex={0} aria-label={`对象 ${node.name} · ${typeLabel(node.type)}`} aria-pressed={!!selection && "node" in selection && selection.node === node.id}
                className={`db-rel-node${node.id === graph.rootId ? " is-query" : ""}${selection && "node" in selection && selection.node === node.id ? " is-selected" : ""}${selection && !connected.has(node.id) ? " is-dimmed" : ""}`} transform={`translate(${node.x},${node.y})`}
                onClick={() => select({node: node.id})} onKeyDown={event => activate(event, {node: node.id})}>
                <title>{[node.name, typeLabel(node.type), nodeOperationsLabel(node), node.columns?.join(", ")].filter(Boolean).join(" · ")}</title><rect width={nodeWidth} height={nodeHeight} rx="4"/>
                <foreignObject x="12" y="8" width={nodeWidth - 24} height={nodeHeight - 16}><div className="db-rel-node-text"><span>{typeLabel(node.type)}{nodeOperationsLabel(node) ? ` · ${nodeOperationsLabel(node)}` : ""}</span><strong>{node.name}</strong>{analysis === "update" && !!node.columns?.length && <code title={node.columns.join(", ")}>{node.columns.join(", ")}</code>}</div></foreignObject>
              </g>)}
            </svg>}
          </div>
        </section>
        <section id={`${paneId}-proof`} className="db-rel-detail" aria-label="关系证据" hidden={analysis === "update" && !proofOpen}>
          <div className="db-rel-panel-heading"><h2>关系证据</h2><span>{evidence.length} 条</span>{analysis === "update" && <button type="button" title="关闭证据" aria-label="关闭证据" onClick={() => {setProofOpen(false); setViewPane("graph");}}><X size={16}/></button>}</div>
          <div className="db-rel-detail-scroll">
            {!selection && <p className="db-rel-empty">尚未选择对象或关系</p>}
            {selectedNode && <div className="db-rel-object"><h3>{selectedNode.name}</h3><span>{typeLabel(selectedNode.type)}{nodeOperationsLabel(selectedNode) ? ` · ${nodeOperationsLabel(selectedNode)}` : ""}</span>
              {selectedNode.type === "UNRESOLVED" && <p>目标表与字段未解析，不能据此确定实际写入对象。</p>}
              {!!selectedNode.columns?.length && <p><code>{selectedNode.columns.join(", ")}</code></p>}
              {["TRIGGER","PROCEDURE","FUNCTION"].includes(selectedNode.type) && <button type="button" disabled={source?.loading} onClick={() => void openSource()}>查看 SQL</button>}
              {selectedNode.type !== "UNRESOLVED" && <button type="button" disabled={pending} onClick={() => void load(selectedNode.name)}><Search size={14}/>查询此对象</button>}</div>}
            {selectedNode && !evidence.length && <p className="db-rel-empty">该对象没有返回关系证据</p>}
            {evidence.some(({edge}) => /^WRITE_(UPDATE|INSERT|DELETE|MERGE)$/.test(edge.kind)) && <p className="db-rel-proof-note">静态推导，未执行；影响行数未知</p>}
            {evidence.map(({edge, index}) => <Evidence key={index} edge={edge} analysis={analysis} title={edgeTitle(edge)}/>)}
          </div>
        </section>
      </div>}
  </section>;
}
