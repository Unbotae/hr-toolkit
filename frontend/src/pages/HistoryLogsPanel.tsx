import { DownloadButton } from "../components/DownloadButton";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ChevronLeft, ChevronRight, Download, RefreshCw, Search, SkipBack, SkipForward,
} from "lucide-react";
import { api, type HistoryLogChunk, type HistoryLogFile, type HistoryLogMatch } from "../api/client";

import type {LogReadClient} from "../features/logs/centerLogClient";

export function HistoryLogsPanel({ target, onTargetOpened, client = api }: {
  client?: LogReadClient;
  target?: { fileId: string; offset: number; line?: string } | null;
  onTargetOpened?: () => void;
}) {
  const initialTarget = useRef(target);
  const pendingSequence = useRef(0);
  const [files, setFiles] = useState<HistoryLogFile[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(target?.fileId ?? null);
  const [requestedOffset, setRequestedOffset] = useState(target?.offset ?? 0);
  const [chunk, setChunk] = useState<HistoryLogChunk | null>(null);
  const [offsetTrail, setOffsetTrail] = useState<number[]>([0]);
  const [typeFilter, setTypeFilter] = useState("all");
  const [dateFilter, setDateFilter] = useState("all");
  const [query, setQuery] = useState("");
  const [caseSensitive, setCaseSensitive] = useState(false);
  const [match, setMatch] = useState<HistoryLogMatch | null>(null);
  const [searchOffset, setSearchOffset] = useState(0);
  const [targetTime, setTargetTime] = useState("");
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const types = useMemo(() => [...new Set(files.map((file) => file.type))], [files]);
  const dates = useMemo(() => [...new Set(files.map((file) => file.logDate ?? "当前"))], [files]);
  const filtered = useMemo(() => files.filter((file) =>
    (typeFilter === "all" || file.type === typeFilter)
    && (dateFilter === "all" || (file.logDate ?? "当前") === dateFilter)), [dateFilter, files, typeFilter]);
  const selected = useMemo(() => files.find((file) => file.id === selectedId) ?? null, [files, selectedId]);
  const selectedIndex = filtered.findIndex((file) => file.id === selectedId);

  const loadFiles = useCallback(async () => {
    setLoading(true);
    try {
      const response = await client.historyLogFiles();
      setFiles(response.files);
      const expected=initialTarget.current;
      if(expected && !response.files.some(file=>file.id===expected.fileId)){
        ++pendingSequence.current;setSelectedId(null);setChunk(null);setError("命中的日志文件已移走或轮转，请重新检索");return;
      }
      setSelectedId((current) => response.files.some((file) => file.id === current)
        ? current : response.files[0]?.id ?? null);
      setError(null);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "历史日志列表读取失败");
    } finally {
      setLoading(false);
    }
  }, [client]);

  const openAt = useCallback(async (fileId: string, offset: number, trail?: number[]) => {
    const seq = ++pendingSequence.current;
    setLoading(true);
    try {
      const result = await client.historyLogChunk(fileId, offset);
      if (seq !== pendingSequence.current) return;
      const expected = initialTarget.current;
      if (expected?.fileId === fileId && expected.offset === offset && expected.line !== undefined) {
        const line = result.content.split(/\r?\n/, 1)[0];
        const excerpt = expected.line;
        if (line !== excerpt && !(excerpt.length === 4003 && excerpt.endsWith("...") && line.startsWith(excerpt.slice(0, 4000)))) {
          setChunk(null);
          throw new Error("日志文件在检索后已变化，请重新检索定位");
        }
      }
      setChunk(result);
      setSelectedId(fileId);
      setOffsetTrail(trail ?? [result.startOffset]);
      setError(null);
    } catch (reason) {
      if (seq === pendingSequence.current) setError(reason instanceof Error ? reason.message : "历史日志读取失败");
    } finally {
      if (seq === pendingSequence.current) setLoading(false);
    }
  }, [client]);

  useEffect(() => { void loadFiles(); }, [loadFiles]);
  useEffect(() => {
    if (selectedId) void openAt(selectedId, requestedOffset, [requestedOffset]);
    else setChunk(null);
  }, [openAt, requestedOffset, selectedId]);
  useEffect(() => {
    if (!target) return;
    initialTarget.current = target;
    setSelectedId(target.fileId);
    setRequestedOffset(target.offset);
    onTargetOpened?.();
  }, [onTargetOpened, target]);
  useEffect(() => {
    if (!initialTarget.current && !loading && files.length > 0 && selectedId && !filtered.some((file) => file.id === selectedId)) {
      setSelectedId(filtered[0]?.id ?? null);
    }
  }, [files.length, filtered, loading, selectedId]);

  const chooseFile = (fileId: string) => {
    initialTarget.current = null;
    setMatch(null);
    setSearchOffset(0);
    setRequestedOffset(0);
    setSelectedId(fileId);
  };
  const nextChunk = () => {
    if (!chunk?.hasNext || !selectedId) return;
    void openAt(selectedId, chunk.nextOffset, [...offsetTrail, chunk.nextOffset]);
  };
  const previousChunk = () => {
    if (offsetTrail.length < 2 || !selectedId) return;
    const nextTrail = offsetTrail.slice(0, -1);
    void openAt(selectedId, nextTrail[nextTrail.length - 1], nextTrail);
  };
  const find = async (forward: boolean) => {
    if (!selectedId || !chunk || !query.trim()) return;
    try {
      const result = await client.findHistoryLog(selectedId, query.trim(),
        forward ? searchOffset : (match?.offset ?? chunk.fileSize), forward, caseSensitive);
      setMatch(result);
      if (!result.found) {
        setError(forward ? "当前文件后方没有更多匹配" : "当前文件前方没有更多匹配");
      } else {
        setError(null);
        setSearchOffset(forward ? result.nextOffset : result.offset);
        if (result.offset < chunk.startOffset || result.offset >= chunk.nextOffset) {
          await openAt(selectedId, result.offset, [...offsetTrail, result.offset]);
        }
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "日志查找失败");
    }
  };
  const jumpTime = async () => {
    if (!selectedId || !targetTime) return;
    try {
      const target = targetTime.replace("T", " ") + (targetTime.length === 16 ? ":00" : "");
      const result = await client.jumpHistoryLogTime(selectedId, target);
      setMatch(null);
      await openAt(selectedId, result.offset, [result.offset]);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "时间定位失败");
    }
  };
  const download = async () => {
    if (!selected) return;
    try {
      const blob = await client.downloadHistoryLog(selected.id);
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement("a");
      anchor.href = url;
      anchor.download = selected.fileName;
      anchor.click();
      URL.revokeObjectURL(url);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "历史日志下载失败");
    }
  };
  const switchFile = (step: number) => {
    const target = filtered[selectedIndex + step];
    if (target) chooseFile(target.id);
  };
  const renderLine = (line: string, index: number) => {
    const needle = query.trim();
    const source = caseSensitive ? line : line.toLocaleLowerCase();
    const target = caseSensitive ? needle : needle.toLocaleLowerCase();
    const at = needle ? source.indexOf(target) : -1;
    return <div className="history-line" key={index}><span>{(chunk?.startLineNumber ?? 1) + index}</span><code>
      {at < 0 ? line : <>{line.slice(0, at)}<mark>{line.slice(at, at + needle.length)}</mark>{line.slice(at + needle.length)}</>}
    </code></div>;
  };

  return <div className="history-workbench">
    <aside className="history-files">
      <div className="history-files__header"><strong>历史文件</strong>
        <button className="icon-button" aria-label="刷新历史日志" onClick={() => void loadFiles()}><RefreshCw size={15} /></button>
      </div>
      <div className="history-filters">
        <select aria-label="日志类型" value={typeFilter} onChange={(event) => setTypeFilter(event.target.value)}>
          <option value="all">全部类型</option>{types.map((type) => <option key={type}>{type}</option>)}
        </select>
        <select aria-label="日志日期" value={dateFilter} onChange={(event) => setDateFilter(event.target.value)}>
          <option value="all">全部日期</option>{dates.map((date) => <option key={date}>{date}</option>)}
        </select>
      </div>
      <div className="history-file-list">
        {loading && files.length === 0 && <div className="log-source-state">正在读取</div>}
        {!loading && filtered.length === 0 && <div className="log-source-state">没有匹配的日志文件</div>}
        {filtered.map((file) => <button key={file.id} className="history-file-item"
          aria-current={file.id === selectedId ? "true" : undefined} onClick={() => chooseFile(file.id)} title={file.path}>
          <span>{file.fileName}</span><small>{formatBytes(file.sizeBytes)}</small>
        </button>)}
      </div>
    </aside>
    <section className="history-viewer">
      <header className="history-viewer__header">
        <div className="log-file"><strong>{selected?.fileName ?? "未选择日志"}</strong>
          <span>{selected ? `${formatBytes(selected.sizeBytes)} · ${formatDate(selected.modifiedAt)}` : ""}</span></div>
        <div className="history-file-nav">
          <button className="icon-button" aria-label="上一个文件" disabled={selectedIndex <= 0} onClick={() => switchFile(-1)}><SkipBack size={15} /></button>
          <span>{selectedIndex >= 0 ? `${selectedIndex + 1} / ${filtered.length}` : `0 / ${filtered.length}`}</span>
          <button className="icon-button" aria-label="下一个文件" disabled={selectedIndex < 0 || selectedIndex >= filtered.length - 1} onClick={() => switchFile(1)}><SkipForward size={15} /></button>
        </div>
      </header>
      <div className="history-toolbar">
        <div className="log-search"><Search size={15} /><input type="search" aria-label="历史日志内查找" placeholder="当前文件查找"
          value={query} onChange={(event) => { setQuery(event.target.value); setMatch(null); setSearchOffset(0); }} />
          <button className="icon-button" aria-label="上一个匹配" disabled={!query.trim()} onClick={() => void find(false)}><ChevronLeft size={15} /></button>
          <button className="icon-button" aria-label="下一个匹配" disabled={!query.trim()} onClick={() => void find(true)}><ChevronRight size={15} /></button>
        </div>
        <label className="log-option"><input type="checkbox" checked={caseSensitive} onChange={(event) => setCaseSensitive(event.target.checked)} />区分大小写</label>
        <div className="history-time"><input type="datetime-local" aria-label="日志定位时间" value={targetTime} onChange={(event) => setTargetTime(event.target.value)} />
          <button disabled={!targetTime} onClick={() => void jumpTime()}>定位</button></div>
        <DownloadButton onClick={() => download()} disabled={!selected}><Download size={16} />下载原文件</DownloadButton>
      </div>
      {error && <div className="log-error" role="alert"><span>{error}</span><button onClick={() => setError(null)}>关闭</button></div>}
      <div className="history-position">
        <span>{match?.found ? `第 ${match.lineNumber} 行` : chunk ? `${formatBytes(chunk.startOffset)} - ${formatBytes(chunk.nextOffset)} / ${formatBytes(chunk.fileSize)}` : ""}</span>
        <div>
          <button aria-label="上一段" disabled={!chunk?.hasPrevious || offsetTrail.length < 2} onClick={previousChunk}><ChevronLeft size={14} />上一段</button>
          <button aria-label="下一段" disabled={!chunk?.hasNext} onClick={nextChunk}>下一段<ChevronRight size={14} /></button>
        </div>
      </div>
      <div className="log-scroll history-scroll">
        {!selected && !loading && <div className="log-empty">选择文件后开始查看</div>}
        {selected && !loading && chunk?.content.length === 0 && <div className="log-empty">当前分段暂无内容</div>}
        {chunk?.content.split(/\r?\n/).filter((line, index, all) => line || index < all.length - 1).map(renderLine)}
      </div>
    </section>
  </div>;
}

function formatBytes(bytes: number) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

function formatDate(timestamp: number) {
  return new Date(timestamp).toLocaleString("zh-CN", { hour12: false });
}
