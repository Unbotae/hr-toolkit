import {describe, expect, it} from "vitest";
import {relationsCsv, triggerLabel} from "./DatabaseRelationsPage.helpers";

describe("native trigger labels", () => {
  it.each([["Y", "启用"], ["N", "禁用"], ["BEFORE EACH ROW", "每行执行前"], ["AFTER EACH ROW", "每行执行后"],
    ["BEFORE ROW", "每行执行前"], ["AFTER ROW", "每行执行后"],
    ["INSERT OR UPDATE", "插入或更新"], ["DELETE OR INSERT OR UPDATE", "删除或插入或更新"],
    [" insert  or update ", "插入或更新"], ["INSERT OR CUSTOM_EVENT", "INSERT OR CUSTOM_EVENT"], ["CUSTOM_TIMING", "CUSTOM_TIMING"]])(
    "translates only unambiguous native values: %s", (native, expected) => {expect(triggerLabel(native)).toBe(expected);});
});

describe("relationsCsv", () => {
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
