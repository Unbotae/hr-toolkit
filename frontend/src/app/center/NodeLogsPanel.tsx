import { useCallback, useEffect, useRef, useState } from "react";
import { ArrowDownToLine, CirclePause, CirclePlay, RefreshCw } from "lucide-react";
import type { CenterApi, NodeLogChunk, NodeLogCatalog } from "../../api/center";
import { decodeNodeLogBytes } from "../../api/nodeReads";
import { NodeLogHistoryView } from "./NodeLogHistoryView";
import "./node-logs.css";

type LogApi = Pick<CenterApi, "logCatalog" | "logChunk" | "logHistory" | "logReopen">;
type CatalogView = NodeLogCatalog & {
  awaitingSource?: NodeLogCatalog["sources"][number];
  requireSelection?: boolean;
};
const MAX_TEXT = 262_144;
const REOPEN_RETRY_DELAYS = [500, 1000, 2000];

function waitForReplacement(delay: number, signal: AbortSignal) {
  return new Promise<void>(resolve => {
    if (signal.aborted) { resolve(); return; }
    function finish() {
      window.clearTimeout(timer);
      signal.removeEventListener("abort", finish);
      resolve();
    }
    const timer = window.setTimeout(finish, delay);
    signal.addEventListener("abort", finish, { once: true });
  });
}
// Four bytes per displayed character covers both supported encodings, plus a partial character.
const MAX_BYTES = MAX_TEXT * 4 + 4;
function boundedText(text: string): string {
  if (text.length <= MAX_TEXT) return text;
  let start = text.length - MAX_TEXT;
  const first = text.charCodeAt(start);
  if (first >= 0xdc00 && first <= 0xdfff) start++;
  return text.slice(start);
}
function logError(reason: unknown): string {
  const code = (reason as { code?: string })?.code;
  if (code === "SESSION_EXPIRED" || code === "AUTH_REQUIRED") return "登录已失效，请重新登录";
  if (code === "ACCESS_DENIED") return "日志读取未获授权，请刷新服务器清单";
  if (code === "NODE_LOG_SOURCE_PENDING") return "日志已轮转，新文件仍未出现，请稍后刷新来源";
  if (code === "NODE_PROBE_TIMEOUT") return "节点读取超时，请刷新来源后重试";
  if (code === "NODE_IDENTITY_MISMATCH") return "日志结果与当前服务器或来源不一致，请重新读取";
  if (code === "INVALID_NODE_READ") return "日志数据格式无效，请检查节点版本";
  return "日志读取暂不可用，请刷新来源后重试";
}

/** The keyed session owns its decoder and all late-response guards. No legacy or arbitrary-path source. */
export function NodeLogsPanel(props: { nodeId: string; api: LogApi }) {
  return <NodeLogSession key={props.nodeId} {...props} />;
}

function NodeLogSession({ nodeId, api }: { nodeId: string; api: LogApi }) {
  const [catalog, setCatalog] = useState<CatalogView | null>(null), [selected, setSelected] = useState("");
  const [loading, setLoading] = useState(true), [reading, setReading] = useState(false), [paused, setPaused] = useState(false);
  const [text, setText] = useState(""), [error, setError] = useState<string | null>(null);
  const [catalogError, setCatalogError] = useState<string | null>(null);
  const [snapshot, setSnapshot] = useState<NodeLogChunk | null>(null);
  const [encoding, setEncoding] = useState("utf-8"), [wrap, setWrap] = useState(true), [follow, setFollow] = useState(true);
  const [trimmed, setTrimmed] = useState(false), [wasTruncated, setWasTruncated] = useState(false);
  const life = useRef(0), catalogTicket = useRef(0), selectedId = useRef(""), encodingRef = useRef("utf-8");
  const catalogRef = useRef<CatalogView | null>(null);
  const catalogBusy = useRef(false), seenCursors = useRef(new Set<string>());
  const interrupted = useRef(false);
  const stream = useRef({ revision: 0, offset: -1, busy: false, decoder: new TextDecoder(), text: "", raw: new Uint8Array(), fromHead: false });
  const output = useRef<HTMLDivElement>(null);
  const [history, setHistory] = useState(false), [rotation, setRotation] = useState(false);
  const historyMode = useRef(false);
  const reopen = useRef<AbortController>();

  const read = useCallback(async function readChunk(id: string, offset: number, allowReopen = true) {
    if (!id || historyMode.current || stream.current.busy || catalogRef.current?.awaitingSource?.id === id) return;
    const owner = life.current, ticket = stream.current.revision;
    const current = () => !historyMode.current && owner === life.current && ticket === stream.current.revision && id === selectedId.current;
    stream.current.busy = true; interrupted.current = false; setReading(true); setError(null);
    try {
      const result = await api.logChunk(nodeId, id, offset, 4096);
      if (!current()) return;
      if (result.nodeId !== nodeId || result.sourceId !== id) throw Object.assign(new Error(), { code: "NODE_IDENTITY_MISMATCH" });
      if (result.truncated) {
        stream.current.decoder = new TextDecoder(encodingRef.current); stream.current.text = ""; stream.current.raw = new Uint8Array(); setWasTruncated(true);
      }
      const incoming = decodeNodeLogBytes(result.dataBase64);
      const retained = stream.current.raw;
      const raw = new Uint8Array(Math.min(MAX_BYTES, retained.length + incoming.length));
      const incomingStart = Math.max(0, incoming.length - raw.length);
      const retainedLength = raw.length - (incoming.length - incomingStart);
      raw.set(retained.subarray(retained.length - retainedLength));
      raw.set(incoming.subarray(incomingStart), retainedLength);
      stream.current.raw = raw;
      const decoded = stream.current.decoder.decode(incoming, { stream: true });
      const combined = stream.current.text + decoded;
      if (combined.length > MAX_TEXT) setTrimmed(true);
      stream.current.text = boundedText(combined); stream.current.offset = result.nextOffset;
      setText(stream.current.text); setSnapshot(result);
    } catch (reason) {
      if (!current()) return;
      if (allowReopen && (reason as { code?: string })?.code === "NODE_LOG_SOURCE_CHANGED") {
        const controller = new AbortController();
        reopen.current = controller;
        try {
          const active = catalogRef.current;
          const old = active?.sources.find(file => file.id === id);
          if (!active || !old) throw reason;
          let attempt = 0;
          let replacement;
          while (current() && !controller.signal.aborted) {
            try {
              replacement = await api.logReopen(nodeId, id, controller.signal);
              break;
            } catch (pending) {
              const delay = REOPEN_RETRY_DELAYS[attempt++];
              if ((pending as { code?: string })?.code !== "NODE_LOG_SOURCE_PENDING" || delay === undefined) throw pending;
              if (!current() || controller.signal.aborted) return;
              await waitForReplacement(delay, controller.signal);
            }
          }
          if (!replacement) return;
          if (!current()) return;
          const file = replacement.source;
          if (replacement.nodeId !== nodeId || replacement.previousSourceId !== id || file.id === id
            || file.rootId !== old.rootId || file.name !== old.name)
            throw Object.assign(new Error(), { code: "NODE_IDENTITY_MISMATCH" });
          const latest = catalogRef.current;
          if (!latest) throw reason;
          const next = { ...latest, sources: latest.sources.filter(entry => entry.id !== file.id).map(entry => entry.id === id ? file : entry) };
          catalogRef.current = next;
          setCatalog(next);
          selectedId.current = file.id;
          setSelected(file.id);
          ++stream.current.revision;
          stream.current.busy = false;
          stream.current.offset = 0;
          stream.current.decoder = new TextDecoder(encodingRef.current);
          stream.current.raw = new Uint8Array();
          stream.current.text = "";
          stream.current.fromHead = false;
          setText("");
          setSnapshot(null);
          setTrimmed(false);
          setWasTruncated(false);
          setRotation(true);
          void readChunk(file.id, 0, false);
          return;
        } catch (reopenError) {
          if (!current()) return;
          reason = reopenError;
        } finally {
          if (reopen.current === controller) reopen.current = undefined;
        }
      }
      interrupted.current = true;
      setError(logError(reason));
      setPaused(true);
    } finally {
      if (current()) { stream.current.busy = false; setReading(false); }
    }
  }, [api, nodeId]);

  const reset = useCallback((id: string, offset = -1) => {
    if (id === selectedId.current && stream.current.busy) return;
    reopen.current?.abort();
    setRotation(false);
    stream.current.revision++; stream.current.busy = false; stream.current.offset = offset;
    stream.current.decoder = new TextDecoder(encodingRef.current); stream.current.text = ""; stream.current.raw = new Uint8Array(); stream.current.fromHead = offset >= 0;
    selectedId.current = id; setSelected(id); setText(""); setSnapshot(null); setError(null); setReading(false);
    interrupted.current = false;
    setTrimmed(false); setWasTruncated(false);
    if (id) void read(id, offset);
  }, [read]);

  const loadSources = useCallback(async (more = false) => {
    const prior = catalogRef.current, cursor = more ? prior?.nextCursor : null;
    if (catalogBusy.current || (more && !cursor)) return;
    const owner = life.current, ticket = ++catalogTicket.current;
    const current = () => owner === life.current && ticket === catalogTicket.current;
    catalogBusy.current = true; setLoading(true); setCatalogError(null);
    try {
      const result = cursor ? await api.logCatalog(nodeId, cursor) : await api.logCatalog(nodeId);
      if (!current()) return;
      if (result.nodeId !== nodeId) throw Object.assign(new Error(), { code: "NODE_IDENTITY_MISMATCH" });
      if (cursor && result.nextCursor && seenCursors.current.has(result.nextCursor))
        throw Object.assign(new Error(), { code: "INVALID_NODE_READ" });
      if (!cursor) seenCursors.current.clear();
      if (result.nextCursor) seenCursors.current.add(result.nextCursor);
      let page: CatalogView = result;
      if (cursor && prior) {
        const roots = new Map(prior.roots.map(root => [root.id, root]));
        for (const root of result.roots) roots.set(root.id, root);
        const sources = new Map(prior.sources.map(file => [file.id, file]));
        for (const file of result.sources) if (!sources.has(file.id)) sources.set(file.id, file);
        page = { ...result, roots: [...roots.values()], sources: [...sources.values()], truncated: prior.truncated || result.truncated };
      }
      const selected = selectedId.current;
      const old = prior?.sources.find(file => file.id === selected)
        ?? (prior?.awaitingSource?.id === selected ? prior.awaitingSource : undefined);
      const confirmed = page.sources.find(file => file.id === selected)
        ?? (old && page.sources.find(file => file.rootId === old.rootId && file.name === old.name));

      if (old && !confirmed && page.nextCursor && page.roots.some(root => root.id === old.rootId && root.available)) {
        page.awaitingSource = old;
        // Invalidate an in-flight read without dropping the already displayed bytes.
        reopen.current?.abort();
        stream.current.revision++;
        stream.current.busy = false;
        setReading(false);
      } else if (!confirmed && (selected || prior?.requireSelection)) {
        page.requireSelection = true;
      }

      catalogRef.current = page;
      setCatalog(page);
      if (page.awaitingSource) return;
      const next = confirmed ?? (page.requireSelection ? undefined : page.sources[0]);
      if ((next?.id ?? "") !== selected) reset(next?.id ?? "");
      else if (next && (!cursor || prior?.awaitingSource) && interrupted.current) void read(next.id, stream.current.offset);
    } catch (reason) {
      if (!current()) return;
      if ((reason as { code?: string })?.code === "NODE_LOG_CATALOG_CURSOR_EXPIRED") {
        if (prior) {
          const expired = { ...prior, nextCursor: null };
          catalogRef.current = expired; setCatalog(expired);
        }
        setCatalogError("日志目录已失效，请刷新来源后继续查找");
      } else setCatalogError(logError(reason));
    } finally {
      if (current()) { catalogBusy.current = false; setLoading(false); }
    }
  }, [api, nodeId, reset, read]);

  useEffect(() => {
    ++life.current; selectedId.current = ""; catalogBusy.current = false; seenCursors.current.clear();
    catalogRef.current = null; setCatalog(null); reset(""); void loadSources();
    return () => { reopen.current?.abort(); ++life.current; ++stream.current.revision; stream.current.busy = false; };
  }, [loadSources, reset]);
  useEffect(() => {
    if (paused || history) return;
    const timer = window.setInterval(() => { if (selectedId.current) void read(selectedId.current, stream.current.offset); }, 2000);
    return () => window.clearInterval(timer);
  }, [paused, history, read]);
  useEffect(() => { if (follow && output.current) output.current.scrollTop = output.current.scrollHeight; }, [text, follow]);

  const rootName = (id: string) => id === "application" || id === "app" ? "应用日志" : id === "tomcat" ? "Tomcat 日志" : id;
  const awaitingSource = catalog?.awaitingSource?.id === selected ? catalog.awaitingSource : undefined;
  const canRead = !!selected && !awaitingSource;
  const source = canRead ? catalog?.sources.find(file => file.id === selected) : undefined;
  function changeMode(next: boolean) {
    historyMode.current = next;
    reopen.current?.abort();
    ++stream.current.revision;
    stream.current.busy = false;
    setReading(false);
    setHistory(next);
    if (!next && selectedId.current) void read(selectedId.current, stream.current.offset);
  }
  const chooseFile = catalog?.requireSelection && !selected;
  let empty = "暂无可读日志文件";
  if (loading && !catalog) empty = "正在读取日志来源";
  else if (chooseFile) empty = "原日志文件未找到，请重新选择日志文件";
  else if (catalog?.nextCursor && !catalog.sources.length) empty = "当前页暂无可读日志，请继续加载";
  else if (catalog && !catalog.roots.length) empty = "节点尚未配置日志目录";
  else if (catalog && !catalog.sources.length && catalog.roots.some(root => !root.available))
    empty = catalog.roots.filter(root => !root.available).map(root => `${rootName(root.id)} · ${root.message ?? "日志目录不可用"}`).join("；");
  else if (selected) empty = reading && !snapshot ? "正在读取日志" : snapshot?.size === 0 ? "日志文件为空" : "当前片段暂无可显示文本";

  return <section className="node-logs-panel" aria-label="节点日志查看">
    <header className="page-heading"><h1>日志中心</h1><button className="icon-button" type="button" aria-label="刷新日志来源" title="刷新来源" disabled={loading} onClick={() => void loadSources()}><RefreshCw size={17} className={loading ? "is-spinning" : ""} /></button></header>
    <div className="node-log-controls">
      <div className="node-log-source-row"><label>日志文件<select aria-label="日志文件" value={selected} disabled={loading || !catalog?.sources.length} onChange={event => reset(event.target.value)}>
        {!selected && <option value="" disabled>{catalog?.sources.length ? "请选择日志文件" : "暂无可读日志"}</option>}
        {awaitingSource && <option value={awaitingSource.id}>{awaitingSource.name}（待确认）</option>}
        {catalog?.roots.map(root => <optgroup key={root.id} label={rootName(root.id)}>{catalog.sources.filter(file => file.rootId === root.id).map(file => <option key={file.id} value={file.id}>{file.name}</option>)}</optgroup>)}
      </select></label>{catalog?.nextCursor && <button className="center-button" type="button" disabled={loading} onClick={() => void loadSources(true)}>加载更多日志文件</button>}
      <button className="center-button" type="button" aria-pressed={!history} onClick={() => changeMode(false)} disabled={!history}>实时日志</button>
      <button className="center-button" type="button" aria-pressed={history} onClick={() => changeMode(true)} disabled={!source || history}>历史日志</button>
      {!history && <><button className="center-button" type="button" disabled={!canRead || reading} onClick={() => { setPaused(true); reset(selectedId.current, 0); }}>从头读取</button>
      <button className="center-button" type="button" disabled={!canRead || reading} onClick={() => reset(selectedId.current)}>返回末尾</button></>}</div>
      <div className="node-log-toolbar">{!history && <><button className="center-button" type="button" disabled={!canRead || (reading && paused && stream.current.fromHead)} onClick={() => {
        if (paused && stream.current.fromHead) reset(selectedId.current);
        setPaused(!paused);
      }}>{paused ? <CirclePlay size={15} /> : <CirclePause size={15} />}{paused ? "开始跟踪" : "暂停跟踪"}</button>
        <button className="icon-button" type="button" aria-label="读取新内容" title="读取新内容" disabled={!canRead || reading} onClick={() => void read(selectedId.current, stream.current.offset)}><RefreshCw size={16} className={reading ? "is-spinning" : ""} /></button></>}
        <label className="node-log-encoding">文本编码<select aria-label="文本编码" value={encoding} disabled={!canRead || reading} onChange={event => {
          if (stream.current.busy) return;
          encodingRef.current = event.target.value; setEncoding(event.target.value);
          stream.current.decoder = new TextDecoder(event.target.value);
          const decoded = stream.current.decoder.decode(stream.current.raw, { stream: true });
          if (decoded.length > MAX_TEXT) setTrimmed(true);
          stream.current.text = boundedText(decoded); setText(stream.current.text);
        }}><option value="utf-8">UTF-8</option><option value="gb18030">GB18030 / GBK</option></select></label>
        <label><input type="checkbox" checked={wrap} onChange={event => setWrap(event.target.checked)} />自动换行</label>
        {!history && <><label><input type="checkbox" checked={follow} onChange={event => setFollow(event.target.checked)} />跟随滚动</label>
        <button className="icon-button node-log-bottom" type="button" aria-label="滚动到末尾" title="滚动到末尾" disabled={!selected} onClick={() => { if (output.current) output.current.scrollTop = output.current.scrollHeight; }}><ArrowDownToLine size={16} /></button></>}
      </div>
      {(catalogError || (!history && error)) && <p className="center-error" role="alert">{catalogError || (!history && error)}<button className="center-button" type="button" disabled={loading} onClick={() => void loadSources()}>刷新来源</button></p>}
    </div>
    {history ? (source ? <NodeLogHistoryView key={source.id + ":" + encoding} nodeId={nodeId} source={source} api={api} encoding={encoding} wrap={wrap} errorMessage={logError} />
      : <div className="node-log-output node-log-empty" role="status">请选择已确认的日志文件</div>) : <>
    <div className="node-log-output" ref={output} role="region" aria-label="日志内容" tabIndex={0}>{text ? <pre className={wrap ? "node-log-wrap" : undefined}>{text}</pre> : <p className="node-log-empty" role="status">{empty}</p>}</div>
    <footer className="node-log-footer"><span>{awaitingSource ? "请继续加载，确认原日志文件" : error ? "读取已中断" : selected ? paused ? "已暂停" : "正在跟踪" : "等待日志来源"}</span>
      {snapshot && <span>读取至 {snapshot.nextOffset.toLocaleString()} B / 文件 {snapshot.size.toLocaleString()} B</span>}
      {rotation && <span role="status">日志已轮转，正在读取新文件</span>}{wasTruncated && <span>日志已截断，已从头读取</span>}{trimmed && <span>仅保留最近 {MAX_TEXT.toLocaleString()} 个字符</span>}
      {catalog?.truncated && <span>仅显示部分日志来源</span>}
    </footer></>}
  </section>;
}
