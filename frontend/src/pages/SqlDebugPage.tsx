import {useEffect,useRef,useState} from "react";
import {Play,Square,Search,Database} from "lucide-react";
import {api,type SqlDebugRow} from "../api/client";
import "./sql-debug.css";
type View={running:boolean;database:string;username:string;startedAt:string|null;message:string|null;total:number;rows:SqlDebugRow[]};
export function SqlDebugPage({csrfToken,windowId,unlockToken}:{csrfToken:string;windowId:string;unlockToken:string}){
 const [view,setView]=useState<View|null>(null),[query,setQuery]=useState(""),[error,setError]=useState(""),[busy,setBusy]=useState(false),[selected,setSelected]=useState<SqlDebugRow|null>(null);
 useEffect(()=>{setSelected(previous=>previous?view?.rows.find(row=>row.id===previous.id)??previous:null);},[view]);
 const request=useRef({version:0,polling:false,busy:false,mounted:true});
 useEffect(()=>{let active=true;request.current.mounted=true;
  const load=async()=>{const state=request.current;if(state.busy||state.polling)return;state.polling=true;const version=state.version;
   try{const next=await api.sqlDebug(csrfToken,windowId,unlockToken);if(active&&version===state.version){setView(next);setError("");}}
   catch(e){if(active&&version===state.version)setError(e instanceof Error?e.message:"观察失败");}
   finally{state.polling=false;}};
  void load();const timer=setInterval(()=>void load(),2500);return()=>{active=false;request.current.mounted=false;request.current.version++;clearInterval(timer);};
 },[csrfToken,windowId,unlockToken]);
 const act=async(action:"start"|"stop")=>{const state=request.current;if(state.busy)return;state.busy=true;state.version++;setBusy(true);setError("");
  try{const next=await api.sqlDebug(csrfToken,windowId,unlockToken,action);if(state.mounted){setView(next);if(action==="start")setSelected(null);}}
  catch(e){if(state.mounted)setError(e instanceof Error?e.message:"观察失败");}finally{state.busy=false;if(state.mounted)setBusy(false);}};
 const rows=(view?.rows??[]).filter(row=>(row.sql+" "+row.parameters+" "+row.nestedSql.filter(Boolean).join(" ")).toLowerCase().includes(query.trim().toLowerCase()));
 return <section className="sql-debug-page"><header className="sql-debug-heading"><h1>SQL 调试 <small>体验版</small></h1><span><Database size={16}/>{view?.database??"当前绑定数据库"}</span></header>
 <div className="sql-debug-toolbar"><button className="primary" onClick={()=>void act("start")} disabled={busy||view?.running}><Play size={15}/>开始观察</button><button onClick={()=>void act("stop")} disabled={busy||!view?.running}><Square size={15}/>停止</button><span className={view?.running?"sql-debug-live":""}>{busy?"正在处理":view?.running?"观察中":"未在观察"}</span><label><Search size={16}/><input aria-label="搜索SQL或参数" value={query} onChange={e=>setQuery(e.target.value)} placeholder="搜索 SQL 或原文参数，例如 2222"/></label><span>{rows.length} / {view?.total??0} 条</span></div>
 {error&&<div role="alert" className="sql-debug-error">{error}</div>}
 <div className="sql-debug-notice">{view?.message??"点击开始观察，再到 HR 系统复现操作。只读取现有监控，不开启数据库跟踪。"}</div>
 <div className="sql-debug-body"><div className="sql-debug-table"><table><thead><tr><th>发生时间</th><th>SQL / 过程调用</th><th>耗时</th><th>观察结果</th></tr></thead><tbody>{rows.map(row=><tr key={row.id} className={selected?.id===row.id?"selected":""} tabIndex={0} onKeyDown={e=>{if(e.key==="Enter")setSelected(row);}} onClick={()=>setSelected(row)}><td>{row.time}</td><td><code>{row.sql}</code></td><td>{row.durationMs.toFixed(2)} ms</td><td>{row.result}</td></tr>)}</tbody></table>{!rows.length&&<div className="sql-debug-empty">{query?"未匹配到已采集文本；未采集或占位参数中的值无法搜索。":view?.running?"等待符合条件的 SQL":"暂无观察记录"}</div>}</div>
 <aside className="sql-debug-detail"><h2>调用详情</h2>{selected?<><dl><dt>会话</dt><dd>{selected.session}</dd><dt>结果</dt><dd>{selected.result}</dd><dt>参数</dt><dd>{selected.parameters}</dd></dl><pre>{selected.sql}</pre>{selected.nestedSql.filter(Boolean).map((sql,i)=><pre key={i}>{sql}</pre>)}</>:<p>选择一条记录查看</p>}</aside></div></section>;
}
