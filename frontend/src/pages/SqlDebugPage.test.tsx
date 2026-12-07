import {render,screen,fireEvent,waitFor,within} from "@testing-library/react";
import {afterEach,it,expect,vi} from "vitest";
import {api} from "../api/client";
import {SqlDebugPage} from "./SqlDebugPage";

const node = (id:string,parentId:string|null,name:string,level:number,extra={}) => ({
 id,parentId,name,level,kind:"PROCEDURE",sql:`call ${name}(?)`,count:7,durationMs:12.34,
 parameters:"",returnValue:"",outputParameters:"",affectedRows:"",errors:[],...extra,
});
const captured = () => ({running:false,database:"TEST",username:"TEST",startedAt:null,message:null,total:2,coverage:["输出值未采集"],rows:[
 {id:"tree",time:"10:20",session:"42",sql:"call payroll(?)",parameters:"占位符未还原",durationMs:20,
 result:"已结束（成败、提交状态未采集）",nestedSql:[],nodes:[
 node("root",null,"payroll",0),node("child","root","calculate",1),
 node("leaf","child","employee_lookup",2,{errors:["DM-2222 native failure"],parameters:"可读片段：customer-2222"}),
 node("other","root","unrelated",1),
 ]},
 {id:"legacy",time:"10:21",session:"43",sql:"select legacy",parameters:"未采集",durationMs:3,result:"执行中",nestedSql:["legacy-fragment"]},
]});

it("keeps the original SQL and inspector settings across single-line and full-page views", async () => {
 const view=captured(), sql="SELECT A01\r\n   FROM A\nWHERE id = ?";
 view.rows[0].sql=sql;
 vi.spyOn(api,"sqlDebug").mockResolvedValue(view);
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="u"/>);
 fireEvent.click(await screen.findByRole("button",{name:"展开记录 1"}));
 const original=screen.getByRole("region",{name:"SQL 原文"});
 expect(original.querySelectorAll("code")).toHaveLength(3);
 fireEvent.click(screen.getByLabelText("自动换行"));
 expect(original.querySelectorAll("code")).toHaveLength(1);
 expect(original).toHaveTextContent("SELECT A01 FROM A WHERE id = ?");
 const raw=screen.getByRole("tab",{name:"原始信息"});
 fireEvent.click(raw);
 fireEvent.click(screen.getByRole("button",{name:"完整信息"}));
 fireEvent.click(screen.getByRole("button",{name:"返回"}));
 expect(raw).toHaveAttribute("aria-selected","true");
 fireEvent.click(screen.getByRole("tab",{name:"SQL"}));
 expect(screen.getByLabelText("自动换行")).not.toBeChecked();
 expect(screen.getByRole("button",{name:"收起记录 1"})).toBeInTheDocument();
});

it.each([
 ["ENTRY","入口","入口参数原文"],
 ["METHOD","过程或函数","子调用参数"],
 ["SQL","内部SQL","子调用参数"],
 ["DYNAMIC SQL","动态SQL","子调用参数"],
])("localizes native kind %s without inferring routine subtype and distinguishes parameter source",async(kind,label,parametersLabel)=>{
 const entry=node("entry",null,"entry_name",0,{kind:"ENTRY"});
 const target=kind==="ENTRY"?entry:node("target","entry","native_name",1,{kind});
 vi.spyOn(api,"sqlDebug").mockResolvedValue({...captured(),rows:[{...captured().rows[0],nodes:kind==="ENTRY"?[entry]:[entry,target]}]});
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 fireEvent.click(await screen.findByRole("button",{name:/call payroll/}));fireEvent.click(screen.getByRole("tab",{name:/调用链/}));
 const tree=screen.getByRole("tree");
 expect(within(tree).getByText(label)).toBeInTheDocument();
 fireEvent.click(within(tree).getByText(target.name));
 const detail=screen.getByRole("region",{name:"节点详情"});
 expect(within(detail).getByText(label)).toBeInTheDocument();
 expect(within(detail).getByRole("heading",{name:parametersLabel})).toBeInTheDocument();
 expect(within(detail).queryByText(kind)).not.toBeInTheDocument();
 fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:label}});
 expect(within(screen.getByRole("table",{name:"SQL 采集记录"})).getByRole("button",{name:/call payroll/})).toBeInTheDocument();
 expect(within(screen.getByRole("tree")).getByText(label).tagName).toBe("MARK");
});

it("shows two tree levels by default and expands real children with native aggregate metrics",async()=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue(captured());
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 fireEvent.click(await screen.findByRole("button",{name:/call payroll/}));fireEvent.click(screen.getByRole("tab",{name:/调用链/}));
 const tree=screen.getByRole("tree",{name:"调用树"});
 expect(within(tree).getByText("payroll")).toBeInTheDocument();
 expect(within(tree).getByText("calculate")).toBeInTheDocument();
 expect(within(tree).queryByText("employee_lookup")).not.toBeInTheDocument();
 fireEvent.click(screen.getByRole("button",{name:"展开 calculate"}));
 expect(within(tree).getByText("employee_lookup")).toBeInTheDocument();
 fireEvent.click(within(tree).getByText("employee_lookup"));
 const detail=screen.getByRole("region",{name:"节点详情"});
 expect(within(detail).getByText("7")).toBeInTheDocument();
 expect(within(detail).getByText("12.34 ms")).toBeInTheDocument();
 expect(within(detail).getByText("DM-2222 native failure")).toBeInTheDocument();
 expect(within(detail).getAllByText("未采集")).toHaveLength(3);
 expect(screen.getByRole("table",{name:"SQL 采集记录"})).toBeInTheDocument();
 fireEvent.click(screen.getByRole("button",{name:"收起 calculate"}));
 expect(within(tree).queryByText("employee_lookup")).not.toBeInTheDocument();
});

it.each(["employee_lookup","DM-2222","customer-2222"])("searches child text %s, retains ancestors, and highlights literal matches",async query=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue(captured());
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 await screen.findByText("select legacy");
 fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:query}});
 expect(screen.queryByText("select legacy")).not.toBeInTheDocument();
 fireEvent.click(screen.getByRole("button",{name:/call payroll/}));fireEvent.click(screen.getByRole("tab",{name:/调用链/}));
 const tree=screen.getByRole("tree",{name:"调用树"});
 expect(within(tree).getByText("payroll")).toBeInTheDocument();
 expect(within(tree).getByText("calculate")).toBeInTheDocument();
 expect(within(tree).getAllByText("employee_lookup").length).toBeGreaterThan(0);
 expect(within(tree).queryByText("unrelated")).not.toBeInTheDocument();
 fireEvent.click(within(tree).getByRole("button",{name:/employee_lookup/}));
 const detail=screen.getByRole("region",{name:"节点详情"});
 expect(detail.querySelector("mark")?.textContent?.toLowerCase()).toContain(query.toLowerCase());
 fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:"DM-2.*"}});
 expect(screen.getByText(/未匹配到已采集文本/)).toBeInTheDocument();
 expect(screen.queryByRole("treeitem")).not.toBeInTheDocument();
});

it("falls back to the legacy request without inventing nested calls, outputs, counts or commit status",async()=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue(captured());
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 fireEvent.click(await screen.findByRole("button",{name:/select legacy/}));fireEvent.click(screen.getByRole("tab",{name:/调用链/}));
 expect(screen.getAllByRole("treeitem")).toHaveLength(1);
 const detail=screen.getByRole("region",{name:"节点详情"});
 expect(within(detail).getByRole("heading",{name:"入口参数原文"})).toBeInTheDocument();
 expect(within(detail).getAllByText("未采集").length).toBeGreaterThanOrEqual(5);
 expect(within(detail).getByText("legacy-fragment")).toBeInTheDocument();
 expect(within(detail).queryByText("提交成功")).not.toBeInTheDocument();
});

it("restores manual expansion after clearing search and supports expand/collapse all",async()=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue(captured());
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 fireEvent.click(await screen.findByRole("button",{name:/call payroll/}));fireEvent.click(screen.getByRole("tab",{name:/调用链/}));
 fireEvent.click(screen.getByRole("button",{name:"收起 payroll"}));
 const tree=screen.getByRole("tree",{name:"调用树"});
 expect(within(tree).queryByText("calculate")).not.toBeInTheDocument();
 fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:"employee_lookup"}});
 expect(within(tree).getAllByText("employee_lookup").length).toBeGreaterThan(0);
 fireEvent.click(screen.getByRole("button",{name:"清空搜索"}));
 expect(within(tree).queryByText("calculate")).not.toBeInTheDocument();
 fireEvent.click(screen.getByRole("button",{name:"展开全部"}));
 expect(within(tree).getByText("employee_lookup")).toBeInTheDocument();
 fireEvent.click(screen.getByRole("button",{name:"收起全部"}));
 expect(within(tree).queryByText("calculate")).not.toBeInTheDocument();
});

it("displays observed output values, zero affected rows, coverage and native zero metrics verbatim",async()=>{
 const data=captured();
 data.rows[0].nodes![0]={...data.rows[0].nodes![0],returnValue:"observed-return",outputParameters:"out-code=0",affectedRows:"0",count:0,durationMs:0};
 vi.spyOn(api,"sqlDebug").mockResolvedValue(data);
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 fireEvent.click(await screen.findByRole("button",{name:/call payroll/}));fireEvent.click(screen.getByRole("tab",{name:/调用链/}));
 const detail=screen.getByRole("region",{name:"节点详情"});
 expect(within(detail).getByText("observed-return")).toBeInTheDocument();
 expect(within(detail).getByText("out-code=0")).toBeInTheDocument();
 expect(within(detail).getByText("0.00 ms")).toBeInTheDocument();
 expect(screen.getByText("输出值未采集")).toBeInTheDocument();
 expect(within(detail).getByText("已结束（成败、提交状态未采集）")).toBeInTheDocument();
});

it("shows global coverage, searchable root exceptions and uncertain native parent relationships without failure badges",async()=>{
 const data={...captured(),coverage:["监控覆盖不完整"],rows:[{...captured().rows[0],errors:["native-handled-444"],nodes:[
  node("root",null,"入口 SQL",0,{kind:"ENTRY"}),
  node("native","root","P_OUTER",4,{kind:"METHOD",relationship:"父调用未采集，列于入口下"}),
 ]}]};
 vi.spyOn(api,"sqlDebug").mockResolvedValue(data);
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 await screen.findByText("监控覆盖不完整");
 fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:"native-handled-444"}});
 fireEvent.click(screen.getByRole("button",{name:/call payroll/}));fireEvent.click(screen.getByRole("tab",{name:/调用链/}));
 expect(screen.getByRole("region",{name:"入口异常记录"})).toHaveTextContent("native-handled-444");
 expect(screen.getByText("异常记录不代表最终失败；提交状态未采集。")).toBeInTheDocument();
 fireEvent.click(screen.getByRole("button",{name:"清空搜索"}));
 fireEvent.click(within(screen.getByRole("tree")).getByText("P_OUTER"));
 const detail=screen.getByRole("region",{name:"节点详情"});
 expect(within(detail).getByText("父调用未采集，列于入口下")).toBeInTheDocument();
 expect(within(detail).getByText("过程或函数")).toBeInTheDocument();
 expect(screen.queryByText("执行失败")).not.toBeInTheDocument();
});

it("reports backend capture failure separately from native SQL exceptions",async()=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue({...captured(),failed:true,message:"观察连接中断，请重新验证绑定"});
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 expect(await screen.findByRole("alert")).toHaveTextContent("观察连接中断");
 expect(screen.getByRole("button",{name:"停止"})).toBeDisabled();
});

it("supports arrow-key tree selection, expansion and return to the parent",async()=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue(captured());
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 fireEvent.click(await screen.findByRole("button",{name:/call payroll/}));fireEvent.click(screen.getByRole("tab",{name:/调用链/}));
 const tree=screen.getByRole("tree");
 const selectRoot=within(tree).getByRole("button",{name:/payroll PROCEDURE/});
 selectRoot.focus();
 fireEvent.keyDown(selectRoot,{key:"ArrowDown"});
 expect(screen.getByRole("region",{name:"节点详情"}).querySelector("h3")).toHaveTextContent("calculate");
 fireEvent.keyDown(document.activeElement!,{key:"ArrowRight"});
 expect(within(tree).getByText("employee_lookup")).toBeInTheDocument();
 fireEvent.keyDown(document.activeElement!,{key:"ArrowRight"});
 expect(screen.getByRole("region",{name:"节点详情"}).querySelector("h3")).toHaveTextContent("employee_lookup");
 fireEvent.keyDown(document.activeElement!,{key:"ArrowLeft"});
 expect(screen.getByRole("region",{name:"节点详情"}).querySelector("h3")).toHaveTextContent("calculate");
});
afterEach(()=>vi.restoreAllMocks());
it("searches literal parameters and keeps uncertain execution results explicit",async()=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue({running:false,database:"TEST",username:"TEST",startedAt:null,message:null,total:2,rows:[{id:"1",time:"now",session:"1",sql:"call calc('2222')",nestedSql:[],durationMs:2,result:"已结束（成败、提交状态未采集）",parameters:"占位符未还原"},{id:"2",time:"now",session:"2",sql:"select 3333",nestedSql:[],durationMs:1,result:"执行中",parameters:"未采集"}]});
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 await screen.findByText("call calc('2222')");fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:"2222"}});
 expect(screen.queryByText("select 3333")).not.toBeInTheDocument();fireEvent.click(screen.getByRole("button",{name:/call calc/}));expect(screen.queryByRole("region",{name:"采集到的参数"})).not.toBeInTheDocument();fireEvent.click(screen.getByRole("tab",{name:"原始信息"}));expect(screen.getByText("占位符未还原")).toBeInTheDocument();
 fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:"2.*"}});expect(screen.getByText(/未匹配到已采集文本/)).toBeInTheDocument();
});
it("reports start failures without pretending observation has started",async()=>{
 const request=vi.spyOn(api,"sqlDebug").mockResolvedValue({running:false,database:"TEST",username:"TEST",startedAt:null,message:null,total:0,rows:[]});
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);await screen.findByText("TEST");request.mockRejectedValue(new Error("数据库未开启历史监控"));fireEvent.click(screen.getByText("开始观察"));await waitFor(()=>expect(screen.getByRole("alert")).toHaveTextContent("未开启"));expect(screen.getByText("停止")).toBeDisabled();
});
it("searches captured readable bind fragments even when SQL only has a placeholder",async()=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue({running:false,database:"TEST",username:"TEST",startedAt:null,message:null,total:1,rows:[{id:"bind",time:"now",session:"1",sql:"call calc(?)",nestedSql:["nested-key-only"],durationMs:1,result:"执行中",parameters:"可读文本片段：2222-customer"}]});
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);await screen.findByText("call calc(?)");fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:"2222"}});expect(screen.getByText("call calc(?)")).toBeInTheDocument();
 fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:"nested-key-only"}});expect(screen.getByText("call calc(?)")).toBeInTheDocument();
});
it("does not let a late initial poll overwrite an explicit start",async()=>{
 let resolve!:(value:Awaited<ReturnType<typeof api.sqlDebug>>)=>void;
 const empty={running:false,database:"TEST",username:"TEST",startedAt:null,message:null,total:0,rows:[]};
 vi.spyOn(api,"sqlDebug").mockImplementation((_csrf,_window,_unlock,action)=>action?Promise.resolve({...empty,running:true}):new Promise(done=>{resolve=done;}));
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);fireEvent.click(screen.getByText("开始观察"));await screen.findByText("观察中");resolve(empty);await waitFor(()=>expect(screen.getByText("观察中")).toBeInTheDocument());expect(screen.getByText("开始观察")).toBeDisabled();
});

it("opens a bounded inline inspector with SQL first and auxiliary details on demand",async()=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue(captured());
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 fireEvent.click(await screen.findByRole("button",{name:/call payroll/}));
 expect(screen.getByRole("tab",{name:/SQL/})).toHaveAttribute("aria-selected","true");
 expect(screen.queryByRole("tree")).not.toBeInTheDocument();
 expect(screen.queryByRole("region",{name:"节点详情"})).not.toBeInTheDocument();
 expect(screen.getByRole("region",{name:"SQL 详情"})).toBeInTheDocument();
 fireEvent.click(screen.getByRole("button",{name:"收起详情"}));
 expect(screen.queryByRole("region",{name:"SQL 详情"})).not.toBeInTheDocument();
});
it("keeps the full WITH SQL and shows only captured parameters without placeholder panels",async()=>{
 const sql="WITH tmpCount AS (SELECT 'where,from' AS TEXT FROM DUAL) SELECT COUNT(1) FROM tmpCount";
 vi.spyOn(api,"sqlDebug").mockResolvedValue({...captured(),rows:[{...captured().rows[1],sql,parameters:""}]});
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 fireEvent.click(await screen.findByRole("button",{name:/WITH tmpCount/}));
 expect(screen.getByRole("region",{name:"SQL 原文"})).toHaveTextContent(sql);
 expect(screen.queryByRole("region",{name:"采集到的参数"})).not.toBeInTheDocument();
 expect(screen.queryByText("影响行数")).not.toBeInTheDocument();
});

it("preserves captured entry outputs and zero affected rows in on-demand raw information",async()=>{
 const data=captured();const row=data.rows[0];
 row.nodes=[node("entry",null,"native entry",0,{kind:"ENTRY",sql:row.sql,parameters:row.parameters,returnValue:"native-return",outputParameters:"out=0",affectedRows:"0",count:0})];
 vi.spyOn(api,"sqlDebug").mockResolvedValue(data);
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 fireEvent.click(await screen.findByRole("button",{name:/call payroll/}));
 fireEvent.click(screen.getByRole("tab",{name:"原始信息"}));
 expect(screen.getByText("native-return")).toBeInTheDocument();
 expect(screen.getByText("out=0")).toBeInTheDocument();
 const pane=screen.getByRole("tabpanel");
 expect(pane.querySelector("dt:nth-last-of-type(1) + dd")).toHaveTextContent("0");
});
