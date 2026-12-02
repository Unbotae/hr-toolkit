import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ArrowDownToLine, ChevronDown, ChevronUp, CirclePause, CirclePlay, Download,
  FilePlus2, Flag, RotateCw, Search, X,
} from "lucide-react";
import { api, type LogChunk, type LogSource } from "../api/client";
import { HistoryLogsPanel } from "./HistoryLogsPanel";
import { LogSearchPanel } from "./LogSearchPanel";
import { LogCleanupPanel } from "./LogCleanupPanel";
import "./logs.css";

import type {LogReadClient} from "../features/logs/centerLogClient";

type DisplayLine = { id: number; text: string; marker?: boolean };

const MAX_DISPLAY_LINES = 5000;

export function LogsPage({ csrfToken, unlocked = false, unlockToken = "", windowId = "",
  onRequireUnlock = () => undefined, readClient }: {
  readClient?: LogReadClient; csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
}) {
  const reader = readClient ?? api;
  const [activeTab, setActiveTab] = useState<"realtime" | "history" | "search" | "cleanup">("realtime");
  const [historyTarget, setHistoryTarget] = useState<{ fileId: string; offset: number } | null>(null);
  const [sources, setSources] = useState<LogSource[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [lines, setLines] = useState<DisplayLine[]>([]);
  const [paused, setPaused] = useState(false);
  const [follow, setFollow] = useState(true);
  const [showLineNumbers, setShowLineNumbers] = useState(false);
  const [loadingSources, setLoadingSources] = useState(true);
  const [reading, setReading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [status, setStatus] = useState<string>("等待日志来源");
  const [query, setQuery] = useState("");
  const [matchIndex, setMatchIndex] = useState(0);
  const [customOpen, setCustomOpen] = useState(false);
  const [customPath, setCustomPath] = useState("");
  const [customBusy, setCustomBusy] = useState(false);
  const [customError, setCustomError] = useState("");
  const [markerId, setMarkerId] = useState<number | null>(null);
  const offsetRef = useRef(-1);
  const fileKeyRef = useRef<string | null>(null);
  const readingRef = useRef(false);
  const selectedIdRef = useRef<string | null>(null);
  const nextLineId = useRef(1);
  const scrollerRef = useRef<HTMLDivElement>(null);
  const markerRef = useRef<HTMLDivElement>(null);
  const matchRefs = useRef<Array<HTMLDivElement | null>>([]);

  const selected = useMemo(() => sources.find((source) => source.id === selectedId) ?? null, [sources, selectedId]);
  const groups = useMemo(() => {
    const map = new Map<string, LogSource[]>();
    sources.forEach((source) => map.set(source.group, [...(map.get(source.group) ?? []), source]));
    return [...map.entries()];
  }, [sources]);
  const matchedLineIds = useMemo(() => {
    const normalized = query.trim().toLocaleLowerCase();
    if (!normalized) return [];
    return lines.filter((line) => !line.marker && line.text.toLocaleLowerCase().includes(normalized)).map((line) => line.id);
  }, [lines, query]);

  const appendChunk = useCallback((chunk: LogChunk, replace: boolean) => {
    const incoming = chunk.content.split(/\r?\n/);
    if (incoming[incoming.length - 1] === "") incoming.pop();
    const additions: DisplayLine[] = incoming.map((text) => ({ id: nextLineId.current++, text }));
    if (chunk.reset && chunk.resetReason) {
      additions.unshift({ id: nextLineId.current++, text: chunk.resetReason, marker: true });
    }
    setLines((current) => {
      const combined = replace ? additions : [...current, ...additions];
      return combined.slice(Math.max(0, combined.length - MAX_DISPLAY_LINES));
    });
    offsetRef.current = chunk.endOffset;
    fileKeyRef.current = chunk.fileKey ?? null;
    setStatus(chunk.reset ? chunk.resetReason ?? "已切换日志文件" : "实时跟踪中");
    setError(null);
  }, []);

  const readChunk = useCallback(async (sourceId: string, offset: number, replace: boolean) => {
    if (readingRef.current) return;
    readingRef.current = true;
    setReading(true);
    try {
      const key = fileKeyRef.current;
      const chunk = key && offset >= 0 ? await reader.logChunk(sourceId, offset, key) : await reader.logChunk(sourceId, offset);
      if (selectedIdRef.current === sourceId) appendChunk(chunk, replace);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "日志读取失败");
      setStatus("读取已中断");
    } finally {
      readingRef.current = false;
      setReading(false);
    }
  }, [appendChunk, reader]);

  const loadSources = useCallback(async () => {
    setLoadingSources(true);
    try {
      const view = await reader.logSources();
      setSources((current) => {
        const custom = current.filter((source) => source.custom);
        return [...view.sources, ...custom.filter((item) => !view.sources.some((source) => source.id === item.id))];
      });
      const preferred = view.sources.find((source) => source.label.toLowerCase() === "error")
        ?? view.sources.find((source) => source.label.toLowerCase() === "info")
        ?? view.sources[0];
      setSelectedId((current) => current ?? preferred?.id ?? null);
      setError(null);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "日志来源读取失败");
    } finally {
      setLoadingSources(false);
    }
  }, [reader]);

  useEffect(() => { void loadSources(); }, [loadSources]);
  useEffect(() => { selectedIdRef.current = selectedId; }, [selectedId]);
  useEffect(() => {
    if (!selectedId) return;
    offsetRef.current = -1;
    fileKeyRef.current = null;
    nextLineId.current = 1;
    setLines([]);
    setMarkerId(null);
    setMatchIndex(0);
    void readChunk(selectedId, -1, true);
  }, [selectedId, readChunk]);
  useEffect(() => {
    if (!selectedId || paused) return;
    const timer = window.setInterval(() => void readChunk(selectedId, offsetRef.current, false), 2000);
    return () => window.clearInterval(timer);
  }, [paused, readChunk, selectedId]);
  useEffect(() => {
    if (follow && scrollerRef.current) scrollerRef.current.scrollTop = scrollerRef.current.scrollHeight;
  }, [lines, follow]);
  useEffect(() => {
    setMatchIndex((current) => matchedLineIds.length === 0 ? 0 : Math.min(current, matchedLineIds.length - 1));
  }, [matchedLineIds]);
  useEffect(() => {
    const target = matchRefs.current[matchIndex];
    if (matchedLineIds.length > 0 && target && typeof target.scrollIntoView === "function") {
      target.scrollIntoView({ block: "center" });
    }
  }, [matchIndex, matchedLineIds]);

  const addMarker = () => {
    const id = nextLineId.current++;
    setLines((current) => [...current, { id, text: `标记 ${new Date().toLocaleTimeString("zh-CN", { hour12: false })}`, marker: true }]);
    setMarkerId(id);
  };
  const downloadBlob = (blob: Blob, name: string) => {
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = name;
    anchor.click();
    URL.revokeObjectURL(url);
  };
  const downloadRecent = async () => {
    if (!selected) return;
    try { downloadBlob(await reader.downloadRecentLog(selected.id, 200), `${selected.fileName}.recent-200.txt`); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "日志下载失败"); }
  };
  const downloadAfterMarker = () => {
    if (markerId == null || !selected) return;
    const index = lines.findIndex((line) => line.id === markerId);
    const content = lines.slice(index + 1).filter((line) => !line.marker).map((line) => line.text).join("\n");
    downloadBlob(new Blob([content ? `${content}\n` : ""], { type: "text/plain;charset=utf-8" }), `${selected.fileName}.after-marker.txt`);
  };
  const addCustom = async () => {
    setCustomBusy(true);
    setCustomError("");
    try {
      const source = await reader.validateCustomLog(customPath, csrfToken);
      setSources((current) => [...current.filter((item) => item.id !== source.id), source]);
      setSelectedId(source.id);
      setCustomOpen(false);
      setCustomPath("");
    } catch (reason) {
      setCustomError(reason instanceof Error ? reason.message : "自定义日志校验失败");
    } finally { setCustomBusy(false); }
  };
  const moveMatch = (direction: number) => {
    if (!matchedLineIds.length) return;
    setMatchIndex((current) => (current + direction + matchedLineIds.length) % matchedLineIds.length);
  };
  const renderText = (text: string) => {
    const needle = query.trim();
    if (!needle) return text;
    const lower = text.toLocaleLowerCase();
    const at = lower.indexOf(needle.toLocaleLowerCase());
    if (at < 0) return text;
    return <>{text.slice(0, at)}<mark>{text.slice(at, at + needle.length)}</mark>{text.slice(at + needle.length)}</>;
  };

  let matchCursor = -1;
  return (
    <section className={readClient ? "logs-page logs-embedded" : "logs-page"} aria-label="日志中心">
      {!readClient && <div className="logs-tabs" role="tablist" aria-label="日志功能">
        <button role="tab" aria-selected={activeTab === "realtime"} onClick={() => setActiveTab("realtime")}>实时日志</button>
        <button role="tab" aria-selected={activeTab === "history"} onClick={() => setActiveTab("history")}>历史日志</button>
        <button role="tab" aria-selected={activeTab === "search"} onClick={() => setActiveTab("search")}>日志检索</button>
        <button role="tab" aria-selected={activeTab === "cleanup"} onClick={() => setActiveTab("cleanup")}>清理设置</button>
      </div>}
      {activeTab === "history" ? <HistoryLogsPanel target={historyTarget} onTargetOpened={() => setHistoryTarget(null)} />
        : activeTab === "search" ? <LogSearchPanel csrfToken={csrfToken} onOpenContext={(fileId, offset) => {
          setHistoryTarget({ fileId, offset });
          setActiveTab("history");
        }} /> : activeTab === "cleanup" ? <LogCleanupPanel csrfToken={csrfToken} unlocked={unlocked}
          unlockToken={unlockToken} windowId={windowId} onRequireUnlock={onRequireUnlock} /> : <div className="logs-workbench">
        <aside className="log-sources" aria-label="日志来源">
          <div className="log-sources__header"><strong>日志来源</strong><button className="icon-button" onClick={() => void loadSources()} aria-label="刷新日志来源"><RotateCw size={15} /></button></div>
          <div className="log-sources__list">
            {loadingSources && <div className="log-source-state">正在读取</div>}
            {!loadingSources && sources.length === 0 && <div className="log-source-state">没有可读取的当前日志</div>}
            {groups.map(([group, items]) => <div className="log-source-group" key={group}>
              <div className="log-source-group__label">{group}</div>
              {items.map((source) => <button key={source.id} aria-current={source.id === selectedId ? "true" : undefined}
                className="log-source-item" onClick={() => setSelectedId(source.id)} title={source.path}>
                <span>{source.label}</span><small>{formatBytes(source.sizeBytes)}</small>
              </button>)}
            </div>)}
          </div>
          {<button className="custom-log-button" onClick={() => { setCustomError(""); setCustomOpen(true); }}><FilePlus2 size={15} />添加自定义日志</button>}
        </aside>
        <div className="log-viewer">
          <header className="log-viewer__header">
            <div className="log-file"><strong>{selected?.fileName ?? "未选择日志"}</strong><span title={selected?.path}>{selected?.path ?? ""}</span></div>
            <div className="log-state"><i className={paused ? "is-paused" : ""} />{paused ? "已暂停" : status}{reading && !paused ? " · 读取中" : ""}</div>
          </header>
          <div className="log-toolbar">
            <button title={paused ? "继续" : "暂停"} onClick={() => setPaused((value) => !value)} disabled={!selected}>{paused ? <CirclePlay size={16} /> : <CirclePause size={16} />}{paused ? "继续" : "暂停"}</button>
            <button title="添加标记" onClick={addMarker} disabled={!selected}><Flag size={16} />添加标记</button>
            <button title="返回标记" onClick={() => { if (markerRef.current && typeof markerRef.current.scrollIntoView === "function") markerRef.current.scrollIntoView({ block: "center" }); }} disabled={markerId == null}><ArrowDownToLine size={16} />返回标记</button>
            <div className="log-search"><Search size={15} /><input type="search" aria-label="日志内查找" placeholder="查找" value={query} onChange={(event) => setQuery(event.target.value)} />
              <span>{matchedLineIds.length ? `${matchIndex + 1} / ${matchedLineIds.length}` : "0 / 0"}</span>
              <button className="icon-button" aria-label="上一个匹配" onClick={() => moveMatch(-1)} disabled={!matchedLineIds.length}><ChevronUp size={15} /></button>
              <button className="icon-button" aria-label="下一个匹配" onClick={() => moveMatch(1)} disabled={!matchedLineIds.length}><ChevronDown size={15} /></button>
            </div>
            <button title="下载最近200行" onClick={() => void downloadRecent()} disabled={!selected}><Download size={16} />最近200行</button>
            <button title="下载标记后日志" onClick={downloadAfterMarker} disabled={markerId == null}><ArrowDownToLine size={16} />下载标记后日志</button>
            <label className="log-option" title="自动跟随"><input type="checkbox" checked={follow} onChange={(event) => setFollow(event.target.checked)} />自动跟随</label>
            <label className="log-option" title="显示行号"><input type="checkbox" checked={showLineNumbers} onChange={(event) => setShowLineNumbers(event.target.checked)} />行号</label>
          </div>
          {error && <div className="log-error" role="alert"><span>{error}</span><button onClick={() => selectedId && void readChunk(selectedId, offsetRef.current, false)}>重试</button></div>}
          <div className="log-scroll" ref={scrollerRef} aria-live="off">
            {!selected && !loadingSources && <div className="log-empty">选择日志后开始查看</div>}
            {selected && !reading && lines.length === 0 && !error && <div className="log-empty">当前日志暂无内容</div>}
            {lines.map((line, index) => {
              const matched = !line.marker && matchedLineIds.includes(line.id);
              if (matched) matchCursor++;
              return line.marker ? <div key={line.id} className="log-marker" ref={line.id === markerId ? markerRef : undefined}><span>{line.text}</span></div>
                : <div key={line.id} className={`log-line${matched && matchCursor === matchIndex ? " is-current-match" : ""}`}
                    ref={matched ? (element) => { matchRefs.current[matchCursor] = element; } : undefined}>
                    {showLineNumbers && <span className="log-line__number">{index + 1}</span>}<code>{renderText(line.text)}</code>
                  </div>;
            })}
          </div>
        </div>
      </div>}
      {customOpen && <div className="log-dialog-backdrop" role="presentation">
        <div className="log-dialog" role="dialog" aria-modal="true" aria-labelledby="custom-log-title">
          <div className="log-dialog__header"><strong id="custom-log-title">添加自定义日志</strong><button className="icon-button" aria-label="关闭" onClick={() => setCustomOpen(false)}><X size={17} /></button></div>
          <label>日志文件绝对路径<input aria-label="日志文件绝对路径" value={customPath} onChange={(event) => setCustomPath(event.target.value)} placeholder="/app/example/server.log" autoFocus /></label>
          {customError && <p className="log-error" role="alert">{customError}</p>}
          <div className="log-dialog__actions"><button onClick={() => setCustomOpen(false)}>取消</button><button className="is-primary" disabled={!customPath.trim() || customBusy} onClick={() => void addCustom()}>{customBusy ? "正在验证" : "验证并打开"}</button></div>
        </div>
      </div>}
    </section>
  );
}

function formatBytes(bytes: number) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}
