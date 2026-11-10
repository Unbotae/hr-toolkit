import { useEffect, useLayoutEffect, useRef, useState } from "react";
import type { CenterApi, NodeLogHistory } from "../../api/center";
import { SESSION_EXPIRED_EVENT } from "../../api/client";
import { decodeNodeLogBytes, NODE_LOG_HISTORY_PAGE_BYTES as PAGE_BYTES, type NodeLogSource } from "../../api/nodeReads";

const SEARCH_BYTES = 1024 * 1024;
const DOWNLOAD_BYTES = 8 * 1024 * 1024;
const KEEP_PAGES = 4;
const QUERY_LENGTH = 256;

type Pin = Pick<NodeLogHistory, "version" | "size">;
type Page = { start: number; end: number; text: string; eof: boolean };
type Reader = { decoder: TextDecoder; offset: number; eof: boolean };
type Search = { query: string; reader: Reader; remaining: string };
type Match = { before: string; term: string; after: string };

function newReader(encoding: string): Reader {
  return { decoder: new TextDecoder(encoding), offset: 0, eof: false };
}

export function NodeLogHistoryView({ nodeId, source, api, encoding, wrap, errorMessage }: {
  nodeId: string; source: NodeLogSource; api: Pick<CenterApi, "logHistory">;
  encoding: string; wrap: boolean; errorMessage: (reason: unknown) => string;
}) {
  const state = useRef({ reader: newReader(encoding), pin: undefined as Pin | undefined, search: null as Search | null });
  const task = useRef<AbortController>();
  const blocked = useRef(false);
  const [pages, setPages] = useState<Page[]>([]);
  const [index, setIndex] = useState(0);
  const [pin, setPin] = useState<Pin>();
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [expired, setExpired] = useState(false);
  const [query, setQuery] = useState("");
  const [match, setMatch] = useState<Match>();
  const [status, setStatus] = useState("");
  const [canContinue, setCanContinue] = useState(false);
  const output = useRef<HTMLDivElement>(null);
  const highlight = useRef<HTMLElement>(null);

  async function get(offset: number, limit: number, expected: Pin | undefined, signal: AbortSignal) {
    const result = await api.logHistory(nodeId, source.id, offset, limit, expected?.version, signal);
    if (signal.aborted) throw signal.reason;
    if (result.nodeId !== nodeId || result.sourceId !== source.id)
      throw Object.assign(new Error(), { code: "NODE_IDENTITY_MISMATCH" });
    if (expected && (result.version !== expected.version || result.size !== expected.size))
      throw Object.assign(new Error(), { code: "NODE_LOG_HISTORY_CHANGED" });
    return result;
  }

  async function read(reader: Reader, signal: AbortSignal) {
    const result = await get(reader.offset, PAGE_BYTES, state.current.pin, signal);
    const raw = decodeNodeLogBytes(result.dataBase64, PAGE_BYTES);
    const text = reader.decoder.decode(raw, { stream: !result.eof });
    reader.offset = result.nextOffset;
    reader.eof = result.eof;
    return { result, text };
  }

  function run(label: string, action: (signal: AbortSignal) => Promise<void>) {
    if (task.current || blocked.current) return;
    const controller = new AbortController();
    task.current = controller;
    setBusy(label);
    setError("");
    void action(controller.signal).catch(reason => {
      if (controller.signal.aborted) return;
      const code = (reason as { code?: string })?.code;
      const sessionError = code === "SESSION_EXPIRED" || code === "AUTH_REQUIRED" || code === "ACCESS_DENIED";
      if (sessionError) { blocked.current = true; setExpired(true); }
      if (sessionError || code === "NODE_LOG_HISTORY_CHANGED" || code === "NODE_LOG_SOURCE_CHANGED"
        || code === "INVALID_NODE_READ" || code === "NODE_IDENTITY_MISMATCH") {
        state.current.pin = undefined;
        state.current.search = null;
        setPin(undefined);
        setPages([]);
        setMatch(undefined);
        setCanContinue(false);
        setStatus("");
      }
      setError(code === "NODE_LOG_HISTORY_CHANGED" || code === "NODE_LOG_SOURCE_CHANGED"
        ? "文件已变化，请重新读取历史或刷新日志来源"
        : errorMessage(reason));
    }).finally(() => {
      if (task.current !== controller) return;
      task.current = undefined;
      setBusy("");
    });
  }

  function first(keepVersion: boolean) {
    run("正在读取历史日志", async signal => {
      const reader = newReader(encoding);
      if (!keepVersion) state.current.pin = undefined;
      const { result, text } = await read(reader, signal);
      const pin = { version: result.version, size: result.size };
      state.current.reader = reader;
      state.current.pin = pin;
      setPin(pin);
      setPages([{ start: 0, end: result.nextOffset, text, eof: result.eof }]);
      setIndex(0);
    });
  }

  useEffect(() => {
    blocked.current = false;
    first(false);
    const expire = () => {
      task.current?.abort();
      task.current = undefined;
      blocked.current = true;
      state.current.pin = undefined;
      state.current.search = null;
      setExpired(true);
      setBusy("");
      setPin(undefined);
      setPages([]);
      setMatch(undefined);
      setCanContinue(false);
      setStatus("");
      setError("登录已失效，请重新登录");
    };
    window.addEventListener(SESSION_EXPIRED_EVENT, expire);
    return () => {
      window.removeEventListener(SESSION_EXPIRED_EVENT, expire);
      task.current?.abort();
      task.current = undefined;
    };
    // Parent remounts the history session on source, encoding or mode changes.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  useEffect(() => { if (output.current) output.current.scrollTop = 0; }, [pages, index]);
  useLayoutEffect(() => {
    const mark = highlight.current;
    const context = mark?.parentElement;
    if (!mark || !context) return;
    const target = mark.getBoundingClientRect();
    const frame = context.getBoundingClientRect();
    if (target.top < frame.top || target.bottom > frame.bottom) {
      const inset = Math.max(0, (context.clientHeight - target.height) / 2);
      context.scrollTop += target.top - frame.top - inset;
    }
  }, [match]);

  const page = pages[index];
  function next() {
    if (index < pages.length - 1) { setIndex(index + 1); return; }
    run("正在读取下一页", async signal => {
      const { result, text } = await read(state.current.reader, signal);
      const nextPage = { start: result.startOffset, end: result.nextOffset, text, eof: result.eof };
      const retained = [...pages.slice(1 - KEEP_PAGES), nextPage];
      setPages(retained);
      setIndex(retained.length - 1);
    });
  }

  function find(resume: boolean) {
    run("正在查找", async signal => {
      const search = resume && state.current.search ? state.current.search : { query, reader: newReader(encoding), remaining: "" };
      state.current.search = search;
      setMatch(undefined);
      setCanContinue(false);
      setStatus("");
      const start = search.reader.offset;
      for (;;) {
        const position = search.remaining.indexOf(search.query);
        if (position >= 0) {
          const end = position + search.query.length;
          setMatch({ before: search.remaining.slice(Math.max(0, position - 200), position),
            term: search.query, after: search.remaining.slice(end, end + 200) });
          search.remaining = search.remaining.slice(end);
          setStatus("找到匹配");
          setCanContinue(!search.reader.eof || search.remaining.includes(search.query));
          return;
        }
        const overlap = search.query.length - 1;
        search.remaining = overlap > 0 ? search.remaining.slice(-overlap) : "";
        if (search.reader.eof || search.reader.offset - start >= SEARCH_BYTES) break;
        const { text } = await read(search.reader, signal);
        search.remaining += text;
      }
      setStatus(search.reader.eof ? "已查至文件末尾，无更多匹配" : "本次已查找 1 MiB，可继续查找");
      setCanContinue(!search.reader.eof);
    });
  }

  function download() {
    if (!pin || pin.size > DOWNLOAD_BYTES) return;
    run("正在读取完整文件", async signal => {
      const buffer = new ArrayBuffer(pin.size);
      const data = new Uint8Array(buffer);
      let offset = 0;
      do {
        const result = await get(offset, PAGE_BYTES, pin, signal);
        data.set(decodeNodeLogBytes(result.dataBase64, PAGE_BYTES), offset);
        offset = result.nextOffset;
        if (result.eof) break;
      } while (offset < pin.size);
      if (offset !== pin.size || signal.aborted) return;
      const url = URL.createObjectURL(new Blob([buffer], { type: "application/octet-stream" }));
      try {
        const link = document.createElement("a");
        link.href = url;
        link.download = source.name.slice(source.name.lastIndexOf("/") + 1);
        link.click();
      } finally {
        window.setTimeout(() => URL.revokeObjectURL(url), 0);
      }
    });
  }

  return <>
    <div className="node-log-history-tools">
      <div className="node-log-toolbar">
        <button className="center-button" type="button" disabled={!!busy || expired || !page || page.start === 0} onClick={() => first(true)}>第一页</button>
        <button className="center-button" type="button" disabled={!!busy || index === 0} onClick={() => setIndex(index - 1)}>上一页</button>
        <button className="center-button" type="button" disabled={!!busy || !page || page.eof} onClick={next}>下一页</button>
        <button className="center-button" type="button" title="整份文件限 8 MiB" disabled={!!busy || !pin || pin.size > DOWNLOAD_BYTES} onClick={download}>下载完整文件</button>
        {pin && pin.size > DOWNLOAD_BYTES && <span className="node-log-footer">文件超过 8 MiB</span>}
        {error && !expired && <button className="center-button" type="button" disabled={!!busy} onClick={() => first(!!pin)}>重新读取历史</button>}
      </div>
      <form className="node-log-toolbar node-log-search" onSubmit={event => { event.preventDefault(); if (pin && query && !busy) find(false); }}>
        <input type="search" aria-label="查找文本" placeholder="查找文本" maxLength={QUERY_LENGTH} value={query} disabled={expired || !!busy} onChange={event => {
          setQuery(event.target.value);
          setMatch(undefined);
          setCanContinue(false);
          setStatus("");
        }} />
        <button className="center-button" type="submit" disabled={!!busy || !pin || !query}>查找</button>
        {canContinue && <button className="center-button" type="button" disabled={!!busy || !pin} onClick={() => find(true)}>继续查找</button>}
        {status && <span role="status" className="node-log-footer">{status}</span>}
      </form>
      {error && <p className="center-error" role="alert">{error}</p>}
      {match && <pre className="node-log-search-result">{match.before}<mark ref={highlight}>{match.term}</mark>{match.after}</pre>}
    </div>
    <div className="node-log-output" ref={output} role="region" aria-label="历史日志内容" tabIndex={0}>
      {page?.text ? <pre className={wrap ? "node-log-wrap" : undefined}>{page.text}</pre>
        : <p className="node-log-empty">{pin?.size === 0 ? "日志文件为空" : "暂无历史日志内容"}</p>}
    </div>
    <footer className="node-log-footer">
      {busy && <span role="status">{busy}</span>}
      {page && pin && <span>字节 {page.start.toLocaleString()}–{page.end.toLocaleString()} / {pin.size.toLocaleString()} B{page.eof ? " · 已到文件末尾" : ""}</span>}
    </footer>
  </>;
}
