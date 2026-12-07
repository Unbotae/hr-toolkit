import {useId, useState, type ReactNode} from "react";
import {Copy} from "lucide-react";
import type {SqlDebugNode, SqlDebugRow} from "../api/client";
export function capturedErrors(row: SqlDebugRow): string[] {
  const root = row.errors ?? [];
  return [...root, ...Array.from(new Set((row.nodes ?? []).flatMap(node => node.errors))).filter(text => !root.includes(text))];
}
function mark(text: string, query: string): ReactNode {
  if (!query) return text;
  const result: ReactNode[] = []; let from = 0, at = text.toLowerCase().indexOf(query);
  while (at >= 0) {result.push(text.slice(from, at), <mark key={at}>{text.slice(at, at + query.length)}</mark>); from = at + query.length; at = text.toLowerCase().indexOf(query, from);}
  result.push(text.slice(from)); return result;
}
export function SqlDebugInspector({row, query, onClose, children}: {row: SqlDebugRow; query: string; onClose: () => void; children: ReactNode}) {
  const [tab, setTab] = useState("sql"), [wrap, setWrap] = useState(true), [full, setFull] = useState(false), [chosen, setChosen] = useState("");
  const [copyStatus, setCopyStatus] = useState(""); const prefix = useId(), nodes = row.nodes ?? [];
  const observedEntry = nodes.find(node => node.kind === "ENTRY" && node.sql === row.sql && node.parameters === row.parameters);
  const entry: SqlDebugNode = {parentId:null,kind:"ENTRY",name:"入口 SQL",sql:row.sql,parameters:row.parameters,level:0,count:0,durationMs:row.durationMs,returnValue:"",outputParameters:"",affectedRows:"",errors:[],...observedEntry,id:"__entry"};
  const candidates = [entry, ...nodes.filter(node => node.kind !== "ENTRY" || node.sql !== row.sql || node.parameters !== row.parameters)];
  const direct = !query || [row.sql,row.parameters].join(" ").toLowerCase().includes(query);
  const match = candidates.find(node => [node.name,node.sql,node.parameters,...node.errors].join(" ").toLowerCase().includes(query));
  const selected = candidates.find(node => node.id === chosen) ?? (!direct && match ? match : entry);
  const sql = selected.sql, lines = wrap ? sql.split(/\r\n|\r|\n/) : [sql.replace(/(?:\r\n|\r|\n)[ \t]*/g, " ")];
  const params = selected.parameters.trim() && !/^(未采集|未获取|占位符未还原|无可读|未记录)/.test(selected.parameters.trim()) ? selected.parameters : "";
  const errors = capturedErrors(row);
  const tabs = [{id:"sql",name:params ? "SQL 与参数" : "SQL"}, {id:"chain",name:"调用链",count:nodes.length || 1}, {id:"errors",name:"异常",count:errors.length}, {id:"raw",name:"原始信息"}];
  const copy = async (text: string) => {
    const active = document.activeElement as HTMLElement | null;
    try {
      if (window.isSecureContext && navigator.clipboard?.writeText) await navigator.clipboard.writeText(text);
      else {const input = document.createElement("textarea");input.value = text;input.style.cssText = "position:fixed;left:-10000px;top:0";document.body.append(input);
        try {input.select();if (!document.execCommand("copy")) throw new Error("copy");} finally {input.remove();active?.focus();}}
      setCopyStatus("已复制");
    } catch {setCopyStatus("复制受限，请选中原文复制");}
  };
  const value = (text: string) => mark(text.trim() ? text : "未采集",query);
  return <section className={"sql-debug-inline" + (full ? " is-full" : "")} aria-label="SQL 详情">
    <header className="sql-debug-inline-heading"><strong>{selected.id === "__entry" ? "入口 SQL" : selected.name || selected.kind}</strong><span>{row.time} · {selected.durationMs.toFixed(2)} ms</span><button aria-pressed={full} onClick={() => setFull(!full)}>{full ? "返回" : "完整信息"}</button>{!full && <button onClick={onClose}>收起详情</button>}</header>
    <div className="sql-debug-tabs" role="tablist" aria-label="记录详情">{tabs.map(item =>
      <button key={item.id} role="tab" id={prefix + item.id} aria-controls={prefix + "panel"} aria-selected={tab === item.id}
        onKeyDown={event => {if (!["ArrowLeft","ArrowRight","Home","End"].includes(event.key)) return;event.preventDefault();
          const i = event.key === "Home" ? 0 : event.key === "End" ? tabs.length-1 : (tabs.findIndex(t => t.id === tab)+(event.key === "ArrowRight" ? 1 : -1)+tabs.length)%tabs.length;
          setTab(tabs[i].id);document.getElementById(prefix+tabs[i].id)?.focus();}}
        onClick={() => setTab(item.id)}>{item.name}{item.count !== undefined && <span className={item.id === "errors" && item.count ? "warning" : ""}>{item.count}</span>}</button>)}</div>
    <div className="sql-debug-inline-main" role="tabpanel" id={prefix+"panel"} aria-labelledby={prefix+tab}>
      {tab === "sql" && <div className={"sql-debug-editor-grid" + (params ? " with-parameters" : "")}>
        <section className="sql-debug-editor"><div className="sql-debug-editor-toolbar"><strong>SQL</strong>
          {candidates.length > 1 && <select aria-label="选择已采集 SQL" value={selected.id} onChange={e => {setChosen(e.target.value);setCopyStatus("");}}>{candidates.map(node => <option key={node.id} value={node.id}>{node.id === "__entry" ? "入口 SQL" : node.name || node.kind}</option>)}</select>}
          <div className="sql-debug-editor-actions"><label><input type="checkbox" checked={wrap} onChange={e => setWrap(e.target.checked)}/>自动换行</label><button onClick={() => void copy(sql)}><Copy size={13}/>复制原始 SQL</button></div></div>
          <div className="sql-debug-sql-scroll" role="region" aria-label="SQL 原文" tabIndex={0}><pre className={wrap ? "wrap" : ""}>{sql ? lines.map((line,index) =>
            <span className="sql-debug-code-line" key={index}><code>{mark(line,query)}</code></span>) : "未采集到 SQL 原文"}</pre></div>
        </section>
        {params && <section className="sql-debug-parameters" aria-label="采集到的参数"><div className="sql-debug-editor-toolbar"><strong>采集到的参数</strong><button onClick={() => void copy(params)}><Copy size={13}/>复制</button></div><p>绑定记录中的可读文本片段，未拆分为完整参数。</p><pre tabIndex={0}>{mark(params,query)}</pre></section>}
      </div>}
      {tab === "chain" && <div className="sql-debug-chain-layout">{children}</div>}
      {tab === "errors" && <div className="sql-debug-inspector-scroll">{errors.length ? <><p className="sql-debug-exception-notice">{errors.length} 条异常记录 · 不等同于业务最终失败。</p>{errors.map((text,i) => <pre className="sql-debug-exception" key={i}>{mark(text,query)}</pre>)}</> : <p className="sql-debug-notice">本条记录未采集到异常。</p>}</div>}
      {tab === "raw" && <div className="sql-debug-inspector-scroll"><dl className="sql-debug-raw"><dt>采集时间</dt><dd>{value(row.time)}</dd><dt>会话</dt><dd>{value(row.session)}</dd><dt>观察结果</dt><dd>{value(row.result)}</dd>
        <dt>原生次数</dt><dd>{selected.id === "__entry" ? observedEntry?.count ?? "未采集" : selected.count}</dd><dt>原生层级</dt><dd>{selected.id === "__entry" ? observedEntry?.level ?? "未采集" : selected.level}</dd>
        <dt>参数原文</dt><dd>{value(selected.parameters)}</dd><dt>返回值</dt><dd>{value(selected.returnValue)}</dd><dt>输出参数</dt><dd>{value(selected.outputParameters)}</dd><dt>影响行数</dt><dd>{value(selected.affectedRows)}</dd>
        {selected.relationship && <><dt>调用关系</dt><dd>{value(selected.relationship)}</dd></>}</dl></div>}
    </div>{copyStatus && <div className="sql-debug-copy-status" role="status">{copyStatus}</div>}
  </section>;
}
