import {describe, expect, it} from "vitest";
import {confidenceLabel, impactLayout, kindLabel, relationsCsv, triggerLabel} from "./DatabaseRelationsPage.helpers";

describe("impact semantics", () => {
  it("aggregates only visual source/target/kind groups and preserves every CSV variant", () => {
    const nodes = [{id: "a", name: "TR", type: "TRIGGER"}, {id: "b", name: "datatask", type: "TABLE"}];
    const edges = Array.from({length: 31}, (_, index) => ({source: "a", target: "b", kind: "WRITE_UPDATE", evidence: "source", confidence: "potential", code: `UPDATE datatask SET N = ${index}`, line: index + 1, condition: index === 30 ? "IF branch" : undefined}));
    const view = {schema: "S", query: "TR", rootId: "a", nodes, edges, warnings: [], truncated: false};
    const graph = impactLayout(view, 48);
    expect(graph.edges).toHaveLength(1);
    expect(graph.edges[0]).toMatchObject({index: 0, groupCount: 31, conditional: true});
    expect(graph.omittedEdges).toBe(0);
    expect(view.edges).toHaveLength(31);
    const csv = relationsCsv(view);
    expect(csv.split("\r\n")).toHaveLength(32);
    for (let index = 0; index < 31; index++) expect(csv).toContain(`UPDATE datatask SET N = ${index}`);
  });
  it.each([["UPDATE_TRIGGER", "更新触发"], ["CALL", "调用"], ["WRITE_UPDATE", "更新写入"], ["WRITE_INSERT", "插入写入"],
    ["WRITE_DELETE", "删除写入"], ["WRITE_MERGE", "合并写入"], ["CHANGED_FIELD", "字段变更"], ["TRIGGER_CASCADE", "级联触发"], ["CUSTOM_KIND", "CUSTOM_KIND"]])("labels %s without overstating execution", (kind, label) => {
    expect(kindLabel(kind)).toBe(label);
  });
  it("keeps conditional and unknown confidence honest", () => {
    expect(confidenceLabel("conditional")).toBe("条件成立时"); expect(confidenceLabel("unknown")).toBe("待确认"); expect(confidenceLabel("CUSTOM")).toBe("CUSTOM");
  });
  it("does not turn incoming arbitrary references into modification paths", () => {
    const edge = {kind: "READ", evidence: "source", confidence: "resolved", code: "SELECT", line: 1};
    const graph = impactLayout({schema: "S", query: "T.F", rootId: "f", nodes: [
      {id: "f", name: "T.F", type: "FIELD", operation: "CHANGE"}, {id: "p", name: "P_READ", type: "PROCEDURE"}, {id: "t", name: "TR_UPDATE", type: "TRIGGER"}],
      edges: [{...edge, source: "p", target: "f"}, {...edge, source: "f", target: "t", kind: "UPDATE_TRIGGER"}], warnings: [], truncated: false}, 48);
    expect(graph.nodes.map(node => node.id)).toEqual(["f", "t"]);
    expect(graph.edges.map(item => item.kind)).toEqual(["UPDATE_TRIGGER"]);
  });
});

describe("native trigger labels", () => {
  it.each([["Y", "启用"], ["N", "禁用"], ["BEFORE EACH ROW", "每行执行前"], ["AFTER EACH ROW", "每行执行后"],
    ["BEFORE ROW", "每行执行前"], ["AFTER ROW", "每行执行后"],
    ["INSERT OR UPDATE", "插入或更新"], ["DELETE OR INSERT OR UPDATE", "删除或插入或更新"],
    [" insert  or update ", "插入或更新"], ["INSERT OR CUSTOM_EVENT", "INSERT OR CUSTOM_EVENT"], ["CUSTOM_TIMING", "CUSTOM_TIMING"]])(
    "translates only unambiguous native values: %s", (native, expected) => {expect(triggerLabel(native)).toBe(expected);});
});

describe("relationsCsv", () => {
  it("retains call parameter bindings and arguments in update exports", () => {
    const csv = relationsCsv({schema: "SC", query: "A01", analysis: "update", nodes: [], warnings: [], truncated: false,
      edges: [{source: "t", target: "p", kind: "CALL", evidence: "source", code: "FUNC_SPLIT(:NEW.A0190)", line: 1, confidence: "potential", parameterBindings: {P_VALUE: ":NEW.A0190"}, arguments: [":NEW.A0190", "'a,b'"]}]});
    expect(csv).toContain('"参数绑定"'); expect(csv).toContain("P_VALUE ← :NEW.A0190"); expect(csv).toContain("'a,b'"); expect(csv).toContain('"静态潜在"');
  });
  it("exports analysis and write expressions without losing operation, columns or unknown labels", () => {
    const csv = relationsCsv({schema: "S", query: "A01.A0190", analysis: "update", nodes: [{id: "a", name: "A02", type: "TABLE", operation: "UPDATE", columns: ["A0290"], stage: "write"}], warnings: [], truncated: false,
      edges: [{source: "a", target: "b", kind: "WRITE_UPDATE", evidence: "source", confidence: "conditional", code: "UPDATE", line: 3, operation: "UPDATE", columns: ["A0290"], predicate: "ID = :NEW.ID", assignments: {A0290: ":NEW.A0190"}, condition: "IF X"}]});
    expect(csv).toContain('"分析模式"'); expect(csv).toContain('"update"'); expect(csv).toContain('"更新写入"');
    expect(csv).toContain('"条件成立时"'); expect(csv).toContain('"A0290 = :NEW.A0190"'); expect(csv).toContain('"ID = :NEW.ID"'); expect(csv).toContain('"IF X"');
  });
  it("exports translated Dameng trigger values alongside their exact originals", () => {
    const csv = relationsCsv({schema: "S", query: "T", nodes: [], warnings: [], truncated: false,
      edges: [{source: "a", target: "b", kind: "TRIGGER_ATTACHMENT", evidence: "metadata", confidence: "configured", code: "", line: 0,
        triggerEvent: "INSERT OR UPDATE", triggerTiming: "BEFORE EACH ROW", triggerStatus: "Y"}]});
    expect(csv).toContain('"插入或更新","INSERT OR UPDATE","每行执行前","BEFORE EACH ROW","启用","Y"');
  });
  it("exports human labels plus native codes and trigger timing without losing unknown values", () => {
    const edge = {source: "a", target: "b", kind: "TRIGGER_ATTACHMENT", evidence: "metadata", confidence: "configured", code: "", line: 0,
      triggerEvent: "UPDATE", triggerTiming: "BEFORE", triggerStatus: "ENABLED"};
    const csv = relationsCsv({schema: "S", query: "T", nodes: [], edges: [edge, {...edge, kind: "CUSTOM_REL", confidence: "CUSTOM_CONF", triggerTiming: "CUSTOM_TIME"}], warnings: [], truncated: false});
    expect(csv).toContain('"触发器挂接"');
    expect(csv).toContain('"触发配置"');
    expect(csv).toContain('"更新"');
    expect(csv).toContain('"执行前"');
    expect(csv).toContain('"启用"');
    expect(csv).toContain('"TRIGGER_ATTACHMENT"');
    expect(csv).toContain('"CUSTOM_REL"');
    expect(csv).toContain('"CUSTOM_CONF"');
    expect(csv).toContain('"CUSTOM_TIME"');
  });
  it("exports every returned edge with BOM, quoted newlines and Excel formula protection", () => {
    const csv = relationsCsv({schema: "S", query: "T", nodes: [{id: "a", name: "=CMD()", type: "TABLE"}],
      edges: [{source: "a", target: "missing", kind: "READ", evidence: '\t=1', code: 'SELECT "a"\nFROM T', line: 2, confidence: "potential"}], warnings: [], truncated: false});
    expect(csv.startsWith('\uFEFF')).toBe(true);
    expect(csv).toContain('"\'=CMD()"');
    expect(csv).toContain('"\'\t=1"');
    expect(csv).toContain('"SELECT ""a""\nFROM T"');
    expect(csv).toContain('"missing"');
  });
});
