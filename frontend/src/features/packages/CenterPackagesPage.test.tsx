import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, test, vi } from "vitest";
import CenterPackagesPage from "./CenterPackagesPage";
const a = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  b = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});
test("prompts for the batch password and resumes the same target after the center challenge", async () => {
  const batch = { id: a, name: "app.zip", kind: "FRONTEND", state: "READY", index: 0,
    createdAt: "2026-12-01T00:00:00Z", targets: [{ nodeId: b, name: "HR2", ip: "127.0.0.2", attempts: [] }] };
  const actions: Array<{ nodeId: string; password?: string; windowId: string }> = [];
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith("/action")) {
      const action = JSON.parse(String(init?.body));
      actions.push(action);
      if (!action.password) return Response.json({ error: { code: "INVALID_REQUEST", message: "BATCH_UNLOCK_REQUIRED" } }, { status: 400 });
      return Response.json(batch);
    }
    return Response.json(url.endsWith("/history") ? { nodes: [], records: [] } : [batch]);
  }));
  render(<CenterPackagesPage page="batch" nodes={[]} csrfToken="csrf" />);
  await userEvent.selectOptions(screen.getByLabelText("包类型"), "FRONTEND");
  await userEvent.click(await screen.findByRole("button", { name: "开始升级" }));
  await userEvent.type(await screen.findByLabelText("二级密码"), "test-password");
  await userEvent.click(screen.getByRole("button", { name: "验证并继续" }));
  await waitFor(() => expect(actions).toHaveLength(2));
  expect(actions.map(x => x.nodeId)).toEqual([b, b]);
  expect(actions[1]).toMatchObject({ password: "test-password", windowId: actions[0].windowId });
});
test("cleanup is exposed only after the batch ends and refresh retains the recorded result", async () => {
  const archived = {
    id: a,
    name: "app.war",
    kind: "WAR",
    sha256: "abc",
    state: "FAILED",
    createdAt: "2026-12-01T00:00:00Z",
    index: 0,
    targets: [
      { nodeId: b, name: "应用 B", ip: "127.0.0.2", attempts: [] as unknown[] },
    ],
    cleanedAt: "",
  };
  const commands: string[] = [];
  vi.spyOn(window, "confirm").mockReturnValue(true);
  vi.stubGlobal(
    "fetch",
    vi.fn(async (url: string, init?: RequestInit) => {
      let result: unknown = [archived];
      if (url.endsWith("/history")) result = { nodes: [], records: [] };
      if (init?.method === "POST") {
        const command = JSON.parse(String(init.body)).command;
        commands.push(command);
        if (command === "END") archived.state = "ENDED";
        if (command === "CLEAN") archived.cleanedAt = "2026-12-02T00:00:00Z";
        result = archived;
      }
      return new Response(JSON.stringify(result), { status: 200 });
    }),
  );
  render(<CenterPackagesPage page="batch" nodes={[]} csrfToken="csrf" />);
  expect(await screen.findByRole("button", { name: "结束批次" })).toBeEnabled();
  expect(screen.queryByRole("button", { name: "清理批次上传包" })).toBeNull();
  await userEvent.click(screen.getByRole("button", { name: "结束批次" }));
  await userEvent.click(
    await screen.findByRole("button", { name: "清理批次上传包" }),
  );
  expect(await screen.findByText(/上传包已清理/)).toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "刷新" }));
  expect(commands).toEqual(["END", "CLEAN"]);
  expect(screen.queryByRole("button", { name: "清理批次上传包" })).toBeNull();
});
test("WAR keeps incompatible nodes visible and disabled and preserves click order in batch request", async () => {
  const posts: Array<Record<string, unknown>> = [];
  const nodes = [
    {
      nodeId: a,
      name: "应用 A",
      ip: "127.0.0.1",
      middleware: "TOMCAT",
      war: true,
      frontend: true,
    },
    {
      nodeId: b,
      name: "应用 B",
      ip: "127.0.0.2",
      middleware: "BES",
      war: false,
      frontend: true,
    },
  ];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (url: string, init?: RequestInit) => {
      let result: unknown = [];
      if (url.endsWith("/history")) result = { nodes, records: [] };
      if (init?.method === "POST") {
        const data = JSON.parse(init.body as string);
        posts.push(data);
        result = { id: data.id };
      }
      return new Response(JSON.stringify(result), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }),
  );
  render(<CenterPackagesPage page="batch" nodes={[]} csrfToken="csrf" />);
  await userEvent.selectOptions(screen.getByLabelText("包类型"), "WAR");
  expect(await screen.findByText("仅支持 Tomcat")).toBeInTheDocument();
  expect(screen.getByRole("checkbox", { name: "应用 B" })).toBeDisabled();
  await userEvent.selectOptions(screen.getByLabelText("包类型"), "FRONTEND");
  await userEvent.click(screen.getByRole("checkbox", { name: "应用 B" }));
  await userEvent.click(screen.getByRole("checkbox", { name: "应用 A" }));
  await userEvent.upload(
    screen.getByLabelText("程序包"),
    new File(["zip"], "ui.zip"),
  );
  await userEvent.click(screen.getByRole("button", { name: "创建批次" }));
  await waitFor(() => expect(posts[0].nodes).toEqual([b, a]));
});

test("reopened batch row shows confirmed bytes and switches to the reported node stage", async () => {
  const attempt = { id: b, command: "START", status: "PENDING", startedAt: "2026-12-04T00:00:00Z",
    transferredBytes: 1048576, forwarding: true, nodeStage: "", submissionPossible: false };
  const batch = {id:a, kind:"WAR", name:"sample.war", state:"RUNNING", size:4194304, index:0,
    createdAt:attempt.startedAt, targets:[{nodeId:b,name:"测试系统",ip:"127.0.0.1",attempts:[attempt]}]};
  vi.stubGlobal("fetch", vi.fn(async (url: string) => new Response(JSON.stringify(
    url.endsWith("/history") ? {nodes:[],records:[]} : [batch]
  ))));
  const page = render(<CenterPackagesPage page="batch" nodes={[]} />);
  const bar = await screen.findByRole("progressbar",{name:"转发到测试系统"});
  expect(bar).toHaveAttribute("value","1048576");
  expect(bar).toHaveAttribute("max","4194304");
  expect(screen.getByText(/1 MiB.*4 MiB.*25%/)).toBeVisible();
  page.unmount();
  Object.assign(attempt,{status:"RUNNING",forwarding:false,transferredBytes:4194304,submissionPossible:true,nodeStage:"停止 Tomcat"});
  render(<CenterPackagesPage page="batch" nodes={[]} />);
  expect(await screen.findByText(/节点执行.*停止 Tomcat/)).toBeVisible();
  expect(screen.queryByRole("progressbar")).toBeNull();
});

test("a stopped transfer keeps its last receipt without carrying progress into a recovery action", async () => {
  const batch = {id:a,kind:"FRONTEND",name:"sample.zip",size:4,index:0,state:"CHECK",createdAt:"2026-12-04T00:00:00Z",
    targets:[{nodeId:b,name:"节点 B",ip:"127.0.0.1",attempts:[
      {id:"first",command:"START",status:"PENDING",message:"连接中断",transferredBytes:2},
      {id:"second",command:"ROLLBACK",status:"PENDING"}
    ]}]};
  vi.stubGlobal("fetch",vi.fn(async(url:string)=>new Response(JSON.stringify(url.endsWith("/history")?{nodes:[],records:[]}:[batch]))));
  render(<CenterPackagesPage page="batch" nodes={[]} />);
  expect(await screen.findByText(/节点已接收.*2 B.*4 B.*50%/)).toBeVisible();
  expect(screen.getAllByText(/50%/)).toHaveLength(1);
  expect(screen.queryByRole("progressbar")).toBeNull();
});

test("a slower older refresh does not send the displayed receipt backwards", async () => {
  const first = { id:a,kind:"FRONTEND",name:"pkg.zip",state:"RUNNING",size:8,index:0,createdAt:"2026-12-04T00:00:00Z",
    targets:[{nodeId:b,name:"节点 B",ip:"127.0.0.1",attempts:[{id:a,command:"START",status:"PENDING",transferredBytes:1,forwarding:true}]}]};
  const latest = JSON.parse(JSON.stringify(first));
  latest.targets[0].attempts[0].transferredBytes = 6;
  let release!: (response:Response)=>void;
  const earlier = new Promise<Response>(resolve=>{release=resolve;});
  let count = 0;
  vi.stubGlobal("fetch",vi.fn(async(url:string)=>{
    if(url.endsWith("/history")) return new Response(JSON.stringify({nodes:[],records:[]}));
    if (++count === 1) return earlier;
    return new Response(JSON.stringify([latest]));
  }));
  render(<CenterPackagesPage page="batch" nodes={[]} />);
  await userEvent.click(screen.getByRole("button",{name:"刷新"}));
  const bar=await screen.findByRole("progressbar");
  expect(bar).toHaveAttribute("value","6");
  await act(async()=>{release(new Response(JSON.stringify([first])));await earlier;});
  expect(bar).toHaveAttribute("value","6");
});
