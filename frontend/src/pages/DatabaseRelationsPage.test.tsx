import {act, fireEvent, render, screen, waitFor, within} from "@testing-library/react";
import {beforeEach, describe, expect, it, vi} from "vitest";
import {api} from "../api/client";
import {DatabaseRelationsPage} from "./DatabaseRelationsPage";

vi.mock("../api/client", () => ({api: {databaseRelations: vi.fn(), databaseRelationsContext: vi.fn()}}));
const request = vi.mocked(api.databaseRelations);
const context = vi.mocked(api.databaseRelationsContext);
const props = {csrfToken: "csrf", windowId: "window", unlockToken: "unlock"};
const data = () => ({schema: "DMDEMO", bindingId: "binding-a", query: "EMP", nodes: [
  {id: "emp", name: "EMP", type: "TABLE"},
  {id: "pay", name: "P_PAY", type: "PROCEDURE"},
  {id: "field", name: "EMP.ID", type: "COLUMN"},
], edges: [
  {source: "pay", target: "emp", kind: "READ", evidence: "源代码引用", code: "SELECT ID FROM EMP;", line: 12, confidence: "HIGH"},
  {source: "emp", target: "field", kind: "CONTAINS", evidence: "字段元数据", code: "ID NUMBER", line: 0, confidence: "EXACT"},
], warnings: [] as string[], truncated: false});
function submit(query = "EMP") {
  fireEvent.change(screen.getByLabelText("查询对象"), {target: {value: query}});
  fireEvent.click(screen.getByRole("button", {name: "查询关系"}));
}
async function renderReady(ui: Parameters<typeof render>[0]) {
  const page = render(ui);
  await act(async () => {});
  const references = screen.queryByRole("tab", {name: "对象引用"});
  if (references?.getAttribute("aria-selected") === "false") fireEvent.click(references);
  return page;
}
beforeEach(() => {props.windowId = `window-${Math.random()}`; context.mockReset(); context.mockResolvedValue({schema: "DMDEMO", bindingId: "binding-a"}); request.mockReset(); request.mockResolvedValue(data());});

describe("DatabaseRelationsPage", () => {
  it("provides explicit graph and proof view tabs with keyboard navigation while preserving the selected evidence", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"});
    const tabs = screen.getByLabelText("关系视图");
    tabs.style.display = "flex";
    const graph = within(tabs).getByRole("tab", {name: "关系图"});
    const proof = within(tabs).getByRole("tab", {name: "关系证据"});
    expect(graph).toHaveAttribute("aria-selected", "true");
    fireEvent.keyDown(graph, {key: "ArrowRight"});
    expect(proof).toHaveAttribute("aria-selected", "true");
    expect(proof).toHaveFocus();
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent("SELECT ID FROM EMP;");
    fireEvent.keyDown(proof, {key: "Home"});
    expect(graph).toHaveAttribute("aria-selected", "true");
    expect(graph).toHaveFocus();
  });

  it.each([644, 554, 530])("fits complete default boxes into the actual graph viewport width %s without tiny text", async clientWidth => {
    let resize = () => {};
    vi.stubGlobal("ResizeObserver", class {constructor(callback: () => void) {resize = callback;} observe() {} disconnect() {}});
    try {
      const nodes = Array.from({length: 30}, (_, i) => ({id: `n${i}`, name: `OBJECT_${i}`, type: "TABLE"}));
      request.mockResolvedValueOnce({...data(), rootId: "n0", nodes, edges: nodes.slice(1).map(node => ({...data().edges[0], source: node.id, target: "n0"}))});
      await renderReady(<DatabaseRelationsPage {...props}/>); submit();
      const graph = await screen.findByRole("region", {name: "关系图"});
      const viewport = screen.getByLabelText("关系图滚动区域");
      Object.defineProperties(viewport, {clientWidth: {value: clientWidth}, clientHeight: {value: 298}});
      act(() => resize());
      const svg = within(graph).getByLabelText("数据库对象关系图");
      expect(Number(svg.getAttribute("width"))).toBeLessThanOrEqual(clientWidth);
      expect(Number(svg.getAttribute("height"))).toBeLessThanOrEqual(298);
      expect(parseInt(screen.getByLabelText("缩放比例").textContent!)).toBeGreaterThanOrEqual(90);
      expect(viewport.scrollLeft).toBe(0); expect(viewport.scrollTop).toBe(0);
    } finally {vi.unstubAllGlobals();}
  });

  it("defaults to a complete compact seven-object focus with readable boxes and larger subset controls", async () => {
    const nodes = Array.from({length: 30}, (_, i) => ({id: `n${i}`, name: `OBJECT_WITH_A_LONG_DATABASE_NAME_${i}`, type: "TABLE"}));
    request.mockResolvedValueOnce({...data(), rootId: "n0", nodes, edges: nodes.slice(1).map(node => ({...data().edges[0], source: node.id, target: "n0"}))});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    const svg = within(graph).getByLabelText("数据库对象关系图");
    expect(Number(svg.getAttribute("width"))).toBeLessThanOrEqual(560);
    expect(Number(svg.getAttribute("height"))).toBeLessThanOrEqual(310);
    expect(within(graph).getAllByRole("button", {name: /^对象 /})).toHaveLength(7);
    const [, , width, height] = svg.getAttribute("viewBox")!.split(" ").map(Number);
    for (const node of within(graph).getAllByRole("button", {name: /^对象 /})) {
      const [, x, y] = node.getAttribute("transform")!.match(/translate\(([\d.]+),([\d.]+)\)/)!;
      expect(Number(x)).toBeGreaterThanOrEqual(0); expect(Number(y)).toBeGreaterThanOrEqual(0);
      expect(Number(x) + Number(node.querySelector("rect")!.getAttribute("width"))).toBeLessThanOrEqual(width);
      expect(Number(y) + Number(node.querySelector("rect")!.getAttribute("height"))).toBeLessThanOrEqual(height);
      expect(node.querySelector("title")).toHaveTextContent("OBJECT_WITH_A_LONG_DATABASE_NAME_");
    }
    expect(screen.getByLabelText("图中对象数量")).toHaveValue("7");
    expect(within(screen.getByLabelText("图中对象数量")).getAllByRole("option").map(option => option.textContent)).toEqual(["7", "12", "24", "48"]);
    expect(screen.getByRole("option", {name: "引用此对象"})).toHaveValue("upstream");
    expect(screen.getByRole("option", {name: "此对象引用"})).toHaveValue("downstream");
  });

  it("automatically opens trigger attachment proof before ordinary dependency evidence", async () => {
    request.mockResolvedValueOnce({...data(), edges: [data().edges[0], {...data().edges[0], kind: "TRIGGER_ATTACHMENT", code: "ON A01", triggerStatus: "Y"}]});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const detail = await screen.findByRole("region", {name: "关系证据"});
    expect(detail).toHaveTextContent("触发器挂接");
    expect(detail).toHaveTextContent("ON A01");
    expect(detail).not.toHaveTextContent("SELECT ID FROM EMP;");
    expect(screen.getByRole("button", {name: "关系 P_PAY → EMP · 触发器挂接"})).toHaveAttribute("aria-pressed", "true");
  });

  it("shows the Dameng-only state for a successful MySQL context without querying or offering export", async () => {
    context.mockResolvedValueOnce({schema: "MYSQL_SCHEMA", bindingId: "mysql-binding", databaseType: "MySQL"});
    await renderReady(<DatabaseRelationsPage {...props}/>);
    expect(screen.getByRole("status")).toHaveTextContent("数据库关系目前仅支持达梦数据库");
    expect(screen.queryByLabelText("查询对象")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", {name: "查询关系"})).not.toBeInTheDocument();
    expect(screen.queryByRole("button", {name: "导出全部返回关系 CSV"})).not.toBeInTheDocument();
    expect(request).not.toHaveBeenCalled();
  });

  it.each(["query", "focus", "timer"].flatMap(mode => ["数据库配置已变更，请重新验证", "数据库配置已变化，请重新验证"].map(message => ({mode, message}))))(
    "purges production configuration-drift validation from $mode: $message", async ({mode, message}) => {
      if (mode === "timer") vi.useFakeTimers();
      try {
        const page = await renderReady(<DatabaseRelationsPage {...props}/>);
        await act(async () => {submit();});
        await act(async () => {submit("P_PAY");});
        expect(screen.getByRole("region", {name: "关系图"})).toBeInTheDocument();
        expect(screen.getByRole("button", {name: "后退"})).toBeEnabled();
        expect(screen.getByRole("button", {name: "导出全部返回关系 CSV"})).toBeEnabled();
        const failure = Object.assign(new Error(message), {status: 400, code: "VALIDATION_ERROR"});
        if (mode === "query") {
          request.mockRejectedValueOnce(failure);
          await act(async () => {submit("FAILED");});
        } else {
          context.mockRejectedValueOnce(failure);
          await act(async () => {
            if (mode === "timer") await vi.advanceTimersByTimeAsync(30_000);
            else window.dispatchEvent(new Event("focus"));
          });
        }
        expect(screen.getByRole("alert")).toHaveTextContent(message);
        expect(screen.queryByRole("region", {name: "关系图"})).not.toBeInTheDocument();
        expect(screen.queryByRole("button", {name: "后退"})).not.toBeInTheDocument();
        expect(screen.queryByRole("button", {name: "导出全部返回关系 CSV"})).not.toBeInTheDocument();
        page.unmount();
        const restored = await renderReady(<DatabaseRelationsPage {...props}/>);
        expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
        expect(screen.getByRole("button", {name: "后退"})).toBeDisabled();
        expect(screen.getByRole("button", {name: "导出全部返回关系 CSV"})).toBeDisabled();
        restored.unmount();
      } finally {if (mode === "timer") vi.useRealTimers();}
    });

  it.each([new Error("offline"), Object.assign(new Error("关系查询繁忙"), {status: 503, code: "SERVICE_BUSY"})])(
    "silently retains an already verified workspace on transient background probe failure: %s", async failure => {
      await renderReady(<DatabaseRelationsPage {...props}/>); submit();
      await screen.findByRole("region", {name: "关系图"});
      context.mockRejectedValueOnce(failure);
      await act(async () => {window.dispatchEvent(new Event("focus"));});
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
      expect(screen.getByRole("region", {name: "关系图"})).toBeInTheDocument();
      expect(screen.getByRole("button", {name: "导出全部返回关系 CSV"})).toBeEnabled();
      await act(async () => {window.dispatchEvent(new Event("focus"));});
      expect(context).toHaveBeenCalledTimes(3);
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    });

  it.each([191, 0, undefined])("shows unmapped source coverage only when positive: %s", async unmappedSources => {
    request.mockResolvedValueOnce({...data(), coverage: {objects: 30, columns: 120, sources: 7, sourceCharacters: 900,
      sourceComplete: false, nativeComplete: true, unmappedSources}});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const coverage = await screen.findByLabelText("快照覆盖");
    if (unmappedSources) expect(coverage).toHaveTextContent("未关联 191");
    else expect(coverage).not.toHaveTextContent("未关联");
  });

  it("probes every thirty seconds, invalidates a changed binding, and stops polling after unmount", async () => {
    vi.useFakeTimers();
    try {
      const page = await renderReady(<DatabaseRelationsPage {...props}/>);
      submit(); await act(async () => {});
      expect(screen.getByRole("region", {name: "关系图"})).toBeInTheDocument();
      context.mockResolvedValueOnce({schema: "DMDEMO", bindingId: "binding-b"});
      await act(async () => {await vi.advanceTimersByTimeAsync(30_000);});
      expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
      expect(screen.getByRole("button", {name: "导出全部返回关系 CSV"})).toBeDisabled();
      expect(context).toHaveBeenCalledTimes(2);
      page.unmount();
      await act(async () => {await vi.advanceTimersByTimeAsync(60_000); window.dispatchEvent(new Event("focus"));});
      expect(context).toHaveBeenCalledTimes(2);
    } finally {vi.useRealTimers();}
  });

  it.each([new Error("offline"), Object.assign(new Error("关系查询繁忙"), {status: 503})])("keeps cached history hidden during initial context failure and restores it only after successful retry: %s", async failure => {
    const first = await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"}); first.unmount();
    context.mockRejectedValueOnce(failure);
    await renderReady(<DatabaseRelationsPage {...props}/>);
    expect(screen.queryByRole("region", {name: "关系图"})).not.toBeInTheDocument();
    expect(screen.getByRole("alert")).toHaveTextContent(failure.message);
    fireEvent.click(screen.getByRole("button", {name: "重试校验"}));
    expect(await screen.findByRole("region", {name: "关系图"})).toBeInTheDocument();
    expect(request).toHaveBeenCalledTimes(1);
  });

  it("purges old state if the relation response does not match the verified binding", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"});
    request.mockResolvedValueOnce({...data(), bindingId: "binding-b"}); submit("CHANGED");
    expect(await screen.findByRole("alert")).toHaveTextContent("数据库绑定已变化");
    expect(screen.queryByRole("region", {name: "关系图"})).not.toBeInTheDocument();
  });

  it("purges a stale unlock denial even while a newer successful query is pending", async () => {
    let reject!: (reason: Error) => void;
    let resolve!: (value: ReturnType<typeof data>) => void;
    request.mockImplementationOnce(() => new Promise((_done, fail) => {reject = fail;}))
      .mockImplementationOnce(() => new Promise(done => {resolve = done;}));
    await renderReady(<DatabaseRelationsPage {...props}/>); submit("OLD"); submit("NEW");
    await act(async () => {reject(Object.assign(new Error("old unlock revoked"), {code: "UNLOCK_EXPIRED"}));});
    await act(async () => {resolve(data());});
    expect(screen.getByRole("alert")).toHaveTextContent("old unlock revoked");
    expect(screen.queryByRole("region", {name: "关系图"})).not.toBeInTheDocument();
  });

  it("does not restore cached source before context is verified and clears same-schema different-server history", async () => {
    const first = await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"}); first.unmount();
    let resolve!: (value: {schema: string; bindingId: string}) => void;
    context.mockImplementationOnce(() => new Promise(done => {resolve = done;}));
    render(<DatabaseRelationsPage {...props}/>);
    expect(screen.queryByRole("region", {name: "关系图"})).not.toBeInTheDocument();
    expect(screen.queryByRole("button", {name: "导出全部返回关系 CSV"})).not.toBeInTheDocument();
    await act(async () => {resolve({schema: "DMDEMO", bindingId: "binding-b"});});
    expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
    expect(screen.getByRole("button", {name: "后退"})).toBeDisabled();
  });

  it.each([{status: 401}, {status: 403}, {status: 409, code: "CONFIG_DRIFT_DETECTED"},
    {code: "UNLOCK_REQUIRED"}, {code: "DATABASE_BINDING_INVALID"}])(
    "purges source and navigation after explicit revocation %j", async fields => {
      const page = await renderReady(<DatabaseRelationsPage {...props}/>); submit();
      await screen.findByRole("region", {name: "关系图"}); submit("P_PAY");
      await screen.findByRole("region", {name: "关系图"});
      request.mockRejectedValueOnce(Object.assign(new Error("access revoked"), fields));
      submit("THIRD"); await screen.findByRole("alert");
      expect(screen.queryByRole("region", {name: "关系图"})).not.toBeInTheDocument();
      expect(screen.queryByRole("button", {name: "后退"})).not.toBeInTheDocument();
      page.unmount();
      await renderReady(<DatabaseRelationsPage {...props}/>);
      expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
    });

  it("keeps verified history after structured ordinary validation connection failure", async () => {
    const page = await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"}); submit("P_PAY");
    await screen.findByRole("region", {name: "关系图"});
    request.mockRejectedValueOnce(Object.assign(new Error("连接失败"), {status: 400, code: "VALIDATION_ERROR"}));
    submit("FAILED");
    expect(await screen.findByRole("alert")).toHaveTextContent("连接失败");
    fireEvent.click(screen.getByRole("button", {name: "后退"}));
    expect(screen.getByRole("region", {name: "关系图"})).toBeInTheDocument();
    expect(screen.getByRole("button", {name: "导出全部返回关系 CSV"})).toBeEnabled();
    page.unmount();
    await renderReady(<DatabaseRelationsPage {...props}/>);
    expect(screen.getByRole("region", {name: "关系图"})).toBeInTheDocument();
  });

  it.each(["授权已失效", "数据库绑定已变化", "关系服务已关闭"])("purges history for validation authorization semantics: %s", async message => {
    const page = await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"}); submit("P_PAY");
    await screen.findByRole("region", {name: "关系图"});
    request.mockRejectedValueOnce(Object.assign(new Error(message), {status: 400, code: "VALIDATION_ERROR"}));
    submit("FAILED");
    expect(await screen.findByRole("alert")).toHaveTextContent(message);
    expect(screen.queryByRole("button", {name: "后退"})).not.toBeInTheDocument();
    page.unmount();
    await renderReady(<DatabaseRelationsPage {...props}/>);
    expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
  });

  it("preserves verified history on network failure but revocation from a context probe invalidates late success", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"});
    context.mockRejectedValueOnce(new Error("offline"));
    await act(async () => {window.dispatchEvent(new Event("focus"));});
    expect(screen.getByRole("region", {name: "关系图"})).toBeInTheDocument();
    let resolve!: (value: ReturnType<typeof data>) => void;
    request.mockImplementationOnce(() => new Promise(done => {resolve = done;})); submit("PENDING");
    context.mockRejectedValueOnce(Object.assign(new Error("revoked"), {status: 403}));
    await act(async () => {window.dispatchEvent(new Event("focus"));});
    await act(async () => {resolve(data());});
    expect(screen.queryByRole("region", {name: "关系图"})).not.toBeInTheDocument();
    expect(screen.getByRole("alert")).toHaveTextContent("revoked");
  });
  it.each([["UPDATE", "BEFORE", "ENABLED", "更新", "执行前", "启用"],
    ["INSERT OR UPDATE", "BEFORE EACH ROW", "Y", "插入或更新", "每行执行前", "启用"],
    ["DELETE", "AFTER EACH ROW", "N", "删除", "每行执行后", "禁用"],
    ["NATIVE_EVENT", "NATIVE_TIMING", "NATIVE_STATUS", "NATIVE_EVENT", "NATIVE_TIMING", "NATIVE_STATUS"]])(
    "shows actual trigger event, timing and status with native fallbacks: %s", async (triggerEvent, triggerTiming, triggerStatus, eventLabel, timingLabel, statusLabel) => {
      request.mockResolvedValueOnce({...data(), edges: [{...data().edges[0], triggerEvent, triggerTiming, triggerStatus}]});
      await renderReady(<DatabaseRelationsPage {...props}/>); submit();
      const graph = await screen.findByRole("region", {name: "关系图"});
      fireEvent.click(within(graph).getByRole("button", {name: "关系 P_PAY → EMP · 读取"}));
      const detail = screen.getByRole("region", {name: "关系证据"});
      expect(detail).toHaveTextContent("触发事件"); expect(detail).toHaveTextContent(eventLabel);
      expect(detail).toHaveTextContent("触发时机"); expect(detail).toHaveTextContent(timingLabel);
      expect(detail).toHaveTextContent("触发状态"); expect(detail).toHaveTextContent(statusLabel);
      expect(within(detail).getByText(eventLabel)).toHaveAttribute("title", triggerEvent);
      expect(within(detail).getByText(timingLabel)).toHaveAttribute("title", triggerTiming);
      expect(within(detail).getByText(statusLabel)).toHaveAttribute("title", triggerStatus);
    });

  it("shows an object chooser instead of an invented graph root for an ambiguous bare field", async () => {
    request.mockResolvedValueOnce({...data(), query: "ID", rootId: null,
      nodes: [{id: "a", name: "A.ID", type: "COLUMN"}, {id: "b", name: "B.ID", type: "COLUMN"}], edges: []});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit("ID");
    const chooser = await screen.findByRole("region", {name: "选择匹配对象"});
    expect(screen.queryByRole("region", {name: "关系图"})).not.toBeInTheDocument();
    expect(screen.queryByLabelText("数据库对象关系图")).not.toBeInTheDocument();
    fireEvent.click(within(chooser).getByRole("button", {name: "查询 B.ID"}));
    await screen.findByRole("region", {name: "关系图"});
    expect(request).toHaveBeenLastCalledWith("csrf", props.windowId, "unlock", "B.ID", "both", {analysis: "references", depth: 1, candidates: true, refresh: false});
  });

  it("highlights connected objects and dims unrelated objects without relying on color alone", async () => {
    request.mockResolvedValueOnce({...data(), nodes: [...data().nodes, {id: "other", name: "OTHER", type: "TABLE"}],
      edges: [{...data().edges[0], confidence: "potential"}]});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    const edge = within(graph).getByRole("button", {name: "关系 P_PAY → EMP · 读取"});
    expect(edge).toHaveClass("is-candidate");
    fireEvent.click(edge);
    expect(edge).toHaveAttribute("aria-pressed", "true");
    expect(within(graph).getByRole("button", {name: "对象 OTHER · 表"})).toHaveClass("is-dimmed");
    expect(within(graph).getByRole("button", {name: "对象 EMP · 表"})).not.toHaveClass("is-dimmed");
    fireEvent.keyDown(screen.getByLabelText("关系图滚动区域"), {key: "Escape"});
    expect(edge).not.toHaveAttribute("aria-pressed", "true");
  });

  it("filters graph and object list by type and name while bringing an off-graph selection into focus", async () => {
    const nodes = Array.from({length: 40}, (_, i) => ({id: `n${i}`, name: `T${i}`, type: "TABLE"}));
    request.mockResolvedValueOnce({...data(), rootId: "n0", nodes, edges: []});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const list = await screen.findByRole("region", {name: "对象清单"});
    fireEvent.click(within(list).getByRole("button", {name: "对象 T39 · 表"}));
    expect(within(screen.getByRole("region", {name: "关系图"})).getByRole("button", {name: "对象 T39 · 表"})).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("筛选对象"), {target: {value: "T39"}});
    expect(within(list).getAllByRole("button", {name: /^对象 /})).toHaveLength(1);
    expect(within(screen.getByRole("region", {name: "关系图"})).getAllByRole("button", {name: /^对象 /})).toHaveLength(2);
  });

  it("downloads all returned relationships regardless of list filter and revokes the browser URL", async () => {
    const create = vi.fn((_blob: Blob) => "blob:relations"); const revoke = vi.fn();
    vi.stubGlobal("URL", class extends URL {static createObjectURL = create; static revokeObjectURL = revoke;});
    const click = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
    try {
      await renderReady(<DatabaseRelationsPage {...props}/>); submit();
      await screen.findByRole("region", {name: "关系图"});
      fireEvent.change(screen.getByLabelText("筛选关系"), {target: {value: "missing"}});
      fireEvent.click(screen.getByRole("button", {name: "导出全部返回关系 CSV"}));
      expect(create).toHaveBeenCalledOnce();
      expect(click).toHaveBeenCalledOnce();
      const blob = create.mock.calls[0][0] as Blob;
      expect(blob.type).toBe("text/csv;charset=utf-8");
      expect(blob.size).toBeGreaterThan(200);
      await waitFor(() => expect(revoke).toHaveBeenCalledWith("blob:relations"), {timeout: 2000});
    } finally {click.mockRestore(); vi.unstubAllGlobals();}
  });

  it("bounds navigation history to ten successful responses", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>);
    for (let i = 0; i < 12; i++) {
      submit(`T${i}`); await screen.findByRole("region", {name: "关系图"});
    }
    for (let i = 0; i < 9; i++) fireEvent.click(screen.getByRole("button", {name: "后退"}));
    expect(screen.getByRole("button", {name: "后退"})).toBeDisabled();
    expect(screen.getByLabelText("查询对象")).toHaveValue("T2");
  });

  it("queries depth and candidates and forces a fresh snapshot only on refresh", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>);
    fireEvent.change(screen.getByLabelText("关系深度"), {target: {value: "3"}});
    fireEvent.click(screen.getByLabelText("包含候选引用")); submit();
    await screen.findByRole("region", {name: "关系图"});
    expect(request).toHaveBeenLastCalledWith("csrf", props.windowId, "unlock", "EMP", "both", {analysis: "references", depth: 3, candidates: false, refresh: false});
    fireEvent.click(screen.getByRole("button", {name: "刷新快照"}));
    await waitFor(() => expect(request).toHaveBeenLastCalledWith("csrf", props.windowId, "unlock", "EMP", "both", {analysis: "references", depth: 3, candidates: false, refresh: true}));
  });

  it("restores in-memory workspace and history on route remount but clears it on unlock change", async () => {
    const page = await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"});
    submit("P_PAY"); await waitFor(() => expect(request).toHaveBeenCalledTimes(2));
    await screen.findByRole("region", {name: "关系图"});
    page.unmount();
    const restored = await renderReady(<DatabaseRelationsPage {...props}/>);
    expect(screen.getByLabelText("查询对象")).toHaveValue("P_PAY");
    fireEvent.click(screen.getByRole("button", {name: "后退"}));
    expect(screen.getByLabelText("查询对象")).toHaveValue("EMP");
    fireEvent.click(screen.getByRole("button", {name: "前进"}));
    expect(screen.getByLabelText("查询对象")).toHaveValue("P_PAY");
    expect(request).toHaveBeenCalledTimes(2);
    restored.rerender(<DatabaseRelationsPage {...props} unlockToken="changed"/>);
    expect(await screen.findByText("尚未查询关系")).toBeInTheDocument();
    restored.rerender(<DatabaseRelationsPage {...props}/>);
    expect(await screen.findByText("尚未查询关系")).toBeInTheDocument();
  });

  it("reports measured source coverage without claiming incomplete source is complete", async () => {
    request.mockResolvedValueOnce({...data(), snapshotAt: "2026-10-31T09:30:00Z", cached: true,
      coverage: {objects: 30, columns: 120, sources: 7, sourceCharacters: 900, sourceComplete: false, nativeComplete: true}});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const coverage = await screen.findByLabelText("快照覆盖");
    expect(coverage).toHaveTextContent("源码 7");
    expect(coverage).toHaveTextContent("900 字符");
    expect(coverage).toHaveTextContent("源码不完整");
    expect(coverage).not.toHaveTextContent("源码完整");
  });

  it("starts idle and does not query with blank input", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>);
    expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
    expect(screen.getByRole("button", {name: "查询关系"})).toBeDisabled();
    expect(request).not.toHaveBeenCalled();
  });

  it.each(["EMP", "EMP.ID", "P_PAY"])("queries %s with risk credentials and direction", async query => {
    await renderReady(<DatabaseRelationsPage {...props}/>);
    fireEvent.change(screen.getByLabelText("关系方向"), {target: {value: "upstream"}});
    submit(` ${query} `);
    await screen.findByRole("region", {name: "关系图"});
    expect(request).toHaveBeenCalledWith("csrf", props.windowId, "unlock", query, "upstream", {analysis: "references", depth: 1, candidates: true, refresh: false});
    expect(screen.getByLabelText("对象类型统计")).toHaveTextContent("表 1");
    expect(screen.getByLabelText("关系类型统计")).toHaveTextContent("读取 1");
  });

  it("selects graph edges, nodes, and list rows to inspect source evidence", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    fireEvent.click(within(graph).getByRole("button", {name: "关系 P_PAY → EMP · 读取"}));
    const detail = screen.getByRole("region", {name: "关系证据"});
    expect(detail).toHaveTextContent("源代码引用");
    expect(detail).toHaveTextContent("SELECT ID FROM EMP;");
    expect(detail).toHaveTextContent("12");
    expect(detail).toHaveTextContent("HIGH");
    fireEvent.keyDown(within(graph).getByRole("button", {name: "对象 EMP · 表"}), {key: "Enter"});
    expect(detail).toHaveTextContent("EMP");
    expect(detail).toHaveTextContent("字段元数据");
    fireEvent.click(within(screen.getByRole("region", {name: "关系清单"})).getByRole("button", {name: /EMP → EMP.ID/}));
    expect(detail).toHaveTextContent("EXACT");
    expect(detail).toHaveTextContent("未提供行号");
  });

  it("filters matching relationships without changing server counts", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"});
    fireEvent.change(screen.getByLabelText("筛选关系"), {target: {value: "SELECT ID"}});
    const list = screen.getByRole("region", {name: "关系清单"});
    expect(within(list).getAllByRole("button")).toHaveLength(1);
    fireEvent.change(screen.getByLabelText("筛选关系"), {target: {value: "missing.*"}});
    expect(within(list).getByText("没有匹配的关系")).toBeInTheDocument();
    expect(screen.getByLabelText("关系类型统计")).toHaveTextContent("包含 1");
  });

  it("shows pending and request failure, and permits retry", async () => {
    let reject!: (reason: Error) => void;
    request.mockImplementationOnce(() => new Promise((_resolve, fail) => {reject = fail;}));
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    expect(screen.getByRole("status")).toHaveTextContent("查询中");
    expect(screen.getByRole("button", {name: "查询中"})).toBeDisabled();
    await act(async () => {reject(new Error("解锁已失效"));});
    expect(screen.getByRole("alert")).toHaveTextContent("解锁已失效");
    fireEvent.click(screen.getByRole("button", {name: "重试"}));
    await screen.findByRole("region", {name: "关系图"});
  });

  it("distinguishes no objects from an isolated object", async () => {
    request.mockResolvedValueOnce({...data(), nodes: [], edges: []});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    expect(await screen.findByText("未找到匹配对象")).toBeInTheDocument();
    request.mockResolvedValueOnce({...data(), nodes: data().nodes.slice(0, 1), edges: []});
    submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    fireEvent.click(within(graph).getByRole("button", {name: "对象 EMP · 表"}));
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent("该对象没有返回关系证据");
  });

  it("surfaces server and graph truncation while retaining off-graph evidence", async () => {
    const nodes = Array.from({length: 55}, (_, i) => ({id: `n${i}`, name: `T${i}`, type: "TABLE"}));
    request.mockResolvedValue({...data(), nodes, edges: [{...data().edges[0], source: "n53", target: "n54"}],
      warnings: ["动态 SQL 未完全解析"], truncated: true});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    expect(within(graph).getAllByRole("button", {name: /^对象 /})).toHaveLength(7);
    expect(screen.getByText(/图中显示 7\/55 个对象/)).toBeInTheDocument();
    expect(screen.getByText(/服务端结果已截断/)).toBeInTheDocument();
    expect(screen.getByText("动态 SQL 未完全解析")).toBeInTheDocument();
    fireEvent.click(within(screen.getByRole("region", {name: "关系清单"})).getByRole("button", {name: /T53 → T54/}));
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent("SELECT ID FROM EMP;");
  });

  it("keeps every ambiguous bare-field candidate reachable independently of edges and graph limits", async () => {
    const nodes = Array.from({length: 65}, (_, i) => ({id: `field${i}`, name: `T${String(i).padStart(3, "0")}.ID`, type: "COLUMN"}));
    request.mockResolvedValueOnce({...data(), query: "ID", nodes, edges: []});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit("ID");
    const list = await screen.findByRole("region", {name: "对象清单"});
    expect(within(list).getAllByRole("button", {name: /^对象 /})).toHaveLength(65);
    expect(within(list).getByText("65/65")).toBeInTheDocument();
    expect(screen.getByLabelText("对象类型统计")).toHaveTextContent("字段 65");
    expect(within(screen.getByRole("region", {name: "关系图"})).getAllByRole("button", {name: /^对象 /})).toHaveLength(7);
    expect(screen.getByText(/图中显示 7\/65 个对象/)).toHaveTextContent("全部返回对象可在对象清单中查看");
    fireEvent.click(within(list).getByRole("button", {name: "对象 T064.ID · 字段"}));
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent("T064.ID");
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent("该对象没有返回关系证据");
    fireEvent.change(screen.getByLabelText("筛选对象"), {target: {value: "t064.id"}});
    expect(within(list).getAllByRole("button", {name: /^对象 /})).toHaveLength(1);
    expect(within(list).getByText("1/65")).toBeInTheDocument();
    expect(screen.getByLabelText("对象类型统计")).toHaveTextContent("字段 65");
    fireEvent.change(screen.getByLabelText("筛选对象"), {target: {value: "absent.*"}});
    expect(within(list).getByText("没有匹配的对象")).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("筛选对象"), {target: {value: ""}});
    expect(within(list).getAllByRole("button", {name: /^对象 /})).toHaveLength(65);
  });

  it("queries an off-graph candidate's full table.field in one action with current direction and credentials", async () => {
    const nodes = Array.from({length: 60}, (_, i) => ({id: `field${i}`, name: `T${i}.ID`, type: "COLUMN"}));
    request.mockResolvedValueOnce({...data(), query: "ID", nodes, edges: []});
    await renderReady(<DatabaseRelationsPage {...props}/>);
    fireEvent.change(screen.getByLabelText("关系方向"), {target: {value: "downstream"}});
    submit("ID");
    const list = await screen.findByRole("region", {name: "对象清单"});
    fireEvent.click(within(list).getByRole("button", {name: "查询 T59.ID"}));
    await screen.findByRole("region", {name: "关系清单"});
    expect(request).toHaveBeenLastCalledWith("csrf", props.windowId, "unlock", "T59.ID", "downstream", {analysis: "references", depth: 1, candidates: true, refresh: false});
    expect(screen.getByLabelText("查询对象")).toHaveValue("T59.ID");
  });

  it("keeps object search separate from relationship search and supports keyboard list switching", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系清单"});
    fireEvent.change(screen.getByLabelText("筛选关系"), {target: {value: "SELECT ID"}});
    const objects = screen.getByRole("tab", {name: "对象 3"});
    fireEvent.click(objects);
    fireEvent.change(screen.getByLabelText("筛选对象"), {target: {value: "EMP.ID"}});
    expect(within(screen.getByRole("region", {name: "对象清单"})).getAllByRole("button", {name: /^对象 /})).toHaveLength(1);
    fireEvent.keyDown(objects, {key: "ArrowRight"});
    expect(screen.getByLabelText("筛选关系")).toHaveValue("SELECT ID");
    expect(within(screen.getByRole("region", {name: "关系清单"})).getAllByRole("button")).toHaveLength(1);
    expect(screen.getByRole("tab", {name: "关系 2"})).toHaveFocus();
  });

  it("provides bounded zoom and fit controls", async () => {
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"});
    fireEvent.click(screen.getByRole("button", {name: "放大"}));
    expect(screen.getByLabelText("缩放比例")).toHaveTextContent("120%");
    fireEvent.click(screen.getByRole("button", {name: "缩小"}));
    expect(screen.getByLabelText("缩放比例")).toHaveTextContent("100%");
    fireEvent.click(screen.getByRole("button", {name: "适应画布"}));
    expect(screen.getByLabelText("缩放比例")).toBeInTheDocument();
  });

  it.each(["A01", "SC.A01", '"SC"."A01"'])("keeps searched target %s even when it is last after 60 upstream objects", async target => {
    const nodes = Array.from({length: 60}, (_, i) => ({id: `p${i}`, name: `P${i}`, type: "PROCEDURE"}));
    nodes.push({id: "target", name: target, type: "TABLE"});
    request.mockResolvedValue({...data(), query: "A01", nodes, edges: nodes.slice(0, 60).map(node => ({
      ...data().edges[0], source: node.id, target: "target",
    }))});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit("A01");
    const graph = await screen.findByRole("region", {name: "关系图"});
    expect(within(graph).getByRole("button", {name: `对象 ${target} · 表`})).toBeInTheDocument();
    expect(within(graph).getAllByRole("button", {name: /^对象 /})).toHaveLength(7);
    expect(screen.getByLabelText("关系图滚动区域").scrollTop).toBeGreaterThan(0);
  });

  it("keeps fit zoom readable even when the viewport cannot fit every object", async () => {
    request.mockResolvedValue({...data(), nodes: Array.from({length: 50}, (_, i) => ({id: `n${i}`, name: `N${i}`, type: "TABLE"})), edges: []});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"});
    const viewport = screen.getByLabelText("关系图滚动区域");
    Object.defineProperties(viewport, {clientWidth: {value: 400}, clientHeight: {value: 250}});
    fireEvent.click(screen.getByRole("button", {name: "适应画布"}));
    expect(parseInt(screen.getByLabelText("缩放比例").textContent!)).toBeGreaterThanOrEqual(80);
  });

  it("preserves native Chinese kinds and unknown type labels", async () => {
    request.mockResolvedValue({...data(), nodes: [{id: "emp", name: "EMP", type: "表"}, {id: "pay", name: "P_PAY", type: "PACKAGE BODY"}],
      edges: [{...data().edges[0], kind: "读取"}]});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    expect(within(graph).getByRole("button", {name: "对象 P_PAY · PACKAGE BODY"})).toBeInTheDocument();
    expect(screen.getByLabelText("对象类型统计")).toHaveTextContent("表 1");
    expect(screen.getByLabelText("关系类型统计")).toHaveTextContent("读取 1");
  });

  it.each([["DEPENDS", "依赖"], ["CONTAINS", "包含"], ["CODE_REFERENCE", "代码引用"], ["CANDIDATE", "候选关系"], ["POTENTIAL_REFERENCE", "候选引用"]])("localizes common %s relationships", async (kind, label) => {
    request.mockResolvedValue({...data(), nodes: [{id: "pay", name: "P_PAY", type: "SOURCE"}, {id: "emp", name: "EMP", type: "TABLE"}],
      edges: [{...data().edges[0], kind}]});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    expect(within(graph).getByRole("button", {name: "对象 P_PAY · 源对象"})).toBeInTheDocument();
    fireEvent.click(within(graph).getByRole("button", {name: `关系 P_PAY → EMP · ${label}`}));
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent(label);
  });

  it("localizes known warning enums without hiding unknown warnings", async () => {
    request.mockResolvedValue({...data(), warnings: ["DM_ONLY", "METADATA_UNAVAILABLE", "CUSTOM_WARNING"]});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const note = await screen.findByRole("note");
    expect(note).toHaveTextContent("仅支持达梦数据库");
    expect(note).toHaveTextContent("元数据暂不可用");
    expect(note).toHaveTextContent("CUSTOM_WARNING");
  });

  it("collapses coverage warnings into a counted summary without dropping the note or details", async () => {
    const warnings = Array.from({length: 6}, (_, i) => `覆盖限制 ${i + 1}`);
    request.mockResolvedValue({...data(), warnings});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const note = await screen.findByRole("note");
    const details = note.closest("details") ?? note.querySelector("details");
    expect(details).not.toBeNull();
    expect(details).not.toHaveAttribute("open");
    const summary = within(note).getByLabelText("覆盖范围与限制");
    for (const warning of warnings) expect(within(note).getByText(warning)).not.toBeVisible();
    fireEvent.click(summary);
    expect(details).toHaveAttribute("open");
    for (const warning of warnings) expect(within(note).getByText(warning)).toBeVisible();
    fireEvent.click(summary);
    expect(details).not.toHaveAttribute("open");
  });

  it("recenters the searched root when graph viewport dimensions change and disconnects on unmount", async () => {
    let resize = () => {};
    const disconnect = vi.fn();
    const observe = vi.fn();
    vi.stubGlobal("ResizeObserver", class {
      constructor(callback: () => void) {resize = callback;}
      observe = observe;
      disconnect = disconnect;
    });
    const nodes = Array.from({length: 30}, (_, i) => ({id: `p${i}`, name: `P${i}`, type: "PROCEDURE"}));
    nodes.push({id: "target", name: "A01", type: "TABLE"});
    request.mockResolvedValue({...data(), query: "A01", nodes, edges: nodes.slice(0, 30).map(node => ({...data().edges[0], source: node.id, target: "target"}))});
    const view = await renderReady(<DatabaseRelationsPage {...props}/>);
    try {
      submit("A01");
      await screen.findByRole("region", {name: "关系图"});
      const viewport = screen.getByLabelText("关系图滚动区域");
      expect(observe).toHaveBeenCalledWith(viewport);
      Object.defineProperties(viewport, {clientWidth: {value: 400, configurable: true}, clientHeight: {value: 400, configurable: true}});
      act(() => resize());
      expect(viewport.scrollTop).toBe(0);
      Object.defineProperty(viewport, "clientHeight", {value: 160});
      act(() => resize());
      expect(viewport.scrollTop).toBeGreaterThan(0);
      fireEvent.click(screen.getByRole("button", {name: "放大"}));
      const root = within(screen.getByRole("region", {name: "关系图"})).getByRole("button", {name: "对象 A01 · 表"});
      const [, x, y] = root.getAttribute("transform")!.match(/translate\(([\d.]+),([\d.]+)\)/)!;
      act(() => resize());
      const scale = parseInt(screen.getByLabelText("缩放比例").textContent!) / 100;
      const width = Number(root.querySelector("rect")!.getAttribute("width"));
      const height = Number(root.querySelector("rect")!.getAttribute("height"));
      expect(viewport.scrollTop).toBeCloseTo(Math.max(0, (Number(y) + height / 2) * scale - 80));
      expect(viewport.scrollLeft).toBeCloseTo(Math.max(0, (Number(x) + width / 2) * scale - 200));
      view.unmount();
      expect(disconnect).toHaveBeenCalled();
      viewport.scrollTop = 0;
      act(() => resize());
      expect(viewport.scrollTop).toBe(0);
    } finally {
      view.unmount();
      vi.unstubAllGlobals();
    }
  });

  it.each([["resolved", "已确认"], ["potential", "候选引用"], ["configured", "触发配置"], ["CUSTOM", "CUSTOM"]])("displays confidence %s clearly in the list and evidence, with searchable labels", async (confidence, label) => {
    request.mockResolvedValue({...data(), edges: [{...data().edges[0], confidence}]});
    await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    const list = await screen.findByRole("region", {name: "关系清单"});
    expect(within(list).getByText(label)).toBeInTheDocument();
    fireEvent.click(within(list).getByRole("button", {name: /P_PAY → EMP/}));
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent(label);
    fireEvent.change(screen.getByLabelText("筛选关系"), {target: {value: label}});
    expect(within(list).getAllByRole("button")).toHaveLength(1);
    fireEvent.change(screen.getByLabelText("筛选关系"), {target: {value: confidence}});
    expect(within(list).getAllByRole("button")).toHaveLength(1);
  });

  it("ignores an older rejection without clearing the newer pending state", async () => {
    let reject!: (reason: Error) => void;
    let resolve!: (value: ReturnType<typeof data>) => void;
    request.mockImplementationOnce(() => new Promise((_done, fail) => {reject = fail;}))
      .mockImplementationOnce(() => new Promise(done => {resolve = done;}));
    await renderReady(<DatabaseRelationsPage {...props}/>); submit("OLD"); submit("NEW");
    await act(async () => {reject(new Error("STALE ERROR"));});
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByRole("button", {name: "查询中"})).toBeDisabled();
    await act(async () => {resolve(data());});
    expect(screen.getByRole("region", {name: "关系图"})).toBeInTheDocument();
  });

  it("ignores late responses after input changes and a newer query", async () => {
    let resolve!: (value: ReturnType<typeof data>) => void;
    request.mockImplementationOnce(() => new Promise(done => {resolve = done;}));
    await renderReady(<DatabaseRelationsPage {...props}/>); submit("OLD");
    submit("NEW");
    await screen.findByRole("region", {name: "关系图"});
    await act(async () => {resolve({...data(), schema: "STALE"});});
    expect(screen.queryByText("STALE")).not.toBeInTheDocument();
    expect(request).toHaveBeenLastCalledWith("csrf", props.windowId, "unlock", "NEW", "both", {analysis: "references", depth: 1, candidates: true, refresh: false});
  });

  it("invalidates pending work when credentials change or page unmounts", async () => {
    let resolve!: (value: ReturnType<typeof data>) => void;
    request.mockImplementationOnce(() => new Promise(done => {resolve = done;}));
    const view = await renderReady(<DatabaseRelationsPage {...props}/>); submit();
    view.rerender(<DatabaseRelationsPage {...props} unlockToken="new-unlock"/>);
    await act(async () => {resolve({...data(), schema: "STALE"});});
    expect(screen.queryByText("STALE")).not.toBeInTheDocument();
    expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
    view.unmount();
    await waitFor(() => expect(request).toHaveBeenCalledTimes(1));
  });
});
