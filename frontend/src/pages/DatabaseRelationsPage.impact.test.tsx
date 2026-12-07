import {act, fireEvent, render, screen, within} from "@testing-library/react";
import {describe, expect, it, vi, beforeEach} from "vitest";
import css from "./DatabaseRelationsPage.css?raw";
import {api} from "../api/client";
import {DatabaseRelationsPage} from "./DatabaseRelationsPage";
import type {DatabaseRelationsView} from "../api/client";
import type {RelationsView} from "./DatabaseRelationsPage.helpers";

vi.mock("../api/client", () => ({api: {databaseRelations: vi.fn(), databaseRelationsContext: vi.fn(), databaseRelationSource: vi.fn()}}));
const props = () => ({csrfToken: "c", unlockToken: "u", windowId: crypto.randomUUID()});
const impact = () => ({schema: "SC", bindingId: "b", query: "A01.A0190", rootId: "f", analysis: "update" as const,
  nodes: [
    {id: "f", name: "A01.A0190", type: "FIELD", operation: "CHANGE", columns: ["A0190"]},
    {id: "t", name: "TR_A01", type: "TRIGGER", operation: "UPDATE"},
    {id: "p", name: "P_SYNC", type: "PROCEDURE"},
    {id: "w", name: "A02", type: "TABLE", operation: "UPDATE", columns: ["A0290"]},
  ], edges: [
    {source: "f", target: "t", kind: "UPDATE_TRIGGER"},
    {source: "t", target: "p", kind: "CALL"},
    {source: "p", target: "w", kind: "WRITE_UPDATE", operation: "UPDATE", columns: ["A0290"], predicate: "A02.ID = :NEW.ID", assignments: {A0290: ":NEW.A0190"}, condition: "IF :NEW.A0190 <> :OLD.A0190"},
  ].map(edge => ({...edge, evidence: "source", code: "UPDATE A02 SET A0290 = :NEW.A0190 WHERE ID = :NEW.ID;", confidence: "conditional", line: 7})), warnings: [], truncated: false});
beforeEach(() => {vi.mocked(api.databaseRelationsContext).mockResolvedValue({bindingId: "b", schema: "SC"}); vi.mocked(api.databaseRelations).mockReset().mockResolvedValue(impact());});
async function ready() {render(<DatabaseRelationsPage {...props()}/>); await act(async () => {});}
async function query() {fireEvent.change(screen.getByLabelText("查询对象"), {target: {value: "A01.A0190"}}); fireEvent.click(screen.getByRole("button", {name: "查询关系"})); return screen.findByRole("region", {name: "关系图"});}
describe("update impact workspace", () => {
  it("suppresses only SVG pointer focus outlines while retaining blue keyboard focus", () => {
    expect(css).toContain('.db-rel-page svg g:focus:not(:focus-visible) { outline:none; }');
    expect(css).toContain('.db-rel-page :is(button, input, select, [tabindex]):focus-visible { outline:2px solid var(--color-primary); outline-offset:2px; }');
    expect(css).toContain('.db-rel-node:is(.is-selected, :hover, :focus-visible) rect');
  });
  it("shows all node operations without internal stages and treats INSERT as new records", async () => {
    const data: RelationsView = impact();
    data.nodes[3] = {...data.nodes[3], operation: "MULTIPLE", operations: ["INSERT", "DELETE", "UPDATE"], stage: "effect"};
    data.edges[2] = {...data.edges[2], kind: "WRITE_INSERT", operation: "INSERT", predicate: undefined, confidence: "static"};
    vi.mocked(api.databaseRelations).mockResolvedValue(data);
    await ready(); const graph = await query();
    const node = within(graph).getByRole("button", {name: "对象 A02 · 表"});
    expect(node).toHaveTextContent("新增 / 删除 / 更新");
    for (const label of graph.querySelectorAll(".db-rel-edge-label")) expect(label).not.toHaveTextContent("条件成立时");
    const edge = within(graph).getByRole("button", {name: /关系 P_SYNC → A02/});
    expect(edge).not.toHaveClass("is-candidate");
    fireEvent.click(node);
    const proof = screen.getByRole("region", {name: "关系证据"});
    expect(proof).toHaveTextContent("新增 / 删除 / 更新"); expect(proof).not.toHaveTextContent("effect");
    expect(proof).toHaveTextContent("新增记录"); expect(proof).not.toHaveTextContent("未提供行筛选条件");
    expect(proof).toHaveTextContent("源码语句");
    expect(within(proof).getAllByText("静态推导，未执行；影响行数未知")).toHaveLength(1);
  });
  it("fits a five-column chain into the wide viewport while allowing a readable 65 percent floor", async () => {
    let resize = () => {};
    vi.stubGlobal("ResizeObserver", class {constructor(callback: () => void) {resize = callback;} observe() {} disconnect() {}});
    try {
      const data: DatabaseRelationsView = impact();
      data.nodes = Array.from({length: 5}, (_, index) => ({id: `n${index}`, name: `N${index}`, type: "TABLE"}));
      data.rootId = "n0";
      data.edges = data.nodes.slice(1).map((node, index) => ({...impact().edges[2], source: `n${index}`, target: node.id}));
      vi.mocked(api.databaseRelations).mockResolvedValue(data);
      await ready(); const graph = await query();
      const viewport = screen.getByLabelText("关系图滚动区域");
      Object.defineProperties(viewport, {clientWidth: {value: 1184, configurable: true}, clientHeight: {value: 650}});
      act(() => resize());
      expect(Number(within(graph).getByLabelText("数据库对象关系图").getAttribute("width"))).toBeLessThanOrEqual(1184);
      Object.defineProperty(viewport, "clientWidth", {value: 600}); act(() => resize());
      expect(screen.getByLabelText("缩放比例")).toHaveTextContent("65%");
    } finally {vi.unstubAllGlobals();}
  });
  it("overrides the narrow legacy graph-view hide rule only for open update proof", async () => {
    const style = document.createElement("style"); style.textContent = css; document.head.append(style);
    try {
      const narrowRules = Array.from(style.sheet!.cssRules).filter(rule => rule.type === CSSRule.MEDIA_RULE && (rule as CSSMediaRule).conditionText === "(max-width:1180px)")
        .flatMap(rule => Array.from((rule as CSSMediaRule).cssRules)) as CSSStyleRule[];
      const override = narrowRules.find(rule => rule.selectorText?.includes('[data-proof="open"]') && rule.style.getPropertyValue("display") === "flex");
      expect(override).toBeDefined();
      expect(override!.selectorText).toContain('[data-analysis="update"]');
      expect(override!.selectorText).toContain(":not([hidden])");
      await ready(); const graph = await query();
      expect(document.querySelector(override!.selectorText)).toBeNull();
      fireEvent.click(within(graph).getByRole("button", {name: "对象 A02 · 表"}));
      const proof = screen.getByRole("region", {name: "关系证据"});
      expect(proof.closest(".db-rel-workspace")).toHaveAttribute("data-view", "graph");
      expect(proof.matches(override!.selectorText)).toBe(true);
      expect(proof).not.toHaveAttribute("hidden");
      fireEvent.click(screen.getByRole("button", {name: "关闭证据"}));
      expect(proof.matches(override!.selectorText)).toBe(false);
      expect(proof).toHaveAttribute("hidden");
    } finally {style.remove();}
  });
  it("renders BEFORE row assignments as current-row changes rather than another UPDATE statement", async () => {
    const data: DatabaseRelationsView = impact(); data.nodes[0].operation = "UPDATE";
    data.nodes.push({id: "current", name: "A01", type: "TABLE", operation: "ROW_ASSIGNMENT", columns: ["OTHER"]});
    data.edges.push({...data.edges[0], source: "t", target: "current", kind: "WRITE_ROW_ASSIGNMENT", operation: "ROW_ASSIGNMENT", columns: ["OTHER"], assignments: {OTHER: ":NEW.NAME"}, code: ":NEW.OTHER := :NEW.NAME;", triggerTiming: "BEFORE", condition: undefined});
    vi.mocked(api.databaseRelations).mockResolvedValue(data);
    await ready();
    expect(screen.getByLabelText("查询对象")).toHaveAttribute("placeholder", "例：A01.A0190");
    const graph = await query();
    expect(within(graph).getByRole("button", {name: "对象 A01.A0190 · 字段"})).toHaveTextContent("更新");
    expect(within(graph).getByRole("button", {name: "对象 A01 · 表"})).toHaveTextContent("修改当前行");
    const edge = within(graph).getByRole("button", {name: "关系 TR_A01 → A01 · 修改当前行"});
    expect(edge).toHaveTextContent("修改当前行");
    fireEvent.click(edge);
    const proof = screen.getByRole("region", {name: "关系证据"});
    expect(proof).toHaveTextContent("OTHER = :NEW.NAME");
    expect(proof).toHaveTextContent("不是另一条 UPDATE SQL");
    expect(proof).not.toHaveTextContent("WHERE"); expect(proof).not.toHaveTextContent("影响行数未知");
  });
  it("groups parallel DML visually, separates kinds, and opens every grouped evidence variant", async () => {
    const data: DatabaseRelationsView = impact();
    const write = data.edges.pop()!;
    const variants = Array.from({length: 7}, (_, index) => ({...write, line: 100 + index, predicate: `ID = ${index}`, assignments: {A0290: `VALUE_${index}`}, condition: index === 6 ? "IF branch_7" : undefined}));
    data.edges.push(...variants, {...write, kind: "WRITE_INSERT", line: 200, condition: undefined}, {...write, kind: "WRITE_DELETE", line: 300, condition: undefined});
    vi.mocked(api.databaseRelations).mockResolvedValue(data);
    await ready(); const graph = await query();
    expect(within(graph).getAllByRole("button", {name: /^关系 /})).toHaveLength(5);
    const update = within(graph).getByRole("button", {name: /关系 P_SYNC → A02 · 更新写入/});
    expect(update.querySelector("text")).toHaveTextContent("更新 · 7处");
    expect(update.querySelector("text")).not.toHaveTextContent("条件成立时");
    expect(update.querySelector("title")).toHaveTextContent("条件成立时");
    const insert = within(graph).getByRole("button", {name: /关系 P_SYNC → A02 · 插入写入/});
    const remove = within(graph).getByRole("button", {name: /关系 P_SYNC → A02 · 删除写入/});
    expect(new Set([update, insert, remove].map(edge => edge.querySelector("text")!.getAttribute("y"))).size).toBe(3);
    expect(new Set([update, insert, remove].map(edge => edge.querySelector(".db-rel-edge-line")!.getAttribute("d"))).size).toBe(3);
    fireEvent.click(update);
    const proof = screen.getByRole("region", {name: "关系证据"});
    expect(proof.querySelectorAll("article")).toHaveLength(7);
    for (let index = 0; index < 7; index++) expect(proof).toHaveTextContent(`A0290 = VALUE_${index}`);
    expect(proof).not.toHaveTextContent("200"); expect(proof).not.toHaveTextContent("300");
    fireEvent.click(screen.getByRole("button", {name: "对象与关系清单"}));
    const list = screen.getByRole("region", {name: "关系清单"});
    expect(within(list).getAllByRole("button")).toHaveLength(11);
    fireEvent.click(within(list).getAllByRole("button", {name: /P_SYNC → A02 · 更新写入/})[3]);
    expect(update).toHaveAttribute("aria-pressed", "true");
    expect(proof.querySelectorAll("article")).toHaveLength(7);
    fireEvent.click(within(graph).getByRole("button", {name: "对象 A02 · 表"}));
    expect(proof.querySelectorAll("article")).toHaveLength(9);
  });
  it("shows formal parameter bindings, positional arguments and unknown leaves without guessed history fields", async () => {
    const data: DatabaseRelationsView = impact();
    data.nodes.push({id: "unknown", name: "动态 SQL", type: "UNRESOLVED"}, {id: "external", name: "OTHER.LOG", type: "EXTERNAL_TABLE", operation: "INSERT"});
    data.edges[1] = {...data.edges[1], parameterBindings: {P_ID: ":NEW.A0190", P_EXPR: "FUNC_SPLIT(:NEW.A0190, ',')"}, arguments: [":NEW.A0190", "FUNC_SPLIT(:NEW.A0190, ',')"], confidence: "potential"};
    data.edges.push({...data.edges[0], source: "t", target: "unknown", kind: "UNRESOLVED", confidence: "potential", condition: undefined},
      {...data.edges[0], source: "p", target: "external", kind: "WRITE_INSERT", confidence: "potential", condition: undefined});
    vi.mocked(api.databaseRelations).mockResolvedValue(data);
    await ready(); const graph = await query();
    expect(within(graph).getByRole("button", {name: "对象 动态 SQL · 未解析目标"})).toBeInTheDocument();
    expect(within(graph).getByRole("button", {name: "对象 OTHER.LOG · 外部或未解析表"})).toHaveTextContent("新增");
    expect(graph).not.toHaveTextContent("待确认");
    fireEvent.click(within(graph).getByRole("button", {name: /关系 TR_A01 → P_SYNC/}));
    const proof = screen.getByRole("region", {name: "关系证据"});
    expect(within(proof).getByLabelText("参数与传入表达式")).toHaveTextContent("P_ID ← :NEW.A0190");
    expect(proof).toHaveTextContent("P_EXPR ← FUNC_SPLIT(:NEW.A0190, ',')");
    expect(proof).toHaveTextContent("静态潜在"); expect(proof).not.toHaveTextContent("候选引用");
    fireEvent.click(within(graph).getByRole("button", {name: /关系 TR_A01 → 动态 SQL/}));
    expect(proof).toHaveTextContent("目标表与字段未解析"); expect(proof).not.toHaveTextContent("HISTORY.");
  });
  it("shows positional expressions without inventing formal parameter names", async () => {
    const data: DatabaseRelationsView = impact(); data.edges[1] = {...data.edges[1], arguments: [":NEW.A0190", "'a,b'"]};
    vi.mocked(api.databaseRelations).mockResolvedValue(data);
    await ready(); const graph = await query();
    fireEvent.click(within(graph).getByRole("button", {name: /关系 TR_A01 → P_SYNC/}));
    expect(screen.getByLabelText("传入实参")).toHaveTextContent(":NEW.A0190");
    expect(screen.getByLabelText("传入实参")).toHaveTextContent("'a,b'");
    expect(screen.queryByLabelText("参数与传入表达式")).not.toBeInTheDocument();
  });
  it("defaults to update depth four with no direction or candidate controls", async () => {
    await ready();
    expect(screen.getByRole("tab", {name: "修改影响"})).toHaveAttribute("aria-selected", "true");
    expect(screen.queryByLabelText("关系方向")).not.toBeInTheDocument();
    expect(screen.queryByLabelText("包含候选引用")).not.toBeInTheDocument();
    expect(within(screen.getByLabelText("关系深度")).getAllByRole("option").map(n => n.getAttribute("value"))).toEqual(["2", "4", "6"]);
    await query();
    expect(api.databaseRelations).toHaveBeenLastCalledWith("c", expect.any(String), "u", "A01.A0190", "both", {analysis: "update", depth: 4, candidates: false, refresh: false});
    expect(screen.queryByRole("region", {name: "对象与关系清单"})).not.toBeInTheDocument();
    expect(screen.queryByRole("region", {name: "关系证据"})).not.toBeInTheDocument();
  });
  it("draws the chain left to right and opens conditional write evidence only on selection", async () => {
    await ready(); const graph = await query();
    const nodes = within(graph).getAllByRole("button", {name: /^对象 /});
    const xs = nodes.map(n => Number(n.getAttribute("transform")!.match(/translate\(([^,]+)/)![1]));
    expect(xs.every((x, i) => !i || x > xs[i - 1])).toBe(true);
    expect(graph).toHaveTextContent("A0290");
    fireEvent.click(within(graph).getByRole("button", {name: /关系 P_SYNC → A02/}));
    const proof = screen.getByRole("region", {name: "关系证据"});
    expect(proof).toHaveTextContent("WHERE"); expect(proof).toHaveTextContent("A02.ID = :NEW.ID");
    expect(proof).toHaveTextContent("A0290 = :NEW.A0190"); expect(proof).toHaveTextContent("条件成立时");
    expect(proof).toHaveTextContent("静态推导，未执行；影响行数未知");
    fireEvent.click(screen.getByRole("button", {name: "关闭证据"}));
    expect(screen.queryByRole("region", {name: "关系证据"})).not.toBeInTheDocument();
  });
  it("keeps reference depth and restores analysis with history", async () => {
    await ready(); await query();
    fireEvent.click(screen.getByRole("tab", {name: "对象引用"}));
    expect(screen.getByLabelText("关系深度")).toHaveValue("1");
    await query();
    expect(api.databaseRelations).toHaveBeenLastCalledWith("c", expect.any(String), "u", "A01.A0190", "both", {analysis: "references", depth: 1, candidates: true, refresh: false});
    fireEvent.click(screen.getByRole("button", {name: "后退"}));
    expect(screen.getByRole("tab", {name: "修改影响"})).toHaveAttribute("aria-selected", "true");
    expect(screen.getByLabelText("关系深度")).toHaveValue("4");
  });
  it("clears the old graph and evidence in either mode until a new query completes", async () => {
    await ready(); const graph = await query();
    fireEvent.click(within(graph).getByRole("button", {name: /关系 P_SYNC → A02/}));
    expect(screen.getByRole("region", {name: "关系证据"})).toHaveTextContent("A0290 = :NEW.A0190");
    fireEvent.click(screen.getByRole("tab", {name: "对象引用"}));
    expect(screen.queryByLabelText("数据库对象关系图")).not.toBeInTheDocument();
    expect(screen.queryByRole("region", {name: "关系证据"})).not.toBeInTheDocument();
    expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
    expect(api.databaseRelations).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("button", {name: "导出全部返回关系 CSV"})).toBeDisabled();
    await query();
    expect(api.databaseRelations).toHaveBeenCalledTimes(2);
    fireEvent.click(screen.getByRole("tab", {name: "修改影响"}));
    expect(screen.queryByLabelText("数据库对象关系图")).not.toBeInTheDocument();
    expect(screen.queryByRole("region", {name: "关系证据"})).not.toBeInTheDocument();
    expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
    expect(api.databaseRelations).toHaveBeenCalledTimes(2);
    const refreshed = await query();
    expect(within(refreshed).getByRole("button", {name: /关系 P_SYNC → A02/})).toHaveAttribute("aria-pressed", "false");
    expect(screen.queryByRole("region", {name: "关系证据"})).not.toBeInTheDocument();
  });
  it("ignores a previous mode's late response after switching modes", async () => {
    let resolve!: (value: DatabaseRelationsView) => void;
    vi.mocked(api.databaseRelations).mockImplementationOnce(() => new Promise(done => {resolve = done;}));
    await ready();
    fireEvent.change(screen.getByLabelText("查询对象"), {target: {value: "A01.A0190"}});
    fireEvent.click(screen.getByRole("button", {name: "查询关系"}));
    fireEvent.click(screen.getByRole("tab", {name: "对象引用"}));
    await act(async () => {resolve(impact());});
    expect(screen.getByRole("tab", {name: "对象引用"})).toHaveAttribute("aria-selected", "true");
    expect(screen.queryByLabelText("数据库对象关系图")).not.toBeInTheDocument();
    expect(screen.queryByRole("region", {name: "关系证据"})).not.toBeInTheDocument();
    expect(screen.getByText("尚未查询关系")).toBeInTheDocument();
    expect(api.databaseRelations).toHaveBeenCalledTimes(1);
  });
  it("preserves cycle edges without inventing repeated node layers", async () => {
    const data = impact(); data.edges.push({...data.edges[0], source: "w", target: "t", kind: "TRIGGER_CASCADE"});
    vi.mocked(api.databaseRelations).mockResolvedValue(data);
    await ready(); const graph = await query();
    expect(within(graph).getAllByRole("button", {name: /^对象 /})).toHaveLength(4);
    expect(within(graph).getAllByRole("button", {name: /^关系 /})).toHaveLength(4);
  });
  it("reads a selected trigger's source and returns to the same graph selection", async () => {
    vi.mocked(api.databaseRelationSource).mockResolvedValue({bindingId:"b",source:"CREATE TRIGGER TR_A01",truncated:false});
    await ready();
    const graph = await query();
    const trigger = within(graph).getByRole("button", {name:"对象 TR_A01 · 触发器"});
    fireEvent.click(trigger);
    fireEvent.click(screen.getByRole("button", {name:"查看 SQL"}));
    expect(await screen.findByText("CREATE TRIGGER TR_A01")).toBeInTheDocument();
    expect(api.databaseRelationSource).toHaveBeenCalledWith("c",expect.any(String),"u","t");
    fireEvent.click(screen.getByRole("button", {name:"返回关系图"}));
    expect(trigger).toHaveAttribute("aria-pressed","true");
    expect(screen.getByLabelText("查询对象")).toHaveValue("A01.A0190");
  });
  it("reserves a compact two-row top and a flexible full-width graph", () => {
    expect(css).toContain("grid-template-rows:24px 28px");
    expect(css).toContain("data-list=\"closed\"");
    expect(css).toContain("data-proof=\"closed\"");
  });
});
