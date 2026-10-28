import { describe, expect, it } from "vitest";
import { packageVersion } from "./package-upgrade-helpers";

describe("packageVersion", () => {
  it("makes legacy month/day stamps readable without inventing a year", () => {
    expect(packageVersion("09271330", "文件时间")).toEqual({
      label: "09月27日 13:30", detail: "09月27日 13:30（接口未提供年份与秒） · 来源：文件时间",
    });
  });
  it("includes the full supplied timestamp and source in details", () => {
    expect(packageVersion("20261028153045", "文件时间")).toEqual({ label: "10月28日 15:30",
      detail: "2026-10-28 15:30:45 · 来源：文件时间" });
    expect(packageVersion("202610281530", "构建信息").detail).toBe("2026-10-28 15:30 · 来源：构建信息");
    expect(packageVersion("2026-10-28T15:30:45+08:00", "构建信息").detail).toBe("2026-10-28T15:30:45+08:00 · 来源：构建信息");
  });
  it("does not reinterpret semantic or invalid date versions", () => {
    for (const value of ["v2.10.28", "13992570", "02301330", "202602301530", "-"]) {
      expect(packageVersion(value, "构建信息").label).toBe(value);
    }
  });
});
