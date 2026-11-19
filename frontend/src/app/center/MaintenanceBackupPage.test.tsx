import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { MaintenanceBackupPage } from "./MaintenanceBackupPage";
import { MaintenanceRelationsPage } from "./MaintenanceRelationsPage";

const entry = "/api/maintenance/nodes/a";
const target = { targetId: "hr-schema", settingsRevision: 7 };
const plan = { revision: 0, enabled: false, zone: "UTC+08:00", time: "02:30" };
const jobs = {
  read: "/backup-plan-read-jobs",
  update: "/backup-plan-update-jobs",
  history: "/backup-history-jobs",
  remove: "/backup-artifact-delete-jobs",
};
const artifactToken = "a".repeat(64);
const artifact = {
  attemptId: "backup-attempt-1", state: "ARTIFACT_UNVERIFIED", reason: "DEXP_EXIT_ZERO", sizeBytes: 1024,
  startedAt: "2026-11-11T08:01:00Z", finishedAt: "2026-11-11T08:02:00Z",
  artifactState: "AVAILABLE", artifactToken,
};
const json = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status });
const path = (url: unknown) => new URL(String(url)).pathname;
const success = (taskId: string, data: unknown) => json({ taskId, status: "SUCCEEDED", outcome: "SUCCEEDED", data });
const result = (taskId: string, status: "FAILED_SAFE" | "UNKNOWN", reason?: string) =>
  json({ taskId, status, outcome: status, data: null, ...(reason ? { reason } : {}) });

function fixture(respond: (route: string, init?: RequestInit) => Response | Promise<Response> | undefined) {
  return vi.spyOn(window, "fetch").mockImplementation(async (url, init) => {
    const route = path(url);
    const response = respond(route, init);
    if (response) return response;
    if (route.endsWith("-targets")) return json({ targets: [target] });
    if (route === "/api/security/unlock") return json({ unlocked: true, unlockToken: "proof" });
    if (route === entry + jobs.read) return json({ taskId: "plan-read-1" }, 202);
    if (route === entry + jobs.read + "/plan-read-1") return success("plan-read-1", { plan });
    throw new Error("Unexpected request " + route);
  });
}

async function unlockFor(action: string, confirmation: string) {
  const user = userEvent.setup();
  await user.click(await screen.findByRole("button", { name: action }));
  await user.type(screen.getByLabelText("二级密码"), "personal-password");
  await user.click(screen.getByRole("button", { name: confirmation }));
  return user;
}

afterEach(() => vi.restoreAllMocks());

describe("maintenance backup workspace", () => {
  it("submits structured export options and queries the same attempt after acceptance", async () => {
    const attemptId = "a2345678-abcd-1234-9876-abcdef123456";
    const start = entry + "/backup-export-start-jobs";
    const status = entry + "/backup-export-status-jobs";
    let verified = false;
    const requests = fixture(route => {
      if (route === start) return json({ taskId: attemptId }, 202);
      if (route === start + "/" + attemptId) return success(attemptId, { attemptId, exportState: "ACCEPTED" });
      if (route === status) return json({ taskId: "export-status-1" }, 202);
      if (route === status + "/export-status-1") return success("export-status-1", { attemptId, exportState: verified ? "EXPORTED" : "UNCONFIRMED" });
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="oneshot-fixture" canSchedule={false} canReadHistory canExport />);
    const user = userEvent.setup();
    await user.click(await screen.findByText("一次性导出高级选项"));
    await user.selectOptions(screen.getByLabelText("表范围"), "include");
    await user.type(screen.getByLabelText("表名"), "markers");
    await user.selectOptions(screen.getByLabelText("分卷大小"), "128M");
    await user.click(screen.getByRole("button", { name: "开始一次性导出" }));
    await user.type(screen.getByLabelText("二级密码"), "personal-password");
    await user.click(screen.getByRole("button", { name: "解锁并导出" }));
    expect(await screen.findByText("已受理，等待导出结果")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "查询导出结果" }));
    expect(await screen.findByText("结果未确认，请稍后按原编号查询")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "开始一次性导出" })).toBeDisabled();
    verified = true;
    await user.click(screen.getByRole("button", { name: "查询导出结果" }));
    expect(await screen.findByText("已导出，可在执行历史中查看")).toBeInTheDocument();
    const payload = (url: string) => JSON.parse(String(requests.mock.calls.find(([request]) => path(request) === url)?.[1]?.body));
    expect(payload(start).options).toEqual({ includeTables: ["MARKERS"], volumeSize: "128M" });
    expect(payload(status).export).toEqual({ attemptId });
  });

  it.each([undefined, "MYSQL"] as const)("reports a truncated download for %s without saving it", async databaseType => {
    const row = databaseType ? { ...artifact, databaseType, reason: "MYSQLDUMP_EXIT_ZERO" } : artifact;
    const fetch = fixture(route => {
      if (route === entry + jobs.history) return json({ taskId: "history-download" }, 202);
      if (route === entry + jobs.history + "/history-download") return success("history-download", { limit: 30, attempts: [row] });
      if (route === entry + "/backup-artifact-download-jobs") {
        return new Response(new Uint8Array(3), { headers: {
          "Content-Type": "application/octet-stream", "Content-Length": "1024",
        } });
      }
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken={"backup-download-" + (databaseType ?? "DM")} canSchedule={false} canReadHistory canDownload />);
    const user = await unlockFor("读取备份历史", "解锁并读取");
    const download = await screen.findByRole("button", { name: `下载备份文件 ${artifact.attemptId}` });
    await user.click(download);
    expect(await screen.findByRole("alert")).toHaveTextContent("下载未完成，请重新发起");
    expect(screen.queryByText("已交给浏览器保存")).toBeNull();
    const submitted = fetch.mock.calls.find(([url]) => path(url) === entry + "/backup-artifact-download-jobs");
    expect(JSON.parse(String(submitted?.[1]?.body)).artifact).toEqual({
      attemptId: artifact.attemptId, artifactToken, sizeBytes: 1024, ...(databaseType ? { databaseType } : {}),
    });
    expect(download).toBeEnabled();
  });

  it("explains the brief target hold after a download and lets the operator retry history", async () => {
    vi.stubGlobal("URL", class extends URL {
      static createObjectURL = vi.fn(() => "blob:backup-receipt");
      static revokeObjectURL = vi.fn();
    });
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
    let historyRequests = 0;
    try {
      fixture(route => {
        if (route === entry + jobs.history) {
          historyRequests++;
          if (historyRequests === 2) {
            return json({ error: { code: "TARGET_BUSY", message: "目标已有任务，请稍后重试" } }, 409);
          }
          return json({ taskId: "history-" + historyRequests }, 202);
        }
        if (route.startsWith(entry + jobs.history + "/")) {
          return success(route.split("/").pop()!, { limit: 30, attempts: [artifact] });
        }
        if (route === entry + "/backup-artifact-download-jobs") {
          return new Response(new Uint8Array(artifact.sizeBytes), { headers: {
            "Content-Type": "application/octet-stream", "Content-Length": String(artifact.sizeBytes),
          } });
        }
      });
      render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-download-receipt" canSchedule={false} canReadHistory canDownload />);
      const user = await unlockFor("读取备份历史", "解锁并读取");
      await user.click(await screen.findByRole("button", { name: "下载备份文件 " + artifact.attemptId }));
      await screen.findByText("已交给浏览器保存");
      const history = screen.getByRole("button", { name: "读取备份历史" });
      await user.click(history);
      expect(await screen.findByRole("alert")).toHaveTextContent("此数据库仍有任务运行或等待节点回执，请稍后重试");
      expect(screen.getByText("已交给浏览器保存")).toBeInTheDocument();
      expect(history).toBeEnabled();
      expect(historyRequests).toBe(2);
      expect(screen.getByRole("row", { name: new RegExp(artifact.attemptId) })).toBeInTheDocument();
      await user.click(history);
      await screen.findByText("历史已读取");
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
      expect(historyRequests).toBe(3);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("saves a completed MySQL artifact with the SQL extension", async () => {
    vi.stubGlobal("URL", class extends URL {
      static createObjectURL = vi.fn(() => "blob:sql-backup");
      static revokeObjectURL = vi.fn();
    });
    let savedName: string | undefined;
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) {
      savedName = this.download;
    });
    try {
      const row = { ...artifact, databaseType: "MYSQL", reason: "MYSQLDUMP_EXIT_ZERO" };
      fixture(route => {
        if (route === entry + jobs.history) return json({ taskId: "history-sql" }, 202);
        if (route === entry + jobs.history + "/history-sql") return success("history-sql", { limit: 30, attempts: [row] });
        if (route === entry + "/backup-artifact-download-jobs") {
          return new Response(new Uint8Array(row.sizeBytes), { headers: {
            "Content-Type": "application/octet-stream", "Content-Length": String(row.sizeBytes),
          } });
        }
      });
      render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-sql-save" canSchedule={false} canReadHistory canDownload />);
      const user = await unlockFor("读取备份历史", "解锁并读取");
      await user.click(await screen.findByRole("button", { name: "下载备份文件 " + artifact.attemptId }));
      await waitFor(() => expect(savedName).toBe("backup-" + artifact.attemptId + ".sql"));
    } finally {
      vi.unstubAllGlobals();
    }
  });
  it("confirms the exact artifact, unlocks the current window, and retains the original size after removal", async () => {
    const fetch = fixture(route => {
      if (route === entry + jobs.history) return json({ taskId: "history-1" }, 202);
      if (route === entry + jobs.history + "/history-1") return success("history-1", { limit: 30, attempts: [artifact] });
      if (route === "/api/security/lock") return json({ locked: true });
      if (route === entry + jobs.remove) return json({ taskId: "remove-1" }, 202);
      if (route === entry + jobs.remove + "/remove-1") return success("remove-1", { attemptId: artifact.attemptId, removed: true });
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-delete" canSchedule={false} canReadHistory canDelete />);
    const user = await unlockFor("读取备份历史", "解锁并读取");
    const remove = await screen.findByRole("button", { name: `删除备份文件 ${artifact.attemptId}` });
    await user.click(screen.getByRole("button", { name: "锁定当前窗口" }));
    await user.click(remove);
    const dialog = screen.getByRole("dialog", { name: "删除备份文件" });
    expect(dialog).toHaveTextContent(artifact.attemptId);
    expect(dialog).toHaveTextContent(target.targetId);
    expect(dialog).toHaveTextContent("1 KiB");
    expect(dialog).toHaveTextContent("删除后无法恢复");
    expect(dialog).not.toHaveTextContent(artifactToken);
    expect(fetch.mock.calls.some(([url]) => path(url) === entry + jobs.remove)).toBe(false);
    await user.click(within(dialog).getByRole("button", { name: "确认删除" }));
    await user.type(screen.getByLabelText("二级密码"), "personal-password");
    await user.click(screen.getByRole("button", { name: "解锁并删除" }));
    expect(await screen.findByText("备份文件已删除")).toBeInTheDocument();
    const row = screen.getByRole("row", { name: new RegExp(artifact.attemptId) });
    expect(row).toHaveTextContent("文件已移除");
    expect(row).toHaveTextContent("1 KiB");
    expect(within(row).getByRole("button", { name: `删除备份文件 ${artifact.attemptId}` })).toBeDisabled();
    const [, historyInit] = fetch.mock.calls.find(([url]) => path(url) === entry + jobs.history)!;
    const [, removeInit] = fetch.mock.calls.find(([url]) => path(url) === entry + jobs.remove)!;
    const historyRequest = JSON.parse(String(historyInit?.body));
    expect(JSON.parse(String(removeInit?.body))).toEqual({ ...target, windowId: historyRequest.windowId,
      requestKey: expect.stringMatching(/^[a-f0-9]{32}$/), artifact: { attemptId: artifact.attemptId, artifactToken } });
    expect(new Headers(removeInit?.headers).get("X-Unlock-Token")).toBe("proof");
  });

  it("requires both grants and matching history and deletion target revisions", async () => {
    const fetch = fixture(route => {
      if (route === entry + "/backup-artifact-delete-targets") return json({ targets: [{ ...target, settingsRevision: 8 }] });
      if (route === entry + jobs.history) return json({ taskId: "history-1" }, 202);
      if (route === entry + jobs.history + "/history-1") return success("history-1", { limit: 30, attempts: [artifact] });
    });
    const { rerender } = render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-mismatched-delete" canSchedule={false} canReadHistory={false} canDelete />);
    await screen.findByRole("option", { name: "暂无可用数据库目标" });
    expect(fetch).not.toHaveBeenCalled();
    rerender(<MaintenanceBackupPage nodeId="a" csrfToken="backup-mismatched-delete" canSchedule={false} canReadHistory canDelete />);
    await unlockFor("读取备份历史", "解锁并读取");
    expect(await screen.findByRole("button", { name: `删除备份文件 ${artifact.attemptId}` })).toBeDisabled();
    expect(fetch.mock.calls.some(([url]) => path(url) === entry + "/backup-artifact-delete-targets")).toBe(true);
  });

  it("retains an unknown removal task and only allows rechecking the same task", async () => {
    let verified = false;
    const fetch = fixture(route => {
      if (route === entry + jobs.history) return json({ taskId: "history-1" }, 202);
      if (route === entry + jobs.history + "/history-1") return success("history-1", { limit: 30, attempts: [artifact] });
      if (route === entry + jobs.remove) return json({ taskId: "remove-unknown" }, 202);
      if (route === entry + jobs.remove + "/remove-unknown") return verified
        ? json({ taskId: "remove-unknown", status: "UNKNOWN", outcome: "UNKNOWN", data: null, verifiedOutcome: "SUCCEEDED" })
        : result("remove-unknown", "UNKNOWN");
    });
    const { unmount } = render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-unknown-delete" canSchedule={false} canReadHistory canDelete />);
    const user = await unlockFor("读取备份历史", "解锁并读取");
    await user.click(await screen.findByRole("button", { name: `删除备份文件 ${artifact.attemptId}` }));
    await user.click(screen.getByRole("button", { name: "确认删除" }));
    expect(await screen.findByText("删除结果未确认")).toBeInTheDocument();
    expect(screen.getByText("remove-unknown")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: `删除备份文件 ${artifact.attemptId}` })).toBeDisabled();
    unmount();
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-unknown-delete" canSchedule={false} canReadHistory canDelete />);
    await user.click(await screen.findByRole("button", { name: "重新查询任务" }));
    await waitFor(() => expect(fetch.mock.calls.filter(([url]) => path(url) === entry + jobs.remove + "/remove-unknown")).toHaveLength(2));
    expect(fetch.mock.calls.filter(([url]) => path(url) === entry + jobs.remove)).toHaveLength(1);
    expect(screen.queryByRole("button", { name: "确认提交结果" })).not.toBeInTheDocument();
    verified = true;
    await user.click(screen.getByRole("button", { name: "重新查询任务" }));
    expect(await screen.findByText("已核实文件已删除，请重新读取备份历史")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "读取备份历史" })).toBeEnabled();
    expect(fetch.mock.calls.filter(([url]) => path(url) === entry + jobs.remove)).toHaveLength(1);
  });

  it("lets the operator explicitly continue a pending removal and preserves the row when the artifact is busy", async () => {
    const fetch = fixture(route => {
      if (route === entry + jobs.history) return json({ taskId: "history-1" }, 202);
      if (route === entry + jobs.history + "/history-1") return success("history-1",
        { limit: 30, attempts: [{ ...artifact, artifactState: "DELETE_PENDING" }] });
      if (route === entry + jobs.remove) return json({ taskId: "remove-busy" }, 202);
      if (route === entry + jobs.remove + "/remove-busy") return result("remove-busy", "FAILED_SAFE", "ARTIFACT_BUSY");
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-busy-delete" canSchedule={false} canReadHistory canDelete />);
    const user = await unlockFor("读取备份历史", "解锁并读取");
    const retry = await screen.findByRole("button", { name: `继续删除备份文件 ${artifact.attemptId}` });
    await user.click(retry);
    await user.keyboard("{Escape}");
    expect(retry).toHaveFocus();
    expect(fetch.mock.calls.some(([url]) => path(url) === entry + jobs.remove)).toBe(false);
    await user.click(retry);
    await user.click(screen.getByRole("button", { name: "确认删除" }));
    expect(await screen.findByText("备份文件正在使用，请稍后重试")).toBeInTheDocument();
    expect(screen.getByText("移除待完成")).toBeInTheDocument();
    expect(retry).toBeEnabled();
  });

  it("fetches only permitted target lists and displays unverified artifacts distinctly from failed exports", async () => {
    const fetch = fixture(route => {
      if (route === entry + jobs.history) return json({ taskId: "history-1" }, 202);
      if (route === entry + jobs.history + "/history-1") return success("history-1", { limit: 30, attempts: [
        { attemptId: "b410d5a7-0706-45dd-bbe7-ef03b6c20998", state: "ARTIFACT_UNVERIFIED", reason: "DEXP_EXIT_ZERO",
          startedAt: "2026-11-11T08:01:00Z", finishedAt: "2026-11-11T08:02:00Z", sizeBytes: 1024,
          artifactState: "AVAILABLE", artifactToken },
        { attemptId: "3b719ac0-0b3f-452d-83fd-9b7dbc5512d1", state: "FAILED", reason: "DEXP_TIMEOUT",
          startedAt: "2026-11-10T08:00:00Z", finishedAt: "2026-11-10T08:01:00Z" },
      ] });
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-history" canSchedule={false} canReadHistory />);
    await unlockFor("读取备份历史", "解锁并读取");
    expect(await screen.findByText("文件待验证")).toBeInTheDocument();
    expect(screen.getByText("导出超时")).toBeInTheDocument();
    expect(screen.getByText("1 KiB")).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "备份计划" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /下载|删除/ })).not.toBeInTheDocument();
    expect(fetch.mock.calls.map(([url]) => path(url))).toEqual([
      entry + "/backup-history-targets", "/api/security/unlock", entry + jobs.history, entry + jobs.history + "/history-1",
    ]);
  });

  it("saves a verified revision zero using the current database target and unchanged time zone", async () => {
    const fetch = fixture(route => {
      if (route === entry + jobs.update) return json({ taskId: "plan-update-1" }, 202);
      if (route === entry + jobs.update + "/plan-update-1")
        return success("plan-update-1", { plan: { ...plan, enabled: true, revision: 1 } });
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-update" canSchedule canReadHistory={false} />);
    const user = await unlockFor("读取备份计划", "解锁并读取");
    const checkbox = await screen.findByRole("checkbox", { name: "启用自动备份" });
    expect(checkbox).not.toBeChecked();
    expect(screen.getByLabelText("时区")).toHaveValue("UTC+08:00");
    await user.click(checkbox);
    await user.click(screen.getByRole("button", { name: "保存计划" }));
    expect(await screen.findByText("计划已保存")).toBeInTheDocument();
    expect(checkbox).toBeChecked();
    expect(screen.queryByRole("heading", { name: "执行历史" })).not.toBeInTheDocument();
    const submits = fetch.mock.calls.filter(([url, init]) => path(url).endsWith("-jobs") && init?.method === "POST");
    const read = JSON.parse(String(submits[0][1]?.body));
    const write = JSON.parse(String(submits[1][1]?.body));
    expect(write).toEqual({ ...target, requestKey: expect.stringMatching(/^[a-f0-9]{32}$/), windowId: read.windowId,
      update: { expectedRevision: 0, enabled: true, zone: "UTC+08:00", time: "02:30" } });
    expect(write.requestKey).not.toBe(read.requestKey);
    expect(new Headers(submits[1][1]?.headers).get("X-Unlock-Token")).toBe("proof");
    expect(new Headers(submits[1][1]?.headers).get("X-CSRF-Token")).toBe("backup-update");
    expect(sessionStorage.length).toBe(0);
  });

  it("discards the editable revision after a version conflict and requires a fresh read", async () => {
    fixture(route => {
      if (route === entry + jobs.update) return json({ taskId: "update-conflict" }, 202);
      if (route === entry + jobs.update + "/update-conflict") return result("update-conflict", "FAILED_SAFE", "REVISION_CONFLICT");
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-conflict" canSchedule canReadHistory={false} />);
    const user = await unlockFor("读取备份计划", "解锁并读取");
    await user.click(await screen.findByRole("checkbox", { name: "启用自动备份" }));
    await user.click(screen.getByRole("button", { name: "保存计划" }));
    expect(await screen.findByText("计划版本已变更，请重新读取备份计划")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "保存计划" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "读取备份计划" })).toBeEnabled();
  });

  it("prompts the operator to choose another zone after a safe executor refusal", async () => {
    const submitted: unknown[] = [];
    fixture((route, init) => {
      if (route === entry + jobs.read + "/plan-read-1") return success("plan-read-1", { plan: { ...plan, zone: "America/Future_City" } });
      if (route === entry + jobs.update) {
        submitted.push(JSON.parse(String(init?.body)).update);
        return json({ taskId: "update-zone-" + submitted.length }, 202);
      }
      if (route === entry + jobs.update + "/update-zone-1") return result("update-zone-1", "FAILED_SAFE", "INVALID_ZONE");
      if (route === entry + jobs.update + "/update-zone-2")
        return success("update-zone-2", { plan: { ...plan, zone: "Asia/Shanghai", enabled: true, revision: 1 } });
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-invalid-zone" canSchedule canReadHistory={false} />);
    const user = await unlockFor("读取备份计划", "解锁并读取");
    await user.click(await screen.findByRole("checkbox", { name: "启用自动备份" }));
    await user.click(screen.getByRole("button", { name: "保存计划" }));
    expect(await screen.findByText("备份执行器无法使用所选时区，请更换时区后重试")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "保存计划" })).toBeDisabled();
    await user.selectOptions(screen.getByLabelText("时区"), "Asia/Shanghai");
    await user.click(screen.getByRole("button", { name: "保存计划" }));
    expect(await screen.findByText("计划已保存")).toBeInTheDocument();
    expect(submitted).toEqual([
      { expectedRevision: 0, enabled: true, zone: "America/Future_City", time: "02:30" },
      { expectedRevision: 0, enabled: true, zone: "Asia/Shanghai", time: "02:30" },
    ]);
  });

  it("replays a lost update submission with the same payload and keeps editing disabled on an unknown result", async () => {
    const requests: unknown[] = [];
    fixture((route, init) => {
      if (route === entry + jobs.update) {
        requests.push(init?.body);
        if (requests.length === 1) throw new TypeError("connection interrupted");
        return json({ taskId: "update-unknown" }, 202);
      }
      if (route === entry + jobs.update + "/update-unknown") return result("update-unknown", "UNKNOWN");
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-unknown" canSchedule canReadHistory={false} />);
    const user = await unlockFor("读取备份计划", "解锁并读取");
    await user.click(await screen.findByRole("checkbox", { name: "启用自动备份" }));
    await user.click(screen.getByRole("button", { name: "保存计划" }));
    await user.click(await screen.findByRole("button", { name: "确认提交结果" }));
    expect(await screen.findByText("保存结果未确认")).toBeInTheDocument();
    expect(requests).toHaveLength(2);
    expect(requests[1]).toBe(requests[0]);
    expect(screen.getByRole("button", { name: "保存计划" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "重新查询任务" })).toBeEnabled();
  });

  it("ignores a late plan response after switching entry nodes", async () => {
    let finish!: (response: Response) => void;
    const deferred = new Promise<Response>(resolve => { finish = resolve; });
    const fetch = fixture(route => {
      if (route === entry + jobs.read + "/plan-read-1") return deferred;
      if (route.startsWith("/api/maintenance/nodes/b/")) return json({ targets: [{ ...target, targetId: "second-db" }] });
    });
    const page = (nodeId: string) => <MaintenanceBackupPage nodeId={nodeId} csrfToken="backup-switch" canSchedule canReadHistory={false} />;
    const { rerender } = render(page("a"));
    await unlockFor("读取备份计划", "解锁并读取");
    await waitFor(() => expect(fetch.mock.calls.some(([url]) => path(url).endsWith("/plan-read-1"))).toBe(true));
    const oldRead = fetch.mock.calls.find(([url]) => path(url).endsWith("/plan-read-1"))?.[1];
    rerender(page("b"));
    expect(oldRead?.signal?.aborted).toBe(true);
    expect(await screen.findByRole("option", { name: "second-db" })).toBeInTheDocument();
    await act(async () => { finish(success("plan-read-1", { plan })); });
    expect(screen.queryByRole("checkbox", { name: "启用自动备份" })).not.toBeInTheDocument();
  });

  it("keeps a draft read-only when the update receipt does not match the submitted values", async () => {
    let checks = 0;
    fixture(route => {
      if (route === entry + jobs.update) return json({ taskId: "update-receipt" }, 202);
      if (route === entry + jobs.update + "/update-receipt") {
        ++checks;
        return success("update-receipt", { plan: { ...plan, enabled: checks > 1, revision: 1 } });
      }
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-update-receipt" canSchedule canReadHistory={false} />);
    const user = await unlockFor("读取备份计划", "解锁并读取");
    await user.click(await screen.findByRole("checkbox", { name: "启用自动备份" }));
    await user.click(screen.getByRole("button", { name: "保存计划" }));
    expect(await screen.findByText("保存回执与提交内容不一致")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "保存计划" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: "重新查询任务" }));
    expect(await screen.findByText("计划已保存")).toBeInTheDocument();
    expect(checks).toBe(2);
  });

  it("requires fresh database targets after an admission scope rejection", async () => {
    let reads = 0;
    fixture(route => {
      if (route === entry + "/backup-plan-read-targets") return json({ targets: [{ ...target, settingsRevision: 7 + reads++ }] });
      if (route === entry + jobs.update) return json({ error: { code: "TARGET_UNAVAILABLE" } }, 409);
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-target-changed" canSchedule canReadHistory={false} />);
    const user = await unlockFor("读取备份计划", "解锁并读取");
    await user.click(await screen.findByRole("checkbox", { name: "启用自动备份" }));
    await user.click(screen.getByRole("button", { name: "保存计划" }));
    expect(await screen.findByText("数据库目标已变更，请刷新数据库目标")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "读取备份计划" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: "重新读取目标" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "读取备份计划" })).toBeEnabled());
    expect(reads).toBe(2);
  });

  it("discards a resumed plan result from before the database target settings revision changed", async () => {
    let settingsRevision = 7;
    let submissions = 0;
    let oldChecks = 0;
    const fetch = fixture(route => {
      if (route.endsWith("-targets")) return json({ targets: [{ ...target, settingsRevision }] });
      if (route === entry + jobs.read) return json({ taskId: "scoped-plan-" + ++submissions }, 202);
      if (route === entry + jobs.read + "/scoped-plan-1") {
        if (++oldChecks === 1) return new Promise<Response>(() => undefined);
        return success("scoped-plan-1", { plan });
      }
      if (route === entry + jobs.read + "/scoped-plan-2") return success("scoped-plan-2", { plan: { ...plan, time: "04:30" } });
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken="backup-scope-revision" canSchedule canReadHistory={false} />);
    const user = await unlockFor("读取备份计划", "解锁并读取");
    await waitFor(() => expect(oldChecks).toBe(1));
    const previous = fetch.mock.calls.find(([url]) => path(url).endsWith("/scoped-plan-1"))?.[1]?.signal;
    settingsRevision = 8;
    await user.click(screen.getByRole("button", { name: "刷新数据库目标" }));
    expect(previous?.aborted).toBe(true);
    expect(await screen.findByText("数据库目标已变更，请重新读取备份计划")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "保存计划" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "读取备份计划" }));
    expect(await screen.findByLabelText("每日执行时间")).toHaveValue("04:30");
  });

  it.each(["ACCESS_DENIED", "TARGET_UNAVAILABLE"])("retains the original update when a replay is denied with %s", async code => {
    const submissions: unknown[] = [];
    fixture((route, init) => {
      if (route === entry + jobs.update) {
        submissions.push(init?.body);
        if (submissions.length === 1) throw new TypeError("connection interrupted");
        if (submissions.length === 2) return json({ error: { code } }, code === "ACCESS_DENIED" ? 403 : 409);
        return json({ taskId: "restored-update" }, 202);
      }
      if (route === entry + jobs.update + "/restored-update") return success("restored-update", { plan: { ...plan, enabled: true, revision: 1 } });
    });
    render(<MaintenanceBackupPage nodeId="a" csrfToken={"backup-replay-" + code} canSchedule canReadHistory={false} />);
    const user = await unlockFor("读取备份计划", "解锁并读取");
    await user.click(await screen.findByRole("checkbox", { name: "启用自动备份" }));
    await user.click(screen.getByRole("button", { name: "保存计划" }));
    await user.click(await screen.findByRole("button", { name: "确认提交结果" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("提交结果未确认");
    await user.click(screen.getByRole("button", { name: "确认提交结果" }));
    expect(await screen.findByText("计划已保存")).toBeInTheDocument();
    expect(submissions).toEqual([submissions[0], submissions[0], submissions[0]]);
  });

  it("preserves unresolved updates across temporary grant changes", async () => {
    let submissions = 0;
    fixture(route => {
      if (route === entry + jobs.update) {
        if (++submissions === 1) throw new TypeError("connection interrupted");
        return json({ taskId: "restored-grant-update" }, 202);
      }
      if (route === entry + jobs.update + "/restored-grant-update")
        return success("restored-grant-update", { plan: { ...plan, enabled: true, revision: 1 } });
    });
    const page = (canSchedule: boolean) => <MaintenanceBackupPage nodeId="a" csrfToken="backup-grant-changed" canSchedule={canSchedule} canReadHistory />;
    const { rerender } = render(page(true));
    const user = await unlockFor("读取备份计划", "解锁并读取");
    await user.click(await screen.findByRole("checkbox", { name: "启用自动备份" }));
    await user.click(screen.getByRole("button", { name: "保存计划" }));
    await screen.findByRole("button", { name: "确认提交结果" });
    rerender(page(false));
    expect(await screen.findByRole("button", { name: "读取备份历史" })).toBeDisabled();
    expect(screen.queryByRole("button", { name: "确认提交结果" })).not.toBeInTheDocument();
    rerender(page(true));
    await user.click(await screen.findByRole("button", { name: "确认提交结果" }));
    expect(await screen.findByText("计划已保存")).toBeInTheDocument();
  });

  it("resumes an unknown plan read by querying its task instead of submitting a new read", async () => {
    let checks = 0;
    const fetch = fixture(route => {
      if (route === entry + jobs.read + "/plan-read-1")
        return ++checks === 1 ? result("plan-read-1", "UNKNOWN") : success("plan-read-1", { plan });
      if (route.startsWith("/api/maintenance/nodes/b/")) return json({ targets: [] });
    });
    const page = (nodeId: string) => <MaintenanceBackupPage nodeId={nodeId} csrfToken="backup-unknown-read" canSchedule canReadHistory={false} />;
    const { rerender } = render(page("a"));
    const user = await unlockFor("读取备份计划", "解锁并读取");
    expect(await screen.findByText("读取结果未确认")).toBeInTheDocument();
    rerender(page("b"));
    rerender(page("a"));
    expect(await screen.findByText("读取结果未确认")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "读取备份计划" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: "重新查询任务" }));
    expect(await screen.findByText("计划已读取")).toBeInTheDocument();
    expect(fetch.mock.calls.filter(([url]) => path(url) === entry + jobs.read)).toHaveLength(1);
  });

  it("locks the shared browser window from a backup node with no database targets", async () => {
    const fetch = fixture(route => {
      if (route === entry + "/relations-jobs") return json({ taskId: "relation-1" }, 202);
      if (route === entry + "/relations-jobs/relation-1")
        return json({ taskId: "relation-1", status: "SUCCEEDED", outcome: "SUCCEEDED", tableCount: 3 });
      if (route.startsWith("/api/maintenance/nodes/b/")) return json({ targets: [] });
      if (route === "/api/security/lock") return new Response(null, { status: 204 });
    });
    const csrfToken = "backup-shared-window";
    const relations = <MaintenanceRelationsPage nodeId="a" csrfToken={csrfToken} />;
    const { rerender } = render(relations);
    const user = await unlockFor("读取表数量", "解锁并读取");
    expect(await screen.findByText("3 张")).toBeInTheDocument();
    rerender(<MaintenanceBackupPage nodeId="b" csrfToken={csrfToken} canSchedule canReadHistory />);
    await user.click(await screen.findByRole("button", { name: "锁定当前窗口" }));
    await waitFor(() => expect(screen.queryByRole("button", { name: "锁定当前窗口" })).not.toBeInTheDocument());
    const requestBody = (endpoint: string) =>
      JSON.parse(String(fetch.mock.calls.find(([url]) => path(url) === "/api/security/" + endpoint)?.[1]?.body));
    expect(requestBody("lock").windowId).toBe(requestBody("unlock").windowId);
    rerender(relations);
    await user.click(await screen.findByRole("button", { name: "读取表数量" }));
    expect(screen.getByLabelText("二级密码")).toBeInTheDocument();
  });
});
