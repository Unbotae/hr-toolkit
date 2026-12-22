import { DownloadButton } from "../components/DownloadButton";
import { useCallback, useEffect, useMemo, useState } from "react";
import { CircleStop, Download, ExternalLink, Search, Trash2 } from "lucide-react";
import { api, type HistoryLogFile, type LogSearchHit, type LogSearchView } from "../api/client";

type Props = {
  csrfToken: string;
  onOpenContext: (fileId: string, offset: number) => void;
};

export function LogSearchPanel({ csrfToken, onOpenContext }: Props) {
  const [files, setFiles] = useState<HistoryLogFile[]>([]);
  const [type, setType] = useState("");
  const [dateFrom, setDateFrom] = useState("");
  const [dateTo, setDateTo] = useState("");
  const [keyword, setKeyword] = useState("");
  const [caseSensitive, setCaseSensitive] = useState(false);
  const [exact, setExact] = useState(false);
  const [view, setView] = useState<LogSearchView | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const types = useMemo(() => [...new Set(files.map((file) => file.type))].sort(), [files]);
  const running = view?.state === "RUNNING" || view?.state === "STOPPING";

  useEffect(() => {
    let active = true;
    void api.historyLogFiles().then((response) => {
      if (!active) return;
      setFiles(response.files);
      const dates = response.files.map((file) => file.logDate).filter((value): value is string => Boolean(value)).sort();
      setType((current) => current || [...new Set(response.files.map((file) => file.type))].sort()[0] || "");
      setDateFrom((current) => current || dates[0] || localDate());
      setDateTo((current) => current || dates[dates.length - 1] || localDate());
      setError(null);
    }).catch((reason) => {
      if (active) setError(reason instanceof Error ? reason.message : "日志类型读取失败");
    }).finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, []);

  useEffect(() => {
    if (!view || !running) return;
    const timer = window.setTimeout(() => {
      void api.logSearchView(view.id).then((next) => {
        setView(next);
        setError(next.state === "FAILED" ? next.error || "日志检索失败" : null);
      }).catch((reason) => setError(reason instanceof Error ? reason.message : "检索状态读取失败"));
    }, 250);
    return () => window.clearTimeout(timer);
  }, [running, view]);

  const start = async () => {
    if (!type || !keyword.trim()) return;
    setError(null);
    try {
      const result = await api.startLogSearch({ type, dateFrom, dateTo, keyword: keyword.trim(), caseSensitive, exact }, csrfToken);
      setView(result);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "日志检索失败");
    }
  };
  const stop = async () => {
    if (!view || !running) return;
    try { setView(await api.stopLogSearch(view.id, csrfToken)); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "停止检索失败"); }
  };
  const clear = useCallback(() => {
    setKeyword("");
    setCaseSensitive(false);
    setExact(false);
    setView(null);
    setError(null);
  }, []);
  const download = async (hit: LogSearchHit) => {
    try { downloadBlob(await api.downloadHistoryLog(hit.fileId), hit.fileName); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "日志下载失败"); }
  };

  return <div className="log-search-workbench">
    <div className="search-filterbar">
      <label><span>日志类型</span><select aria-label="检索日志类型" value={type} disabled={loading || running}
        onChange={(event) => setType(event.target.value)}>
        {types.length === 0 && <option value="">暂无类型</option>}
        {types.map((item) => <option key={item} value={item}>{item}</option>)}
      </select></label>
      <label><span>开始日期</span><input aria-label="检索开始日期" type="date" value={dateFrom} disabled={running}
        onChange={(event) => setDateFrom(event.target.value)} /></label>
      <label><span>结束日期</span><input aria-label="检索结束日期" type="date" value={dateTo} disabled={running}
        onChange={(event) => setDateTo(event.target.value)} /></label>
      <label className="search-keyword"><span>关键字</span><div><Search size={15} />
        <input aria-label="检索关键字" value={keyword} disabled={running} placeholder="输入检索内容"
          onChange={(event) => setKeyword(event.target.value)} onKeyDown={(event) => { if (event.key === "Enter") void start(); }} /></div></label>
      <label className="search-check"><input type="checkbox" checked={caseSensitive} disabled={running}
        onChange={(event) => setCaseSensitive(event.target.checked)} />区分大小写</label>
      <label className="search-check"><input type="checkbox" checked={exact} disabled={running}
        onChange={(event) => setExact(event.target.checked)} />整行匹配</label>
      <div className="search-actions">
        <button className="is-primary" aria-label="开始检索" disabled={running || !type || !keyword.trim() || !dateFrom || !dateTo} onClick={() => void start()}><Search size={15} />检索</button>
        <button aria-label="停止检索" disabled={!running} onClick={() => void stop()}><CircleStop size={15} />停止</button>
        <button aria-label="清空检索条件" disabled={running} onClick={clear}><Trash2 size={15} />清空</button>
      </div>
    </div>
    {error && <div className="log-error" role="alert"><span>{error}</span><button onClick={() => setError(null)}>关闭</button></div>}
    <div className="search-results-header">
      <strong>检索结果</strong>
      <span>{view ? `${view.scannedFiles} / ${view.totalFiles} 个文件 · ${view.matches.length} 条命中${view.truncated ? " · 仅显示前 500 条" : ""}` : "尚未检索"}</span>
      {running && <i aria-label="正在检索" />}
    </div>
    <div className="search-result-list">
      {!view && !error && <div className="log-empty">设置条件后开始检索</div>}
      {view && !running && view.matches.length === 0 && <div className="log-empty">没有找到匹配内容</div>}
      {view?.matches.map((hit, index) => <article className="search-result-row" key={`${hit.fileId}:${hit.offset}:${index}`}>
        <div className="search-result-meta"><strong>{hit.fileName}</strong><span>{hit.timestamp || hit.logDate || "未识别时间"}</span><span>第 {hit.lineNumber} 行</span></div>
        <div className="search-result-context">
          {hit.before && <code className="is-context">{hit.before}</code>}
          <code className="is-hit">{hit.line}</code>
          {hit.after && <code className="is-context">{hit.after}</code>}
        </div>
        <div className="search-result-actions">
          <button aria-label="打开上下文" onClick={() => onOpenContext(hit.fileId, hit.offset)}><ExternalLink size={14} />打开上下文</button>
          <DownloadButton aria-label={`下载 ${hit.fileName}`} onClick={() => download(hit)}><Download size={14} />下载文件</DownloadButton>
        </div>
      </article>)}
    </div>
  </div>;
}

function localDate() {
  const now = new Date();
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, "0")}-${String(now.getDate()).padStart(2, "0")}`;
}

function downloadBlob(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = name;
  anchor.click();
  URL.revokeObjectURL(url);
}
