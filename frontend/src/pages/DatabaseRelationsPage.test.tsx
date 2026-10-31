import {act, fireEvent, render, screen, waitFor, within} from "@testing-library/react";
import {beforeEach, describe, expect, it, vi} from "vitest";
import {api} from "../api/client";
import {DatabaseRelationsPage} from "./DatabaseRelationsPage";

vi.mock("../api/client", () => ({api: {databaseRelations: vi.fn()}}));
const request = vi.mocked(api.databaseRelations);
const props = {csrfToken: "csrf", windowId: "window", unlockToken: "unlock"};
const data = () => ({schema: "DMDEMO", query: "EMP", nodes: [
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
beforeEach(() => {request.mockReset(); request.mockResolvedValue(data());});

describe("DatabaseRelationsPage", () => {
  it("starts idle and does not query with blank input", () => {
    render(<DatabaseRelationsPage {...props}/>);
    expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
    expect(screen.getByRole("button", {name: "查询关系"})).toBeDisabled();
    expect(request).not.toHaveBeenCalled();
  });

  it.each(["EMP", "EMP.ID", "P_PAY"])("queries %s with risk credentials and direction", async query => {
    render(<DatabaseRelationsPage {...props}/>);
    fireEvent.change(screen.getByLabelText("关系方向"), {target: {value: "upstream"}});
    submit(` ${query} `);
    await screen.findByRole("region", {name: "关系图"});
    expect(request).toHaveBeenCalledWith("csrf", "window", "unlock", query, "upstream");
    expect(screen.getByLabelText("对象类型统计")).toHaveTextContent("表 1");
    expect(screen.getByLabelText("关系类型统计")).toHaveTextContent("读取 1");
  });

  it("selects graph edges, nodes, and list rows to inspect source evidence", async () => {
    render(<DatabaseRelationsPage {...props}/>); submit();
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
    render(<DatabaseRelationsPage {...props}/>); submit();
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
    render(<DatabaseRelationsPage {...props}/>); submit();
    expect(screen.getByRole("status")).toHaveTextContent("查询中");
    expect(screen.getByRole("button", {name: "查询中"})).toBeDisabled();
    await act(async () => {reject(new Error("解锁已失效"));});
    expect(screen.getByRole("alert")).toHaveTextContent("解锁已失效");
    fireEvent.click(screen.getByRole("button", {name: "重试"}));
    await screen.findByRole("region", {name: "关系图"});
  });

  it("distinguishes no objects from an isolated object", async () => {
    request.mockResolvedValueOnce({...data(), nodes: [], edges: []});
    render(<DatabaseRelationsPage {...props}/>); submit();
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
    render(<DatabaseRelationsPage {...props}/>); submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    expect(within(graph).getAllByRole("button", {name: /^对象 /})).toHaveLength(50);
    expect(screen.getByText(/图中显示 50\/55 个对象/)).toBeInTheDocument();
    expect(screen.getByText(/服务端结果已截断/)).toBeInTheDocument();
    expect(screen.getByText("动态 SQL 未完全解析")).toBeInTheDocument();
    fireEvent.click(within(screen.getByRole("region", {name: "关系清单"})).getByRole("button", {name: /T53 → T54/}));
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent("SELECT ID FROM EMP;");
  });

  it("keeps every ambiguous bare-field candidate reachable independently of edges and graph limits", async () => {
    const nodes = Array.from({length: 65}, (_, i) => ({id: `field${i}`, name: `T${String(i).padStart(3, "0")}.ID`, type: "COLUMN"}));
    request.mockResolvedValueOnce({...data(), query: "ID", nodes, edges: []});
    render(<DatabaseRelationsPage {...props}/>); submit("ID");
    const list = await screen.findByRole("region", {name: "对象清单"});
    expect(within(list).getAllByRole("button", {name: /^对象 /})).toHaveLength(65);
    expect(within(list).getByText("65/65")).toBeInTheDocument();
    expect(screen.getByLabelText("对象类型统计")).toHaveTextContent("字段 65");
    expect(within(screen.getByRole("region", {name: "关系图"})).getAllByRole("button", {name: /^对象 /})).toHaveLength(50);
    expect(screen.getByText(/图中显示 50\/65 个对象/)).toHaveTextContent("全部返回对象可在对象清单中查看");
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
    render(<DatabaseRelationsPage {...props}/>);
    fireEvent.change(screen.getByLabelText("关系方向"), {target: {value: "downstream"}});
    submit("ID");
    const list = await screen.findByRole("region", {name: "对象清单"});
    fireEvent.click(within(list).getByRole("button", {name: "查询 T59.ID"}));
    await screen.findByRole("region", {name: "关系清单"});
    expect(request).toHaveBeenLastCalledWith("csrf", "window", "unlock", "T59.ID", "downstream");
    expect(screen.getByLabelText("查询对象")).toHaveValue("T59.ID");
  });

  it("keeps object search separate from relationship search and supports keyboard list switching", async () => {
    render(<DatabaseRelationsPage {...props}/>); submit();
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
    render(<DatabaseRelationsPage {...props}/>); submit();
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
    render(<DatabaseRelationsPage {...props}/>); submit("A01");
    const graph = await screen.findByRole("region", {name: "关系图"});
    expect(within(graph).getByRole("button", {name: `对象 ${target} · 表`})).toBeInTheDocument();
    expect(within(graph).getAllByRole("button", {name: /^对象 /})).toHaveLength(50);
    expect(screen.getByLabelText("关系图滚动区域").scrollTop).toBeGreaterThan(0);
  });

  it("fits a large graph completely rather than stopping at 25 percent", async () => {
    request.mockResolvedValue({...data(), nodes: Array.from({length: 50}, (_, i) => ({id: `n${i}`, name: `N${i}`, type: "TABLE"})), edges: []});
    render(<DatabaseRelationsPage {...props}/>); submit();
    await screen.findByRole("region", {name: "关系图"});
    const viewport = screen.getByLabelText("关系图滚动区域");
    Object.defineProperties(viewport, {clientWidth: {value: 400}, clientHeight: {value: 250}});
    fireEvent.click(screen.getByRole("button", {name: "适应画布"}));
    expect(Number(viewport.querySelector("svg")!.getAttribute("height"))).toBeLessThanOrEqual(250);
  });

  it("preserves native Chinese kinds and unknown type labels", async () => {
    request.mockResolvedValue({...data(), nodes: [{id: "emp", name: "EMP", type: "表"}, {id: "pay", name: "P_PAY", type: "PACKAGE BODY"}],
      edges: [{...data().edges[0], kind: "读取"}]});
    render(<DatabaseRelationsPage {...props}/>); submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    expect(within(graph).getByRole("button", {name: "对象 P_PAY · PACKAGE BODY"})).toBeInTheDocument();
    expect(screen.getByLabelText("对象类型统计")).toHaveTextContent("表 1");
    expect(screen.getByLabelText("关系类型统计")).toHaveTextContent("读取 1");
  });

  it.each([["DEPENDS", "依赖"], ["CONTAINS", "包含"], ["CODE_REFERENCE", "代码引用"], ["CANDIDATE", "候选关系"], ["POTENTIAL_REFERENCE", "候选引用"]])("localizes common %s relationships", async (kind, label) => {
    request.mockResolvedValue({...data(), nodes: [{id: "pay", name: "P_PAY", type: "SOURCE"}, {id: "emp", name: "EMP", type: "TABLE"}],
      edges: [{...data().edges[0], kind}]});
    render(<DatabaseRelationsPage {...props}/>); submit();
    const graph = await screen.findByRole("region", {name: "关系图"});
    expect(within(graph).getByRole("button", {name: "对象 P_PAY · 源对象"})).toBeInTheDocument();
    fireEvent.click(within(graph).getByRole("button", {name: `关系 P_PAY → EMP · ${label}`}));
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent(label);
  });

  it("localizes known warning enums without hiding unknown warnings", async () => {
    request.mockResolvedValue({...data(), warnings: ["DM_ONLY", "METADATA_UNAVAILABLE", "CUSTOM_WARNING"]});
    render(<DatabaseRelationsPage {...props}/>); submit();
    const note = await screen.findByRole("note");
    expect(note).toHaveTextContent("仅支持达梦数据库");
    expect(note).toHaveTextContent("元数据暂不可用");
    expect(note).toHaveTextContent("CUSTOM_WARNING");
  });

  it("collapses coverage warnings into a counted summary without dropping the note or details", async () => {
    const warnings = Array.from({length: 6}, (_, i) => `覆盖限制 ${i + 1}`);
    request.mockResolvedValue({...data(), warnings});
    render(<DatabaseRelationsPage {...props}/>); submit();
    const note = await screen.findByRole("note");
    const details = note.closest("details") ?? note.querySelector("details");
    expect(details).not.toBeNull();
    expect(details).not.toHaveAttribute("open");
    const summary = within(note).getByText("覆盖范围与限制（6项）");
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
    const view = render(<DatabaseRelationsPage {...props}/>);
    try {
      submit("A01");
      await screen.findByRole("region", {name: "关系图"});
      const viewport = screen.getByLabelText("关系图滚动区域");
      expect(observe).toHaveBeenCalledWith(viewport);
      Object.defineProperties(viewport, {clientWidth: {value: 400, configurable: true}, clientHeight: {value: 400, configurable: true}});
      act(() => resize());
      const before = viewport.scrollTop;
      Object.defineProperty(viewport, "clientHeight", {value: 160});
      act(() => resize());
      expect(viewport.scrollTop).toBe(before + 120);
      fireEvent.click(screen.getByRole("button", {name: "放大"}));
      const root = within(screen.getByRole("region", {name: "关系图"})).getByRole("button", {name: "对象 A01 · 表"});
      const [, x, y] = root.getAttribute("transform")!.match(/translate\(([\d.]+),([\d.]+)\)/)!;
      act(() => resize());
      expect(viewport.scrollTop).toBeCloseTo((Number(y) + 39) * 1.2 - 80);
      expect(viewport.scrollLeft).toBeCloseTo(Math.max(0, (Number(x) + 108) * 1.2 - 200));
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
    render(<DatabaseRelationsPage {...props}/>); submit();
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
    render(<DatabaseRelationsPage {...props}/>); submit("OLD"); submit("NEW");
    await act(async () => {reject(new Error("STALE ERROR"));});
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByRole("button", {name: "查询中"})).toBeDisabled();
    await act(async () => {resolve(data());});
    expect(screen.getByRole("region", {name: "关系图"})).toBeInTheDocument();
  });

  it("ignores late responses after input changes and a newer query", async () => {
    let resolve!: (value: ReturnType<typeof data>) => void;
    request.mockImplementationOnce(() => new Promise(done => {resolve = done;}));
    render(<DatabaseRelationsPage {...props}/>); submit("OLD");
    submit("NEW");
    await screen.findByRole("region", {name: "关系图"});
    await act(async () => {resolve({...data(), schema: "STALE"});});
    expect(screen.queryByText("STALE")).not.toBeInTheDocument();
    expect(request).toHaveBeenLastCalledWith("csrf", "window", "unlock", "NEW", "both");
  });

  it("invalidates pending work when credentials change or page unmounts", async () => {
    let resolve!: (value: ReturnType<typeof data>) => void;
    request.mockImplementationOnce(() => new Promise(done => {resolve = done;}));
    const view = render(<DatabaseRelationsPage {...props}/>); submit();
    view.rerender(<DatabaseRelationsPage {...props} unlockToken="new-unlock"/>);
    await act(async () => {resolve({...data(), schema: "STALE"});});
    expect(screen.queryByText("STALE")).not.toBeInTheDocument();
    expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
    view.unmount();
    await waitFor(() => expect(request).toHaveBeenCalledTimes(1));
  });
});
