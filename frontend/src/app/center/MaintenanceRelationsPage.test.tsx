import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { MaintenanceRelationsPage } from "./MaintenanceRelationsPage";

const entry = "/api/maintenance/nodes/a";
const target = { targetId: "hr-schema", settingsRevision: 7 };
const jobId = "12345678-1234-1234-1234-123456789abc";
const json = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status });
const path = (url: unknown) => new URL(String(url)).pathname;
const error = (code: string, status: number) => json({ error: { code } }, status);
const job = (status: string, outcome: string | null = null, tableCount: number | null = null) =>
  json({ taskId: jobId, status, outcome, tableCount });

afterEach(() => vi.restoreAllMocks());

async function enterPassword() {
  const user = userEvent.setup();
  await user.click(await screen.findByRole("button", { name: "读取表数量" }));
  await user.type(screen.getByLabelText("二级密码"), "personal-password");
  await user.click(screen.getByRole("button", { name: "解锁并读取" }));
}

describe("maintenance database relations", () => {
  it.each(["DM", "MYSQL"] as const)("shows %s analysis returned through the entry", async (databaseType) => {
    const evidence = databaseType === "DM" ? "SYS.SYSDEPENDENCIES" : "VIEW_TABLE_USAGE";
    const kind = databaseType === "DM" ? "DEPENDENCY" : "VIEW_REFERENCE";
    const fetch = vi.spyOn(window, "fetch").mockImplementation(async url => {
      switch (path(url)) {
        case entry + "/relations-targets":
        case entry + "/relations-analysis-targets": return json({ targets: [{ ...target, ...(databaseType === "MYSQL" ? { databaseType } : {}) }] });
        case "/api/security/unlock": return json({ unlocked: true, unlockToken: "proof" });
        case entry + "/relations-analysis-jobs": return json({ taskId: jobId }, 202);
        case entry + "/relations-analysis-jobs/" + jobId:
          return json({ taskId: jobId, status: "SUCCEEDED", outcome: "SUCCEEDED", data: {
            schema: "HR_LOCAL", databaseType, query: "EMP.ID", analysis: "references",
            rootId: "column", truncated: true, nodes: [
              { id: "column", name: "EMP.ID", type: "COLUMN" },
              { id: "trigger", name: "TRG_EMP_SYNC", type: "TRIGGER" },
            ], edges: [{ source: "trigger", target: "column", kind, evidence }],
            warnings: ["部分字典不可读"],
          } });
        default: throw new Error("Unexpected path " + path(url));
      }
    });
    render(<MaintenanceRelationsPage nodeId="a" csrfToken={"analysis-session-" + databaseType} />);
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "关系分析" }));
    await user.type(await screen.findByLabelText("对象或字段"), "EMP.ID");
    if (databaseType === "MYSQL") {
      expect(screen.queryByLabelText("分析深度")).not.toBeInTheDocument();
      expect(screen.getByText("按一层外键关系分析")).toBeInTheDocument();
    }
    await user.selectOptions(screen.getByLabelText("分析方式"), "references");
    const candidates = screen.queryByRole("checkbox");
    if (databaseType === "MYSQL") expect(candidates).not.toBeInTheDocument();
    else expect(candidates).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "分析关系" }));
    await user.type(screen.getByLabelText("二级密码"), "personal-password");
    await user.click(screen.getByRole("button", { name: "解锁并读取" }));
    expect(await screen.findByRole("heading", { name: "对象引用结果" })).toBeInTheDocument();
    expect(screen.getAllByText("TRG_EMP_SYNC").length).toBeGreaterThan(0);
    expect(screen.getByText(evidence)).toBeInTheDocument();
    const source = screen.queryByRole("button", { name: "查看源码 TRG_EMP_SYNC" });
    if (databaseType === "MYSQL") expect(source).not.toBeInTheDocument();
    else expect(source).toBeInTheDocument();
    expect(screen.getByText("部分字典不可读")).toBeInTheDocument();
    const request = fetch.mock.calls.find(([url]) => path(url) === entry + "/relations-analysis-jobs")?.[1];
    expect(JSON.parse(String(request?.body))).toMatchObject({ ...target, query: {
      query: "EMP.ID", analysis: "references", direction: "both", depth: 2, candidates: false,
    } });
    expect(new Headers(request?.headers).get("X-Unlock-Token")).toBe("proof");
  });


  it.each([
    { databaseType: "DM", changed: false },
    { databaseType: "DM", changed: true },
    { databaseType: "MYSQL", changed: false },
  ])("checks $databaseType source continuation (changed=$changed)", async ({ databaseType, changed }) => {
    const sourceVersion = "a".repeat(64);
    let sourceSubmissions = 0;
    const fetch = vi.spyOn(window, "fetch").mockImplementation(async url => {
      switch (path(url)) {
        case entry + "/relations-targets":
        case entry + "/relations-analysis-targets":
        case entry + "/relations-source-targets": return json({ targets: [target] });
        case "/api/security/unlock": return json({ unlocked: true, unlockToken: "proof" });
        case entry + "/relations-analysis-jobs": return json({ taskId: jobId }, 202);
        case entry + "/relations-analysis-jobs/" + jobId:
          return json({ taskId: jobId, status: "SUCCEEDED", outcome: "SUCCEEDED", data: {
            schema: "HR_LOCAL", databaseType, query: "P_EMP", analysis: "references",
            rootId: "procedure", truncated: false,
            nodes: [{ id: "procedure", name: "P_EMP", type: "PROCEDURE", sourceAvailable: databaseType === "MYSQL" }],
            edges: [], warnings: [],
          } });
        case entry + "/relations-source-jobs": return json({ taskId: "source-" + ++sourceSubmissions }, 202);
        case entry + "/relations-source-jobs/source-1":
        case entry + "/relations-source-jobs/source-2":
        case entry + "/relations-source-jobs/source-3": {
          const id = path(url).split("/").pop();
          const first = id === "source-1";
          const restarted = id === "source-3";
          const versionChanged = changed && id === "source-2";
          return json({ taskId: id, status: "SUCCEEDED", outcome: "SUCCEEDED", data: {
            schema: "HR_LOCAL", name: "P_EMP", type: "PROCEDURE",
            line: first || restarted ? 0 : 8, offset: first || restarted ? 0 : 4,
            text: first ? "CREATE PROCEDURE P_EMP" : restarted ? "CREATE OR REPLACE PROCEDURE P_EMP" : versionChanged ? "" : "END;",
            nextLine: first ? 8 : null, nextOffset: first ? 4 : null, limited: false, changed: versionChanged,
            sourceVersion: versionChanged || restarted ? "b".repeat(64) : sourceVersion,
          } });
        }
        default: throw new Error("Unexpected path " + path(url));
      }
    });
    render(<MaintenanceRelationsPage nodeId="a" csrfToken={"object-source-" + databaseType + changed} />);
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "关系分析" }));
    await user.type(await screen.findByLabelText("对象或字段"), "P_EMP");
    await user.selectOptions(screen.getByLabelText("分析方式"), "references");
    await user.click(screen.getByRole("button", { name: "分析关系" }));
    await user.type(screen.getByLabelText("二级密码"), "personal-password");
    await user.click(screen.getByRole("button", { name: "解锁并读取" }));
    await user.click(await screen.findByRole("button", { name: "查看源码 P_EMP" }));
    await user.click(await screen.findByRole("button", { name: "读取源码" }));
    expect(await screen.findByText("CREATE PROCEDURE P_EMP")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "读取下一段" }));
    if (changed) {
      expect(await screen.findByText("源码定义已变更，请从头读取。")).toBeInTheDocument();
      expect(screen.queryByLabelText("源码内容")).not.toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "从头读取" }));
      expect(await screen.findByText("CREATE OR REPLACE PROCEDURE P_EMP")).toBeInTheDocument();
    } else {
      expect(await screen.findByText("END;")).toBeInTheDocument();
    }
    expect(screen.queryByText("CREATE PROCEDURE P_EMP")).not.toBeInTheDocument();
    const submitted = fetch.mock.calls.filter(([url]) => path(url) === entry + "/relations-source-jobs")
      .map(([, init]) => JSON.parse(String(init?.body)));
    const initial = { name: "P_EMP", type: "PROCEDURE", line: 0, offset: 0 };
    expect(submitted.map(request => request.object)).toEqual([
      initial, { ...initial, line: 8, offset: 4, sourceVersion }, ...(changed ? [initial] : []),
    ]);
    expect(submitted.every(request => request.targetId === target.targetId
      && request.settingsRevision === target.settingsRevision)).toBe(true);
    await user.click(screen.getByRole("button", { name: "关闭源码" }));
    expect(screen.queryByLabelText("源码内容")).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "对象引用结果" })).toBeInTheDocument();
  });

  it("shows a scope refusal as an operation that never started and can be retried", async () => {
    vi.spyOn(window, "fetch").mockImplementation(async url => {
      switch (path(url)) {
        case entry + "/relations-targets": return json({ targets: [target] });
        case "/api/security/unlock": return json({ unlocked: true, unlockToken: "proof" });
        case entry + "/relations-jobs": return json({ taskId: jobId }, 202);
        case entry + "/relations-jobs/" + jobId:
          return json({ taskId: jobId, status: "FAILED_SAFE", outcome: "FAILED_SAFE", tableCount: null, reason: "SCOPE_MISMATCH" });
        default: throw new Error("Unexpected path " + path(url));
      }
    });
    render(<MaintenanceRelationsPage nodeId="a" csrfToken="scope-refusal" />);
    await enterPassword();
    expect(await screen.findByText("数据库范围不一致，任务未执行")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "读取表数量" })).toBeEnabled();
  });

  it("locks the current window and requires the secondary password for another task", async () => {
    const fetch = vi.spyOn(window, "fetch").mockImplementation(async url => {
      switch (path(url)) {
        case entry + "/relations-targets": return json({ targets: [target] });
        case "/api/maintenance/nodes/b/relations-targets": return json({ targets: [] });
        case "/api/security/unlock": return json({ unlocked: true, unlockToken: "proof" });
        case "/api/security/lock": return new Response(null, { status: 204 });
        case entry + "/relations-jobs": return json({ taskId: jobId }, 202);
        case entry + "/relations-jobs/" + jobId: return job("SUCCEEDED", "SUCCEEDED", 2);
        default: throw new Error("Unexpected path " + path(url));
      }
    });
    const page = (nodeId: string) => <MaintenanceRelationsPage nodeId={nodeId} csrfToken="lock-session" />;
    const { rerender } = render(page("a"));
    await enterPassword();
    expect(await screen.findByText("2 张")).toBeInTheDocument();
    const user = userEvent.setup();
    rerender(page("b"));
    expect(await screen.findByText("当前服务器暂无可用数据库目标")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "锁定当前窗口" }));
    const locks = fetch.mock.calls.filter(([url]) => path(url) === "/api/security/lock");
    expect(locks).toHaveLength(1);
    expect(JSON.parse(String(locks[0][1]?.body))).toEqual({ windowId: JSON.parse(String(fetch.mock.calls[1][1]?.body)).windowId });
    rerender(page("a"));
    await user.click(await screen.findByRole("button", { name: "读取表数量" }));
    expect(screen.getByLabelText("二级密码")).toBeInTheDocument();
  });

  it("unlocks on demand and reads the accepted job through the entry node", async () => {
    const fetch = vi.spyOn(window, "fetch").mockImplementation(async (url) => {
      switch (path(url)) {
        case entry + "/relations-targets": return json({ targets: [target] });
        case "/api/security/unlock": return json({ unlocked: true, unlockToken: "proof" });
        case entry + "/relations-jobs": return json({ taskId: jobId }, 202);
        case entry + "/relations-jobs/" + jobId: return job("SUCCEEDED", "SUCCEEDED", 0);
        default: throw new Error("Unexpected path " + path(url));
      }
    });
    render(<MaintenanceRelationsPage nodeId="a" csrfToken="first-session" />);
    expect(await screen.findByRole("option", { name: "hr-schema" })).toBeInTheDocument();
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(screen.queryByLabelText("二级密码")).not.toBeInTheDocument();
    await enterPassword();
    expect(await screen.findByText("0 张")).toBeInTheDocument();

    const unlock = fetch.mock.calls[1][1]!;
    const submission = fetch.mock.calls[2][1]!;
    const { windowId } = JSON.parse(String(unlock.body));
    expect(windowId).toMatch(/^[a-f0-9]{32}$/);
    expect(JSON.parse(String(unlock.body))).toEqual({ windowId, password: "personal-password" });
    expect(new Headers(unlock.headers).get("X-CSRF-Token")).toBe("first-session");
    expect(JSON.parse(String(submission.body))).toEqual({ ...target, requestKey: expect.stringMatching(/^[a-f0-9]{32}$/), windowId });
    expect(new Headers(submission.headers).get("X-CSRF-Token")).toBe("first-session");
    expect(new Headers(submission.headers).get("X-Unlock-Token")).toBe("proof");
    expect(new Headers(fetch.mock.calls[3][1]?.headers).has("X-Unlock-Token")).toBe(false);
    expect(sessionStorage.length).toBe(0);
    expect(localStorage.length).toBe(0);
  });

  it("retains the submission key after losing a response and retries only a known task's status", async () => {
    const submissions: unknown[] = [];
    let reads = 0;
    vi.spyOn(window, "fetch").mockImplementation(async (url, init) => {
      switch (path(url)) {
        case entry + "/relations-targets": return json({ targets: [target] });
        case "/api/security/unlock": return json({ unlocked: true, unlockToken: "proof" });
        case entry + "/relations-jobs":
          submissions.push(JSON.parse(String(init?.body)));
          if (submissions.length === 1) throw new TypeError("connection interrupted");
          return json({ taskId: jobId });
        case entry + "/relations-jobs/" + jobId:
          return ++reads === 1 ? error("MAINTENANCE_UNAVAILABLE", 503) : job("UNKNOWN", "UNKNOWN");
        default: throw new Error("Unexpected path " + path(url));
      }
    });
    render(<MaintenanceRelationsPage nodeId="a" csrfToken="second-session" />);
    await enterPassword();
    await userEvent.click(await screen.findByRole("button", { name: "确认提交结果" }));
    expect(submissions).toHaveLength(2);
    expect(submissions[1]).toEqual(submissions[0]);
    await userEvent.click(await screen.findByRole("button", { name: "重试查询状态" }));
    expect(await screen.findByText("结果未确认")).toBeInTheDocument();
    expect(submissions).toHaveLength(2);
    expect(screen.getByRole("button", { name: "读取表数量" })).toBeDisabled();
  });

  it("restores an unresolved request after switching entries and ignores the aborted response", async () => {
    let finish: (response: Response) => void = () => undefined;
    const stalled = new Promise<Response>(resolve => { finish = resolve; });
    const submissions: RequestInit[] = [];
    const fetch = vi.spyOn(window, "fetch").mockImplementation(async (url, init) => {
      switch (path(url)) {
        case entry + "/relations-targets": return json({ targets: [target] });
        case "/api/maintenance/nodes/b/relations-targets": return json({ targets: [] });
        case "/api/security/unlock": return json({ unlocked: true, unlockToken: "proof" });
        case entry + "/relations-jobs":
          submissions.push(init!);
          return submissions.length === 1 ? stalled : json({ taskId: jobId });
        case entry + "/relations-jobs/" + jobId: return job("EXPIRED_BEFORE_DISPATCH");
        default: throw new Error("Unexpected path " + path(url));
      }
    });
    const page = (id: string) => <MaintenanceRelationsPage key={id} nodeId={id} csrfToken="third-session" />;
    const { rerender } = render(page("a"));
    await enterPassword();
    await waitFor(() => expect(submissions).toHaveLength(1));
    expect(screen.getByRole("button", { name: "提交中" })).toBeDisabled();
    rerender(page("b"));
    expect(submissions[0].signal?.aborted).toBe(true);
    expect(await screen.findByText("当前服务器暂无可用数据库目标")).toBeInTheDocument();
    await act(async () => { finish(json({ taskId: jobId })); });
    expect(fetch.mock.calls.some(([url]) => path(url).endsWith(jobId))).toBe(false);

    rerender(page("a"));
    await userEvent.click(await screen.findByRole("button", { name: "确认提交结果" }));
    expect(await screen.findByText("派发前已过期")).toBeInTheDocument();
    expect(submissions[1].body).toBe(submissions[0].body);
  });

  it("polls a dispatched job until it reaches a terminal result", async () => {
    let reads = 0;
    const fetch = vi.spyOn(window, "fetch").mockImplementation(async (url) => {
      switch (path(url)) {
        case entry + "/relations-targets": return json({ targets: [target] });
        case "/api/security/unlock": return json({ unlocked: true, unlockToken: "proof" });
        case entry + "/relations-jobs": return json({ taskId: jobId }, 202);
        case entry + "/relations-jobs/" + jobId:
          return ++reads === 1 ? job("DISPATCHED") : job("FAILED_SAFE", "FAILED_SAFE");
        default: throw new Error("Unexpected path " + path(url));
      }
    });
    render(<MaintenanceRelationsPage nodeId="a" csrfToken="fourth-session" />);
    await enterPassword();
    expect(await screen.findByText("已派发")).toBeInTheDocument();
    expect(await screen.findByText("读取失败", {}, { timeout: 4000 })).toBeInTheDocument();
    expect(fetch.mock.calls.filter(([url]) => path(url).endsWith(jobId))).toHaveLength(2);
  });

  it("reports an expired session without offering to submit", async () => {
    vi.spyOn(window, "fetch").mockResolvedValue(error("SESSION_EXPIRED", 401));
    render(<MaintenanceRelationsPage nodeId="a" csrfToken="expired-session" />);
    expect(await screen.findByRole("alert")).toHaveTextContent("登录已失效，请重新登录");
    expect(screen.queryByRole("button", { name: "读取表数量" })).not.toBeInTheDocument();
  });

  it("requests a fresh proof for the same operation when its previous proof expires", async () => {
    const submitted: RequestInit[] = [];
    let grants = 0;
    vi.spyOn(window, "fetch").mockImplementation(async (url, init) => {
      switch (path(url)) {
        case entry + "/relations-targets": return json({ targets: [target] });
        case "/api/security/unlock": return json({ unlocked: true, unlockToken: `proof-${++grants}` });
        case entry + "/relations-jobs":
          submitted.push(init!);
          return submitted.length === 1 ? error("UNLOCK_DENIED", 403) : json({ taskId: jobId }, 202);
        case entry + "/relations-jobs/" + jobId: return job("SUCCEEDED", "SUCCEEDED", 42);
        default: throw new Error("Unexpected path " + path(url));
      }
    });
    render(<MaintenanceRelationsPage nodeId="a" csrfToken="reunlock-session" />);
    await enterPassword();
    expect(await screen.findByRole("alert")).toHaveTextContent("解锁已失效，请重新输入二级密码");
    expect(screen.getByLabelText("二级密码")).toHaveValue("");
    const user = userEvent.setup();
    await user.type(screen.getByLabelText("二级密码"), "personal-password");
    await user.click(screen.getByRole("button", { name: "解锁并确认" }));
    expect(await screen.findByText("42 张")).toBeInTheDocument();
    expect(submitted[1].body).toBe(submitted[0].body);
    expect(new Headers(submitted[1].headers).get("X-Unlock-Token")).toBe("proof-2");
  });

  it("requires a refresh when the session rejects the CSRF token", async () => {
    vi.spyOn(window, "fetch").mockImplementation(async url =>
      path(url) === entry + "/relations-targets" ? json({ targets: [target] }) : error("CSRF_REJECTED", 403));
    render(<MaintenanceRelationsPage nodeId="a" csrfToken="invalid-csrf" />);
    await enterPassword();
    expect(await screen.findByRole("alert")).toHaveTextContent("安全校验失败，请刷新页面后重试");
    expect(screen.queryByLabelText("二级密码")).not.toBeInTheDocument();
  });
});
