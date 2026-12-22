import { DownloadButton } from "../components/DownloadButton";
import { ChevronDown, ChevronRight, CircleStop, Database, Download, LoaderCircle, PanelLeftClose,
  PanelLeftOpen, Play, Plus, RefreshCw, RotateCcw, Save, Search, Unplug, X,
  ArrowLeft, ArrowRight } from "lucide-react";
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { api, type DatabaseObjectTree, type DatabaseTerminalView } from "../api/client";
import "./database-terminal.css";
import "./database-terminal-menu.css";

type SqlTab = { id: string; name: string; sql: string };
type ObjectItem = DatabaseObjectTree["groups"][number]["items"][number];
const noop = () => undefined;

export function DatabaseTerminalPage({ csrfToken, unlocked = false, unlockToken = "", windowId = "",
  onRequireUnlock = noop }: {
  csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
}) {
  const [view, setView] = useState<DatabaseTerminalView | null>(null);
  const [tree, setTree] = useState<DatabaseObjectTree | null>(null);
  const [expanded, setExpanded] = useState<Record<string, boolean>>({});
  const [query, setQuery] = useState(""); const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null); const [treeLoading, setTreeLoading] = useState(false);
  const [tabs, setTabs] = useState<SqlTab[]>([{ id: "sql-1", name: "SQL 1", sql: "" }]);
  const [activeId, setActiveId] = useState("sql-1"); const [pageSize, setPageSize] = useState(50);
  const [running, setRunning] = useState(false); const [resultTab, setResultTab] = useState<"result" | "message">("result");
  const [filter, setFilter] = useState(""); const [sortColumn, setSortColumn] = useState<number | null>(null);
  const [sortAsc, setSortAsc] = useState(true); const [treeWidth, setTreeWidth] = useState(252);
  const [treeOpen, setTreeOpen] = useState(true); const [editorPercent, setEditorPercent] = useState(45);
  const [connectionOpen, setConnectionOpen] = useState(false); const [username, setUsername] = useState("");
  const [password, setPassword] = useState(""); const [connecting, setConnecting] = useState(false);
  const [pageLoading, setPageLoading] = useState(false);
  const [exporting, setExporting] = useState(false);
  const [columnWidths, setColumnWidths] = useState<Record<number, number>>({});
  const [objectMenu, setObjectMenu] = useState<{ item: ObjectItem; x: number; y: number } | null>(null);
  const objectMenuRef = useRef<HTMLDivElement>(null);
  const editorRef = useRef<HTMLTextAreaElement>(null);
  const resizeCleanup = useRef<() => void>(noop);
  const currentView = useRef(view);
  currentView.current = view;
  const active = tabs.find((tab) => tab.id === activeId) ?? tabs[0];

  useEffect(() => () => resizeCleanup.current(), []);

  useLayoutEffect(() => {
    if (!objectMenu) return;
    const positionMenu = () => {
      const menu = objectMenuRef.current; if (!menu) return;
      const rect = menu.getBoundingClientRect();
      menu.style.left = `${Math.max(8, Math.min(objectMenu.x, window.innerWidth - rect.width - 8))}px`;
      menu.style.top = `${Math.max(8, Math.min(objectMenu.y, window.innerHeight - rect.height - 8))}px`;
    };
    positionMenu();
    window.addEventListener("resize", positionMenu);
    return () => window.removeEventListener("resize", positionMenu);
  }, [objectMenu]);

  useEffect(() => {
    if (!objectMenu) return;
    const closeOutside = (event: Event) => {
      if (event.target instanceof Node && !objectMenuRef.current?.contains(event.target)) setObjectMenu(null);
    };
    const closeOnEscape = (event: KeyboardEvent) => { if (event.key === "Escape") setObjectMenu(null); };
    document.addEventListener("pointerdown", closeOutside, true);
    document.addEventListener("click", closeOutside, true);
    document.addEventListener("keydown", closeOnEscape, true);
    return () => {
      document.removeEventListener("pointerdown", closeOutside, true);
      document.removeEventListener("click", closeOutside, true);
      document.removeEventListener("keydown", closeOnEscape, true);
    };
  }, [objectMenu]);

  const loadObjects = useCallback(async (search: string) => {
    setTreeLoading(true);
    try { setTree(await api.databaseObjects(search, csrfToken, windowId, unlockToken)); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "数据库对象读取失败"); }
    finally { setTreeLoading(false); }
  }, [csrfToken, unlockToken, windowId]);

  useEffect(() => {
    if (!unlocked) { setLoading(false); onRequireUnlock(); return; }
    let activeEffect = true;
    void api.databaseTerminalStatus(csrfToken, windowId, unlockToken).then(async (status) => {
      let current = status;
      if (!status.connection.connected) current = await api.connectDatabaseTerminal(false, "", "", csrfToken, windowId, unlockToken);
      if (!activeEffect) return; setView(current);
      if (current.result) setPageSize(current.result.pageSize);
      await loadObjects("");
    }).catch((reason) => { if (activeEffect) setError(reason instanceof Error ? reason.message : "数据库终端连接失败"); })
      .finally(() => { if (activeEffect) setLoading(false); });
    return () => { activeEffect = false; };
  }, [csrfToken, loadObjects, onRequireUnlock, unlockToken, unlocked, windowId]);

  const updateSql = (sql: string) => setTabs((items) => items.map((tab) => tab.id === activeId ? { ...tab, sql } : tab));
  const addTab = (sql = "", name?: string) => {
    const id = `sql-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
    setTabs((items) => [...items, { id, name: name ?? `SQL ${items.length + 1}`, sql }]); setActiveId(id);
  };
  const closeTab = (id: string) => {
    if (tabs.length === 1) { updateSql(""); return; }
    const index = tabs.findIndex((tab) => tab.id === id); const next = tabs[index - 1] ?? tabs[index + 1];
    setTabs((items) => items.filter((tab) => tab.id !== id)); if (activeId === id) setActiveId(next.id);
  };
  const selectedSql = () => {
    const editor = editorRef.current; if (!editor) return active.sql.trim();
    return (editor.selectionStart !== editor.selectionEnd ? active.sql.slice(editor.selectionStart, editor.selectionEnd) : active.sql).trim();
  };
  const execute = async () => {
    const sql = selectedSql(); if (!sql) { setError("请输入需要执行的 SQL"); return; }
    setRunning(true); setError(null); setResultTab("result");
    try { setView(await api.executeDatabaseSql(sql, pageSize, csrfToken, windowId, unlockToken)); setColumnWidths({}); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "SQL 执行失败"); }
    finally { setRunning(false); }
  };
  const movePage = async (page: number, nextPageSize?: number) => {
    if (!view?.result || page < 1) return;
    const resultId = view.result.id;
    setPageLoading(true); setError(null);
    try {
      const next = nextPageSize === undefined
        ? await api.databaseResultPage(resultId, page, csrfToken, windowId, unlockToken)
        : await api.databaseResultPage(resultId, page, csrfToken, windowId, unlockToken, nextPageSize);
      if (currentView.current?.result?.id !== resultId) return;
      setView(next);
      if (next.result) setPageSize(next.result.pageSize);
    }
    catch (reason) {
      if (currentView.current?.result?.id === resultId)
        setError(reason instanceof Error ? reason.message : "查询结果分页失败");
    }
    finally { setPageLoading(false); }
  };
  const changePageSize = (size: number) => {
    if (size === pageSize) return;
    if (view?.result?.columns.length) void movePage(1, size);
    else setPageSize(size);
  };
  const downloadExcel = async (sql: string, name: string) => {
    setExporting(true); setError(null);
    try {
      const blob = await api.exportDatabaseQuery(sql, name, csrfToken, windowId, unlockToken);
      downloadBlob(blob, `${name}.xlsx`);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "Excel 导出失败"); }
    finally { setExporting(false); }
  };
  const exportObject = async (item: ObjectItem) => {
    setObjectMenu(null);
    if (item.exportSql) { await downloadExcel(item.exportSql, item.name); return; }
    try {
      const value = await api.databaseObjectDefinition(item.kind, item.name, csrfToken, windowId, unlockToken);
      downloadBlob(new Blob([value.definition], { type: "text/plain;charset=utf-8" }), `${item.name}.sql`);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "对象 SQL 导出失败"); }
  };
  const connect = async (temporary: boolean) => {
    setConnecting(true); setError(null);
    try { const current = await api.connectDatabaseTerminal(temporary, username, password, csrfToken, windowId, unlockToken);
      setView(current); setConnectionOpen(false); setPassword(""); await loadObjects(""); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "数据库连接失败"); }
    finally { setConnecting(false); }
  };
  const openObject = async (item: DatabaseObjectTree["groups"][number]["items"][number]) => {
    if (item.previewSql) { addTab(item.previewSql, item.name); setObjectMenu(null); return; }
    try { const result = await api.databaseObjectDefinition(item.kind, item.name, csrfToken, windowId, unlockToken);
      addTab(result.definition, item.name); setObjectMenu(null); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "对象定义读取失败"); }
  };
  const transaction = async (operation: "mode" | "commit" | "rollback") => {
    try {
      const current = operation === "mode" ? await api.setDatabaseAutoCommit(!view?.connection.autoCommit, csrfToken, windowId, unlockToken)
        : operation === "commit" ? await api.commitDatabaseTransaction(csrfToken, windowId, unlockToken)
          : await api.rollbackDatabaseTransaction(csrfToken, windowId, unlockToken);
      setView(current);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "事务操作失败"); }
  };
  const disconnect = async () => {
    setError(null);
    try { setView(await api.disconnectDatabaseTerminal(csrfToken, windowId, unlockToken)); setTree(null); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "数据库断开失败"); }
  };
  const cancel = async () => {
    setError(null);
    try { setView(await api.cancelDatabaseSql(csrfToken, windowId, unlockToken)); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "停止 SQL 失败"); }
  };

  const visibleRows = useMemo(() => {
    const rows = [...(view?.result?.rows ?? [])]; const text = filter.trim().toLowerCase();
    const filtered = text ? rows.filter((row) => row.some((cell) => String(cell ?? "").toLowerCase().includes(text))) : rows;
    if (sortColumn === null) return filtered;
    return filtered.sort((left, right) => String(left[sortColumn] ?? "").localeCompare(String(right[sortColumn] ?? ""), "zh-CN") * (sortAsc ? 1 : -1));
  }, [filter, sortAsc, sortColumn, view?.result?.rows]);

  const startResize = (event: React.PointerEvent, move: (next: PointerEvent) => void) => {
    event.preventDefault(); resizeCleanup.current();
    const stop = () => {
      document.removeEventListener("pointermove", move);
      document.removeEventListener("pointerup", stop);
      document.removeEventListener("pointercancel", stop);
      resizeCleanup.current = noop;
    };
    resizeCleanup.current = stop;
    document.addEventListener("pointermove", move);
    document.addEventListener("pointerup", stop);
    document.addEventListener("pointercancel", stop);
  };
  const beginTreeResize = (event: React.PointerEvent) => {
    const start = event.clientX; const width = treeWidth;
    startResize(event, (next) => setTreeWidth(Math.max(210, Math.min(420, width + next.clientX - start))));
  };
  const beginPanelResize = (event: React.PointerEvent) => {
    const container = (event.currentTarget.parentElement as HTMLElement); const rect = container.getBoundingClientRect();
    if (rect.height <= 7) return;
    startResize(event, (next) => setEditorPercent(Math.max(25, Math.min(72, (next.clientY - rect.top) / (rect.height - 7) * 100))));
  };
  const beginColumnResize = (event: React.PointerEvent, index: number) => {
    event.preventDefault(); event.stopPropagation();
    const start = event.clientX; const width = columnWidths[index] ?? 150;
    startResize(event, (next) => setColumnWidths((values) => ({
      ...values, [index]: Math.max(80, Math.min(520, width + next.clientX - start)),
    })));
  };

  if (!unlocked) return <div className="db-terminal-locked"><Database size={24} /><strong>数据库终端需要二级密码</strong></div>;
  return <div className="db-terminal-page">
    <header className="db-terminal-topbar">
      <div className="db-connection"><i className={view?.connection.connected ? "is-online" : ""} /><strong>{view?.connection.mode || "未连接"}</strong>
        <span>{view?.connection.host}:{view?.connection.port}</span></div>
      <button type="button" onClick={() => setConnectionOpen(true)}><Database size={14} />切换连接</button>
      <button type="button" onClick={() => void disconnect()} disabled={!view?.connection.connected}><Unplug size={14} />断开</button>
      <span className="db-transaction-state">{view?.connection.autoCommit ? "自动提交" : view?.connection.transactionDirty ? "手动提交 · 有未提交更改" : "手动提交"}</span>
      {loading && <LoaderCircle size={15} className="is-spinning" />}
    </header>
    {error && <div className="db-terminal-error">{error}<button type="button" aria-label="关闭错误" onClick={() => setError(null)}><X size={13} /></button></div>}
    <div className="db-terminal-workspace">
      {treeOpen && <aside className="db-object-pane" style={{ width: treeWidth }}>
        <header><div><strong>{tree?.schema || "数据库对象"}</strong><small>{view?.connection.type}</small></div>
          <button type="button" aria-label="刷新对象树" onClick={() => void loadObjects(query)}><RefreshCw size={14} className={treeLoading ? "is-spinning" : undefined} /></button></header>
        <label className="db-object-search"><Search size={13} /><input value={query} placeholder="搜索对象" onChange={(e) => setQuery(e.target.value)}
          onKeyDown={(e) => { if (e.key === "Enter") void loadObjects(query); }} /></label>
        <div className="db-object-tree">{tree?.groups.map((group) => <section key={group.key}>
          <button type="button" aria-label={`${expanded[group.key] ? "收起" : "展开"}${group.label}`} onClick={() => setExpanded((value) => ({ ...value, [group.key]: !value[group.key] }))}>
            {expanded[group.key] ? <ChevronDown size={14} /> : <ChevronRight size={14} />}<span>{group.label}</span></button>
          {expanded[group.key] && <div>{group.error ? <small>{group.error}</small> : group.items.length === 0 ? <small>无</small>
            : group.items.map((item) => <button type="button" key={`${item.kind}-${item.name}`} title={item.name}
                onContextMenu={(event) => { event.preventDefault(); setObjectMenu({ item, x: event.clientX, y: event.clientY }); }}
                onDoubleClick={() => void openObject(item)} onClick={() => { if (item.previewSql) updateSql(item.previewSql); }}>
                <span>{item.name}</span></button>)}</div>}
        </section>)}</div>
      </aside>}
      {treeOpen && <div className="db-tree-resizer" role="separator" aria-label="调整对象树宽度" aria-orientation="vertical"
        tabIndex={0} aria-valuemin={210} aria-valuemax={420} aria-valuenow={treeWidth} onPointerDown={beginTreeResize}
        onKeyDown={(event) => {
          const next = event.key === "Home" ? 210 : event.key === "End" ? 420
            : event.key === "ArrowLeft" ? treeWidth - 10 : event.key === "ArrowRight" ? treeWidth + 10 : null;
          if (next !== null) { event.preventDefault(); setTreeWidth(Math.max(210, Math.min(420, next))); }
        }} />}
      <main className="db-query-pane">
        <div className="db-query-toolbar">
          <button type="button" className="is-primary" aria-label="执行 SQL" onClick={() => void execute()} disabled={running || pageLoading || !view?.connection.connected}><Play size={14} />执行</button>
          <button type="button" aria-label="停止 SQL" onClick={() => void cancel()} disabled={!running && !view?.connection.executing}><CircleStop size={14} />停止</button>
          <span className="db-toolbar-divider" />
          <button type="button" onClick={() => void transaction("mode")} disabled={Boolean(view?.connection.transactionDirty)}>{view?.connection.autoCommit ? "自动提交" : "手动提交"}</button>
          <button type="button" onClick={() => void transaction("commit")} disabled={view?.connection.autoCommit || !view?.connection.transactionDirty}><Save size={14} />提交</button>
          <button type="button" onClick={() => void transaction("rollback")} disabled={view?.connection.autoCommit || !view?.connection.transactionDirty}><RotateCcw size={14} />回滚</button>
          <button type="button" className="db-tree-toggle" aria-label={treeOpen ? "收起对象树" : "展开对象树"} onClick={() => setTreeOpen((value) => !value)}>
            {treeOpen ? <PanelLeftClose size={15} /> : <PanelLeftOpen size={15} />}</button>
        </div>
        <div className="db-editor-results" style={{ gridTemplateRows: `minmax(0, ${editorPercent}fr) 7px minmax(0, ${100 - editorPercent}fr)` }}>
          <section className="db-editor-pane">
            <div className="db-sql-tabs">{tabs.map((tab) => <button type="button" className={tab.id === activeId ? "is-active" : ""} key={tab.id} onClick={() => setActiveId(tab.id)}>
              <span>{tab.name}</span><X size={11} onClick={(event) => { event.stopPropagation(); closeTab(tab.id); }} /></button>)}
              <button type="button" aria-label="新建 SQL 页" onClick={() => addTab()}><Plus size={14} /></button></div>
            <textarea ref={editorRef} aria-label="SQL 编辑器" value={active.sql} onChange={(e) => updateSql(e.target.value)} spellCheck={false} />
          </section>
          <div className="db-horizontal-resizer" role="separator" aria-label="调整编辑器与结果高度" aria-orientation="horizontal"
            tabIndex={0} aria-valuemin={25} aria-valuemax={72} aria-valuenow={editorPercent} onPointerDown={beginPanelResize}
            onKeyDown={(event) => {
              const next = event.key === "Home" ? 25 : event.key === "End" ? 72
                : event.key === "ArrowUp" ? editorPercent - 5 : event.key === "ArrowDown" ? editorPercent + 5 : null;
              if (next !== null) { event.preventDefault(); setEditorPercent(Math.max(25, Math.min(72, next))); }
            }}><i /></div>
          <section className="db-results-pane">
            <header><div><button type="button" className={resultTab === "result" ? "is-active" : ""} onClick={() => setResultTab("result")}>结果</button>
              <button type="button" className={resultTab === "message" ? "is-active" : ""} onClick={() => setResultTab("message")}>消息</button></div>
              {resultTab === "result" && <><label><Search size={12} /><input value={filter} placeholder="筛选当前页" onChange={(e) => setFilter(e.target.value)} /></label>
                <select aria-label="每页条数" value={pageSize} disabled={loading || running || pageLoading || view?.connection.executing} onChange={(e) => changePageSize(Number(e.target.value))}><option value={50}>50 行</option><option value={100}>100 行</option><option value={200}>200 行</option></select>
                <DownloadButton type="button" aria-label="导出 Excel" disabled={exporting || !view?.result?.columns.length} onClick={() => downloadExcel(view?.result?.sql ?? "", "query-result")}><Download size={13} />{exporting ? "正在导出" : "导出 Excel"}</DownloadButton></>}</header>
            {resultTab === "message" ? <pre className={`db-result-message is-${view?.result?.status.toLowerCase()}`}>{view?.result ? `${view.result.message}\n语句 ${view.result.statementIndex}/${view.result.statementCount}\n耗时 ${view.result.durationMillis} ms${view.result.errorState ? `\nSQLState ${view.result.errorState} · 错误码 ${view.result.errorCode}` : ""}` : "暂无执行消息"}</pre>
              : <div className="db-result-table-wrap">{view?.result?.columns.length ? <table className="db-result-table" style={{ width: view.result.columns.reduce((sum, _column, index) => sum + (columnWidths[index] ?? 150), 0) }}><thead><tr>{view.result.columns.map((column, index) => <th key={`${column.name}-${index}`} style={{ width: columnWidths[index] ?? 150 }} onClick={() => { if (sortColumn === index) setSortAsc((value) => !value); else { setSortColumn(index); setSortAsc(true); } }}>
                <b>{column.name}</b><small>{column.type}</small><i role="separator" aria-label={`调整 ${column.name} 列宽`} onPointerDown={(event) => beginColumnResize(event, index)} /></th>)}</tr></thead><tbody>{visibleRows.map((row, rowIndex) => <tr key={rowIndex}>{row.map((cell, cellIndex) => <td key={cellIndex} style={{ width: columnWidths[cellIndex] ?? 150 }} title={cell === null ? "NULL" : String(cell)}>{cell === null ? <em>NULL</em> : String(cell)}</td>)}</tr>)}</tbody></table>
                : <div className="db-result-empty">{running ? <><LoaderCircle size={17} className="is-spinning" />正在执行</> : "执行查询后在此显示结果"}</div>}</div>}
            <footer><span>{view?.result ? `${view.result.rows.length} 行 · ${view.result.durationMillis} ms` : ""}</span>
              <div className="db-result-pagination"><button type="button" aria-label="上一页" disabled={running || pageLoading || view?.connection.executing || !view?.result || view.result.page <= 1} onClick={() => void movePage((view?.result?.page ?? 1) - 1)}><ArrowLeft size={12} /></button>
                <span>第 {view?.result?.page ?? 1} 页</span><button type="button" aria-label="下一页" disabled={running || pageLoading || view?.connection.executing || !view?.result?.hasMore} onClick={() => void movePage((view?.result?.page ?? 1) + 1)}><ArrowRight size={12} /></button></div></footer>
          </section>
        </div>
      </main>
    </div>
    {objectMenu && <div ref={objectMenuRef} className="db-object-menu" style={{ left: objectMenu.x, top: objectMenu.y }} onMouseLeave={() => setObjectMenu(null)}>
      <strong title={objectMenu.item.name}>{objectMenu.item.name}</strong>
      <button type="button" onClick={() => void openObject(objectMenu.item)}>{objectMenu.item.previewSql ? "打开查询" : "查看定义"}</button>
      <DownloadButton type="button" onClick={() => exportObject(objectMenu.item)}>{objectMenu.item.exportSql ? "导出完整 Excel" : "导出 SQL"}</DownloadButton>
    </div>}
    {connectionOpen && <div className="operation-dialog-backdrop"><div className="operation-dialog db-connect-dialog" role="dialog" aria-modal="true" aria-label="切换数据库连接">
      <h2>切换数据库连接</h2><div className="db-connect-default"><Database size={16} /><span><strong>{view?.connection.database}</strong><small>{view?.connection.host}:{view?.connection.port}</small></span>
        <button type="button" onClick={() => void connect(false)} disabled={connecting}>使用应用连接</button></div>
      <label>数据库账号<input value={username} onChange={(e) => setUsername(e.target.value)} /></label><label>数据库密码<input type="password" value={password} onChange={(e) => setPassword(e.target.value)} /></label>
      <div><button type="button" onClick={() => setConnectionOpen(false)}>取消</button><button type="button" className="primary" onClick={() => void connect(true)} disabled={connecting || !username || !password}>{connecting ? "正在连接" : "临时连接"}</button></div>
    </div></div>}
  </div>;
}

function downloadBlob(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob); const anchor = document.createElement("a");
  anchor.href = url; anchor.download = name; anchor.click(); URL.revokeObjectURL(url);
}
