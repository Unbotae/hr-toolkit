import {render,screen,fireEvent,waitFor} from "@testing-library/react";
import {afterEach,it,expect,vi} from "vitest";
import {api} from "../api/client";
import {SqlDebugPage} from "./SqlDebugPage";
afterEach(()=>vi.restoreAllMocks());
it("searches literal parameters and keeps uncertain execution results explicit",async()=>{
 vi.spyOn(api,"sqlDebug").mockResolvedValue({running:false,database:"TEST",username:"TEST",startedAt:null,message:null,total:2,rows:[{id:"1",time:"now",session:"1",sql:"call calc('2222')",nestedSql:[],durationMs:2,result:"已结束（成败、提交状态未采集）",parameters:"占位符未还原"},{id:"2",time:"now",session:"2",sql:"select 3333",nestedSql:[],durationMs:1,result:"执行中",parameters:"未采集"}]});
 render(<SqlDebugPage csrfToken="c" windowId="w" unlockToken="t"/>);
 await screen.findByText("call calc('2222')");fireEvent.change(screen.getByLabelText("搜索SQL或参数"),{target:{value:"2222"}});
 expect(screen.queryByText("select 3333")).not.toBeInTheDocument();fireEvent.click(screen.getByText("call calc('2222')"));expect(screen.getByText("占位符未还原")).toBeInTheDocument();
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
