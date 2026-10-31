import {afterEach,expect,test,vi} from "vitest";
import {api} from "./client";
afterEach(()=>vi.restoreAllMocks());
test("selects field update analysis without changing the reference API default",async()=>{
 const fetch=vi.spyOn(window,"fetch").mockResolvedValue(new Response("{}",{status:200}));
 await api.databaseRelations("csrf","window","unlock","A01.A0190","both",{analysis:"update"});
 const url=new URL(String(fetch.mock.calls[0][0]),window.location.href);
 expect(url.searchParams.get("analysis")).toBe("update");expect(url.searchParams.get("depth")).toBe("4");
});
test("checks the current binding without asking for database metadata",async()=>{
 const fetch=vi.spyOn(window,"fetch").mockResolvedValue(new Response(JSON.stringify({schema:"DMDEMO",bindingId:"opaque-binding-id"}),{status:200}));
 await expect(api.databaseRelationsContext("csrf","window","unlock")).resolves.toEqual({schema:"DMDEMO",bindingId:"opaque-binding-id"});
 const [path,init]=fetch.mock.calls[0];
 expect(String(path)).toContain("api/database/relations?query=");
 expect(init?.headers).toMatchObject({"X-Browser-Window-Id":"window","X-Unlock-Token":"unlock"});
});
test("preserves refusal status and code for clearing sensitive relation history",async()=>{
 vi.spyOn(window,"fetch").mockResolvedValue(new Response(JSON.stringify({error:{code:"CONFIG_DRIFT_DETECTED",message:"数据库配置已变化"}}),{status:403,headers:{"Content-Type":"application/json"}}));
 await expect(api.databaseRelations("csrf","window","unlock","A01")).rejects.toMatchObject({status:403,code:"CONFIG_DRIFT_DETECTED"});
});
test("sends bounded relation depth, refresh and candidate options with risk headers",async()=>{
 const fetch=vi.spyOn(window,"fetch").mockResolvedValue(new Response("{}",{status:200,headers:{"Content-Type":"application/json"}}));
 await (api.databaseRelations as (...args:unknown[])=>Promise<unknown>)("csrf","window","unlock","A01.A0190","upstream",{depth:2,refresh:true,candidates:false});
 const url=new URL(String(fetch.mock.calls[0][0]),window.location.href);
 expect(url.searchParams.get("depth")).toBe("2");expect(url.searchParams.get("refresh")).toBe("true");expect(url.searchParams.get("candidates")).toBe("false");
 expect(url.searchParams.get("query")).toBe("A01.A0190");
 const headers=new Headers(fetch.mock.calls[0][1]?.headers);expect(headers.get("X-Browser-Window-Id")).toBe("window");expect(headers.get("X-Unlock-Token")).toBe("unlock");
});
