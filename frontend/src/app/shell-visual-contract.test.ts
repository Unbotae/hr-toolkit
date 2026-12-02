/// <reference types="vite/client" />
import html from "../../index.html?raw";
import tokens from "../styles/tokens.css?raw";
import { describe, expect, it } from "vitest";

describe("approved shell visual contract", () => {
  it("retains the requested browser tab title", () => {
    expect(html).toContain("<title>HR控制台</title>");
  });

  it("declares the approved light-blue sidebar independently of the white work surface", () => {
    expect(tokens).toContain("--color-sidebar: #eaf0f7");
    expect(tokens).toContain("--color-surface: #ffffff");
  });
});
