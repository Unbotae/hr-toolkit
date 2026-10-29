import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";

describe("approved shell visual contract", () => {
  it("retains the requested browser tab title", () => {
    const html = readFileSync("index.html", "utf8");
    expect(html).toContain("<title>HR控制台</title>");
  });

  it("declares the approved light-blue sidebar independently of the white work surface", () => {
    const tokens = readFileSync("src/styles/tokens.css", "utf8");
    expect(tokens).toContain("--color-sidebar: #eaf0f7");
    expect(tokens).toContain("--color-surface: #ffffff");
  });
});
