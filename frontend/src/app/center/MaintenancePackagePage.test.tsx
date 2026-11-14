import { fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import { MaintenancePackagePage } from "./MaintenancePackagePage";

afterEach(() => vi.unstubAllGlobals());

it("binds the database upgrade dates and default dry run to the uploaded source", async () => {
  const submissions: unknown[] = [];
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    const reply = (value: unknown) => new Response(JSON.stringify(value), { headers: { "Content-Type": "application/json" } });
    if (url.endsWith("database-upgrade-targets")) return reply({ targets: [{ targetId: "hr2", settingsRevision: 2 }] });
    if (url.endsWith("database-upgrade-history")) return reply({ jobs: [{ taskId: "earlier-trial", targetId: "hr2",
      status: "SUCCEEDED", createdAt: "2026-11-14T05:00:00Z", sha256: "b".repeat(64),
      upgrade: { begin: "2026-11-01 00:00:00", end: "2026-11-14 23:59:59", dryRun: true } }] });
    if (url.endsWith("database-upgrade-jobs")) {
      submissions.push(JSON.parse(String(init?.body)));
      return reply({ taskId: "trial-1" });
    }
    if (url.endsWith("database-upgrade-jobs/trial-1")) return reply({ taskId: "trial-1", status: "SUCCEEDED", outcome: "SUCCEEDED" });
    return reply({ unlocked: true, unlockToken: "proof" });
  }));
  const open = vi.fn();
  class UploadRequest extends EventTarget {
    upload = new EventTarget();
    status = 201;
    response = { sha256: "c".repeat(64) };
    open = open;
    setRequestHeader() {}
    send() { this.dispatchEvent(new Event("load")); }
  }
  vi.stubGlobal("XMLHttpRequest", UploadRequest);
  render(<MaintenancePackagePage nodeId="node-db" csrfToken="db-csrf" databaseUpgrade />);
  expect(await screen.findByText("earlier-trial")).toBeInTheDocument();
  await userEvent.setup().upload(await screen.findByLabelText("升级包"), new File(["db"], "UpdTabSql.db"));
  expect(screen.getByLabelText("仅试跑")).toBeChecked();
  fireEvent.change(screen.getByLabelText("起始日期"), { target: { value: "2026-11-01" } });
  fireEvent.change(screen.getByLabelText("截止日期"), { target: { value: "2026-11-14" } });
  fireEvent.change(screen.getByLabelText("二级密码"), { target: { value: "fixture" } });
  const upload = screen.getByRole("button", { name: "解锁并上传" }) as HTMLButtonElement;
  fireEvent.submit(upload.form!);
  fireEvent.click(await screen.findByRole("button", { name: "开始试跑" }));
  await screen.findByText("试跑完成");
  expect(open.mock.calls[0][1]).toMatch(/\/node-db\/database-upgrade-source$/);
  expect(submissions).toEqual([expect.objectContaining({ targetId: "hr2", source: {
    sha256: "c".repeat(64), sizeBytes: 2, begin: "2026-11-01 00:00:00", end: "2026-11-14 23:59:59", dryRun: true,
  } })]);
});

it.each(["received", "canceled"])("sends the original file and reports the %s state", async outcome => {
  const submissions: string[] = [];
  const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
    const reply = (value: unknown) => new Response(JSON.stringify(value), { headers: { "Content-Type": "application/json" } });
    if (url.endsWith("frontend-source-targets")) return reply({ targets: [{ targetId: "web", settingsRevision: 2 }] });
    if (url.endsWith("frontend-publish-history")) return reply({ jobs: [{ taskId: "prior-task", targetId: "web",
      status: "UNKNOWN", reviewed: true, createdAt: "2026-11-14T05:00:00Z", sha256: "b".repeat(64) }] });
    if (url.endsWith("frontend-publish-jobs")) {
      submissions.push(String(init?.body));
      if (submissions.length === 1) throw new Error("lost response");
      return reply({ taskId: "task-1" });
    }
    if (url.endsWith("frontend-publish-jobs/task-1")) return reply({ taskId: "task-1", status: "SUCCEEDED", outcome: "SUCCEEDED" });
    return reply({ unlocked: true, unlockToken: "proof" });
  });
  vi.stubGlobal("fetch", fetcher);
  const digest = "a".repeat(64);
  const headers: Record<string, string> = {};
  const open = vi.fn();
  const send = vi.fn();
  const abort = vi.fn();
  class UploadRequest extends EventTarget {
    upload = new EventTarget();
    status = 201;
    response = { sha256: digest };
    open = open;
    setRequestHeader(name: string, value: string) { headers[name] = value; }
    send(file: File) {
      send(file);
      if (outcome === "received") this.dispatchEvent(new Event("load"));
    }
    abort() { abort(); this.dispatchEvent(new Event("abort")); }
  }
  vi.stubGlobal("XMLHttpRequest", UploadRequest);
  render(<MaintenancePackagePage nodeId="node-a" csrfToken="package-upload-csrf" />);
  const file = new File(["demo"], "webapp.zip");
  expect(await screen.findByText("prior-task")).toBeInTheDocument();
  expect(screen.getByText(/结果未知，已核查并解除占用/)).toBeInTheDocument();
  await userEvent.setup().upload(await screen.findByLabelText("前端包"), file);
  fireEvent.change(screen.getByLabelText("二级密码"), { target: { value: "fixture" } });
  const submit = screen.getByRole("button", { name: "解锁并上传" }) as HTMLButtonElement;
  expect(submit).toBeEnabled();
  fireEvent.submit(submit.form!);
  if (outcome === "received") {
    await screen.findByText(digest);
    expect(submissions).toHaveLength(0);
    const publish = await screen.findByRole("button", { name: "确认发布" });
    fireEvent.click(publish);
    fireEvent.click(await screen.findByRole("button", { name: "重试提交" }));
    await screen.findByText("前端包已发布");
    expect(submissions).toHaveLength(2);
    expect(submissions[0]).toBe(submissions[1]);
    expect(JSON.parse(submissions[0])).toMatchObject({ targetId: "web", settingsRevision: 2, source: { sha256: digest, sizeBytes: 4 } });
  } else {
    fireEvent.click(await screen.findByRole("button", { name: "取消上传" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("已取消，请重新选择文件上传");
    expect(abort).toHaveBeenCalledTimes(1);
    expect(screen.queryByText(digest)).not.toBeInTheDocument();
    expect(submit).toBeDisabled();
  }
  expect(open.mock.calls[0][1]).toMatch(/\/api\/maintenance\/nodes\/node-a\/frontend-source$/);
  expect(headers).toMatchObject({ "X-Target-Id": "web", "X-Settings-Revision": "2",
    "X-CSRF-Token": "package-upload-csrf", "X-Unlock-Token": "proof", "Content-Type": "application/octet-stream" });
  expect(send).toHaveBeenCalledTimes(1);
  expect(send).toHaveBeenCalledWith(file);
});
