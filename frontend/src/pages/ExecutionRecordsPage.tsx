import { DownloadButton } from "../components/DownloadButton";
import { useCallback, useEffect, useRef, useState } from "react";
import { ChevronLeft, ChevronRight, Clipboard, Download, FileDown, RefreshCw, Search, X } from "lucide-react";
import { api, type ExecutionRecord, type ExecutionRecordDetail, type ExecutionRecordFilters, type ExecutionRecordPage } from "../api/client";
import "./execution-records.css";

const EMPTY_FILTERS: ExecutionRecordFilters = { from: "", to: "", module: "", operation: "", result: "", executor: "", keyword: "", page: 1, pageSize: 50 };

export function ExecutionRecordsPage() {
  const [draft, setDraft] = useState<ExecutionRecordFilters>(EMPTY_FILTERS);
  const [filters, setFilters] = useState<ExecutionRecordFilters>(EMPTY_FILTERS);
  const [page, setPage] = useState<ExecutionRecordPage | null>(null);
  const [detail, setDetail] = useState<ExecutionRecordDetail | null>(null);
  const [loading, setLoading] = useState(true);
  const [detailLoading, setDetailLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async (next: ExecutionRecordFilters) => {
    setLoading(true); setError(null);
    try { setPage(await api.executionRecords(next)); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "执行记录读取失败"); }
    finally { setLoading(false); }
  }, []);
  useEffect(() => { void load(filters); }, [filters, load]);

  const applyFilters = () => setFilters({ ...draft, page: 1, pageSize: 50 });
  const reset = () => { setDraft(EMPTY_FILTERS); setFilters(EMPTY_FILTERS); };
  const detailRequest = useRef(0);
  const closeDetail = () => {
    detailRequest.current++;
    setDetail(null);
    setDetailLoading(false);
  };
  const openDetail = useCallback(async (id: string) => {
    const request = ++detailRequest.current;
    setDetail(null);
    setDetailLoading(true);
    setError(null);
    try {
      const next = await api.executionRecord(id);
      if (request === detailRequest.current) setDetail(next);
    } catch (reason) {
      if (request === detailRequest.current) setError(reason instanceof Error ? reason.message : "执行记录详情读取失败");
    } finally {
      if (request === detailRequest.current) setDetailLoading(false);
    }
  }, []);
  useEffect(() => {
    const id = new URLSearchParams(window.location.search).get("record");
    if (id) void openDetail(id);
    return () => { detailRequest.current++; };
  }, [openDetail]);
  const downloadBlob = (blob: Blob, name: string) => {
    const url = URL.createObjectURL(blob); const anchor = document.createElement("a");
    anchor.href = url; anchor.download = name; anchor.click(); URL.revokeObjectURL(url);
  };
  const downloadLog = async (record: ExecutionRecord) => {
    try { downloadBlob(await api.downloadExecutionRecordLog(record.id), `${record.id}.log`); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "执行日志下载失败"); }
  };
  const exportRecords = async () => {
    try { downloadBlob(await api.exportExecutionRecords(filters), "execution-records.csv"); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "执行记录导出失败"); }
  };
  const copyId = async (id: string) => {
    try { await navigator.clipboard.writeText(id); }
    catch { setError("操作编号复制失败"); }
  };
  const totalPages = Math.max(1, Math.ceil((page?.total ?? 0) / (page?.pageSize ?? 50)));

  return <section className="records-page" aria-label="执行记录">
    <div className="records-toolbar">
      <label>开始日期<input type="date" aria-label="开始日期" value={draft.from} onChange={(event) => setDraft({ ...draft, from: event.target.value })} /></label>
      <label>结束日期<input type="date" aria-label="结束日期" value={draft.to} onChange={(event) => setDraft({ ...draft, to: event.target.value })} /></label>
      <label>模块<select aria-label="功能模块" value={draft.module} onChange={(event) => setDraft({ ...draft, module: event.target.value })}><option value="">全部</option>{page?.modules.map((value) => <option key={value} value={value}>{moduleLabel(value)}</option>)}</select></label>
      <label>操作<select aria-label="执行操作" value={draft.operation} onChange={(event) => setDraft({ ...draft, operation: event.target.value })}><option value="">全部</option>{page?.operations.map((value) => <option key={value}>{value}</option>)}</select></label>
      <label>结果<select aria-label="执行结果" value={draft.result} onChange={(event) => setDraft({ ...draft, result: event.target.value })}><option value="">全部</option><option value="SUCCEEDED">成功</option><option value="FAILED">失败</option><option value="INTERRUPTED">已中断</option></select></label>
      <label>执行人<select aria-label="执行人" value={draft.executor} onChange={(event) => setDraft({ ...draft, executor: event.target.value })}><option value="">全部</option>{page?.executors.map((value) => <option key={value}>{value}</option>)}</select></label>
      <label className="records-keyword-field">关键字<span className="records-keyword"><Search size={15} aria-hidden="true" /><input aria-label="记录关键字" placeholder="功能、目标、编号" value={draft.keyword} onChange={(event) => setDraft({ ...draft, keyword: event.target.value })} onKeyDown={(event) => { if (event.key === "Enter") applyFilters(); }} /></span></label>
      <div className="records-filter-actions" role="group" aria-label="记录筛选操作">
        <button className="is-primary" onClick={applyFilters}>查询</button>
        <button onClick={reset}>重置</button>
      </div>
      <DownloadButton className="records-export" onClick={() => exportRecords()} disabled={!page?.total}><FileDown size={15} />导出当前结果</DownloadButton>
    </div>
    {error && <div className="records-error" role="alert"><span>{error}</span><button className="icon-button" aria-label="关闭提示" onClick={() => setError(null)}><X size={15} /></button></div>}
    <div className="records-table-wrap">
      <div className="records-table" role="table" aria-label="执行记录列表">
        <div className="records-row records-head" role="row"><span>时间</span><span>功能</span><span>操作</span><span>目标</span><span>执行人</span><span>结果</span><span>耗时</span><span>详情</span></div>
        {loading && <div className="records-state">正在读取执行记录</div>}
        {!loading && page?.records.length === 0 && <div className="records-state">暂无符合条件的执行记录</div>}
        {!loading && page?.records.map((record) => <RecordRow key={record.id} record={record}
          onDetail={() => void openDetail(record.id)} onLog={() => downloadLog(record)} onCopy={() => void copyId(record.id)} />)}
      </div>
    </div>
    <footer className="records-footer"><span>共 {page?.total ?? 0} 条</span><div><button className="icon-button" aria-label="上一页" disabled={(page?.page ?? 1) <= 1} onClick={() => setFilters({ ...filters, page: (page?.page ?? 1) - 1 })}><ChevronLeft size={16} /></button><span>{page?.page ?? 1} / {totalPages}</span><button className="icon-button" aria-label="下一页" disabled={(page?.page ?? 1) >= totalPages} onClick={() => setFilters({ ...filters, page: (page?.page ?? 1) + 1 })}><ChevronRight size={16} /></button></div><button className="icon-button" aria-label="刷新执行记录" onClick={() => void load(filters)}><RefreshCw size={15} /></button></footer>
    {(detail || detailLoading) && <div className="record-drawer-backdrop" role="presentation" onMouseDown={(event) => { if (event.target === event.currentTarget) closeDetail(); }}>
      <aside className="record-drawer" role="dialog" aria-modal="true" aria-label="执行记录详情">
        <header><div><strong>执行记录详情</strong>{detail && <span>{detail.record.id}</span>}</div><button className="icon-button" aria-label="关闭详情" onClick={closeDetail}><X size={17} /></button></header>
        {detailLoading && <div className="records-state">正在读取详情</div>}
        {detail && <RecordDetail detail={detail} onDownload={() => downloadLog(detail.record)} onCopy={() => void copyId(detail.record.id)} />}
      </aside>
    </div>}
  </section>;
}

function RecordRow({ record, onDetail, onLog, onCopy }: { record: ExecutionRecord; onDetail: () => void; onLog: () => Promise<void>; onCopy: () => void }) {
  return <div className="records-row" role="row"><span>{formatDateTime(record.startedAt)}</span><span>{record.feature}</span><strong>{record.operation}</strong><span title={record.target}>{record.target}</span><span>{record.executor}</span><span className={`record-result is-${record.result.toLowerCase()}`}>{resultLabel(record.result)}</span><span>{formatDuration(record.durationMillis)}</span><span className="record-actions"><button aria-label="查看详情" title="查看详情" onClick={onDetail}>详情</button><DownloadButton className="icon-button" aria-label="下载日志" title="下载日志" disabled={!record.logAvailable} onClick={onLog}><Download size={14} /></DownloadButton><button className="icon-button" aria-label="复制操作编号" title="复制操作编号" onClick={onCopy}><Clipboard size={14} /></button></span></div>;
}

function RecordDetail({ detail, onDownload, onCopy }: { detail: ExecutionRecordDetail; onDownload: () => Promise<void>; onCopy: () => void }) {
  const { record } = detail;
  return <div className="record-detail">
    <div className="record-detail__summary"><div><span>结果</span><strong className={`record-result is-${record.result.toLowerCase()}`}>{resultLabel(record.result)}</strong></div><div><span>执行人</span><strong>{record.executor}</strong></div><div><span>耗时</span><strong>{formatDuration(record.durationMillis)}</strong></div></div>
    <section><h3>操作信息</h3><dl><dt>功能</dt><dd>{record.feature}</dd><dt>操作</dt><dd>{record.operation}</dd><dt>目标</dt><dd>{record.target}</dd><dt>开始时间</dt><dd>{formatDateTime(record.startedAt)}</dd><dt>结束时间</dt><dd>{formatDateTime(record.finishedAt)}</dd><dt>结果摘要</dt><dd>{record.summary}</dd>{record.errorCategory && <><dt>错误分类</dt><dd>{record.errorCategory}</dd></>}</dl></section>
    {Object.keys(record.parameters).length > 0 && <section><h3>参数摘要</h3><KeyValues values={record.parameters} /></section>}
    {Object.keys(record.targetSnapshot).length > 0 && <section><h3>目标快照</h3><KeyValues values={record.targetSnapshot} /></section>}
    {record.timeline.length > 0 && <section><h3>阶段时间线</h3><div className="record-timeline">{record.timeline.map((step, index) => <div key={`${step.name}-${index}`}><i className={step.status === "SUCCEEDED" ? "is-success" : "is-failed"} /><div><strong>{step.name}</strong><span>{step.message}</span><small>{formatDateTime(step.occurredAt)}</small></div></div>)}</div></section>}
    <section><div className="record-log__header"><h3>执行日志</h3><div><button onClick={onCopy}><Clipboard size={14} />复制编号</button><DownloadButton onClick={onDownload} disabled={!record.logAvailable}><Download size={14} />下载日志</DownloadButton></div></div><pre className="record-log">{detail.log || "无执行日志"}</pre></section>
  </div>;
}

function KeyValues({ values }: { values: Record<string, string> }) { return <dl>{Object.entries(values).map(([key, value]) => <div key={key}><dt>{key}</dt><dd>{value}</dd></div>)}</dl>; }
function moduleLabel(value: string) { return ({ LOGS: "日志", DATABASE: "数据库", MIDDLEWARE: "中间件", PACKAGE: "程序升级", FILE: "文件", SHELL: "终端", SETTINGS: "设置", SECURITY: "安全" } as Record<string, string>)[value] ?? value; }
function resultLabel(value: string) { return value === "SUCCEEDED" ? "成功" : value === "FAILED" ? "失败" : "已中断"; }
function formatDuration(milliseconds: number) { return milliseconds < 1000 ? `${milliseconds} ms` : milliseconds < 60000 ? `${(milliseconds / 1000).toFixed(1)} s` : `${Math.floor(milliseconds / 60000)}m ${Math.round(milliseconds % 60000 / 1000)}s`; }
function formatDateTime(value: string) { return new Date(value).toLocaleString("zh-CN", { hour12: false }); }
