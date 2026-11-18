import { fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import { MaintenancePackagePage } from "./MaintenancePackagePage";

afterEach(() => vi.unstubAllGlobals());

it("shows publication-time evidence and independently checks the current previous package", async () => {
  const checks: string[] = [];
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith("-previous")) {
      const { taskId } = JSON.parse(String(init?.body));
      checks.push(taskId);
      return new Response(JSON.stringify({ taskId, available: false }), {
        headers: { "Content-Type": "application/json" },
      });
    }
    const evidence = [{ retained: true, sizeBytes: 42 }, { retained: false }, undefined];
    const jobs = evidence.map((previousPackage, i) => ({
      taskId: `war-${i}`, targetId: "hr2", status: "SUCCEEDED", previousPackage,
      createdAt: "2026-11-19T02:00:00Z", sha256: "a".repeat(64),
    }));
    return new Response(JSON.stringify(url.endsWith("-history") ? { jobs }
      : url.endsWith("-targets") ? { targets: [{ targetId: "hr2", settingsRevision: 2 }] } : { versions: [] }),
    { headers: { "Content-Type": "application/json" } });
  }));
  render(<MaintenancePackagePage nodeId="node-a" csrfToken="history-csrf" packageKinds={["war"]} />);
  expect(await screen.findByText("发布时已保留旧包 · 42 字节")).toBeVisible();
  expect(screen.getByText("发布完成时未找到旧包")).toBeVisible();
  await userEvent.click(screen.getAllByRole("button", { name: "核对节点旧包" })[0]);
  expect(await screen.findByText("节点旧包当前不可用")).toBeVisible();
  expect(checks).toEqual(["war-0"]);
  expect(screen.getByText("发布时已保留旧包 · 42 字节")).toBeVisible();
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
});

it("reports a missing old package and leaves its download disabled", async () => {
  const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
    const json = { "Content-Type": "application/json" };
    if (url.endsWith("-previous-download")) {
      expect(init?.method).toBe("POST");
      expect(init?.headers).toMatchObject({ "X-CSRF-Token": "history-csrf" });
      expect(JSON.parse(String(init?.body))).toEqual({ taskId: "war-0" });
      return new Response(JSON.stringify({ error: { code: "PACKAGE_MISSING" } }), { status: 404, headers: json });
    }
    return new Response(JSON.stringify(url.endsWith("-history") ? { jobs: [{
      taskId: "war-0", targetId: "hr2", status: "SUCCEEDED",
      previousPackage: { retained: true, sizeBytes: 42 },
      createdAt: "2026-11-19T02:00:00Z", sha256: "a".repeat(64),
    }] } : url.endsWith("-targets") ? { targets: [] } : { versions: [] }), { headers: json });
  });
  vi.stubGlobal("fetch", fetcher);
  render(<MaintenancePackagePage nodeId="node-a" csrfToken="history-csrf" packageKinds={["war"]} />);
  const button = await screen.findByRole("button", { name: "下载历史包" });
  await userEvent.click(button);
  expect(await screen.findByText("原包已不存在")).toBeVisible();
  expect(button).toBeDisabled();
  expect(fetcher.mock.calls.filter(([url]) => url.endsWith("-previous-download"))).toHaveLength(1);
});


it("deletes only the selected retained package and keeps deletion visible after refresh", async () => {
  let submitted = false;
  const calls: string[] = [];
  const taskId = "a2345678-abcd-1234-9876-abcdef123456";
  const deleteId = "b2345678-abcd-1234-9876-abcdef123456";
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    const reply = (value: unknown) => new Response(JSON.stringify(value), { headers: { "Content-Type": "application/json" } });
    if (url.endsWith("/security/unlock")) return reply({ unlocked: true, unlockToken: "delete-proof" });
    if (url.endsWith("-previous-delete-jobs")) {
      const input = JSON.parse(String(init?.body));
      expect(input).toMatchObject({ targetId: "war-a", settingsRevision: 2, previous: { publicationTaskId: taskId } });
      expect(init?.headers).toMatchObject({ "X-CSRF-Token": "delete-csrf", "X-Unlock-Token": "delete-proof" });
      calls.push(input.requestKey);
      submitted = true;
      return reply({ taskId: deleteId });
    }
    if (url.endsWith("/" + deleteId)) return reply({ taskId: deleteId, status: "SUCCEEDED", outcome: "SUCCEEDED" });
    if (url.endsWith("-targets")) return reply({ targets: [{ targetId: "war-a", settingsRevision: 2 }] });
    if (url.endsWith("-history")) return reply({ jobs: [{
      taskId, targetId: "war-a", status: "SUCCEEDED", createdAt: "2026-11-19T02:00:00Z",
      sha256: "a".repeat(64), previousPackage: { retained: true, sizeBytes: 42 },
      ...(submitted ? { previousDeletion: { taskId: deleteId, status: "SUCCEEDED" } } : {}),
    }] });
    return reply({ versions: [] });
  }));
  const user = userEvent.setup();
  const page = <MaintenancePackagePage nodeId="node-a" csrfToken="delete-csrf" packageKinds={["war"]} />;
  const initial = render(page);
  await user.click(await screen.findByRole("button", { name: "删除历史包" }));
  await user.click(screen.getByRole("button", { name: "取消" }));
  expect(calls).toHaveLength(0);
  await user.click(screen.getByRole("button", { name: "删除历史包" }));
  await user.type(screen.getByLabelText("删除二级密码"), "fixture");
  await user.click(screen.getByRole("button", { name: "确认删除" }));
  expect(await screen.findByText("历史包已删除")).toBeVisible();
  expect(calls).toHaveLength(1);
  expect(screen.getByRole("button", { name: "下载历史包" })).toBeDisabled();
  initial.unmount();
  render(page);
  expect(await screen.findByText("历史包已删除")).toBeVisible();
  expect(screen.getByRole("button", { name: "删除历史包" })).toBeDisabled();
  const rollback = screen.getByRole("button", { name: "回滚历史包" });
  expect(rollback).toBeDisabled();
  expect(rollback).toHaveAttribute("title", "原包已不存在");
});

it("shows an unresolved deletion from history without submitting it again", async () => {
  const fetcher = vi.fn(async (url: string) => {
    const jobs = [{ taskId: "old-war", targetId: "app-a", status: "SUCCEEDED",
      createdAt: "2026-11-19T02:00:00Z", sha256: "a".repeat(64),
      previousDeletion: { taskId: "unresolved-delete", status: "UNKNOWN" } }];
    return new Response(JSON.stringify(url.endsWith("-history") ? { jobs }
      : url.endsWith("-targets") ? { targets: [{ targetId: "app-a", settingsRevision: 2 }] } : { versions: [] }),
    { headers: { "Content-Type": "application/json" } });
  });
  vi.stubGlobal("fetch", fetcher);
  render(<MaintenancePackagePage nodeId="node-a" csrfToken="unresolved" packageKinds={["war"]} />);
  expect(await screen.findByText("删除结果待核查，请勿重试")).toBeVisible();
  expect(screen.getByRole("button", { name: "删除历史包" })).toBeDisabled();
  expect(screen.getByRole("button", { name: "下载历史包" })).toBeDisabled();
  expect(fetcher.mock.calls.some(([path]) => path.includes("-previous-delete-jobs"))).toBe(false);
});

it("releases the row controls after an offline rollback review", async () => {
  let reviewed = false;
  vi.stubGlobal("fetch", vi.fn(async (url: string) => {
    const jobs = [{
      taskId: "interrupted", targetId: "war-a", status: "UNKNOWN", publicationTaskId: "old-war",
      createdAt: "2026-11-19T02:01:00Z",
      ...(reviewed ? { reviewed: true, verifiedOutcome: "FAILED_SAFE" } : {}),
    }, {
      taskId: "old-war", targetId: "war-a", status: "SUCCEEDED",
      createdAt: "2026-11-19T02:00:00Z", sha256: "a".repeat(64),
    }];
    return new Response(JSON.stringify(url.endsWith("-history") ? { jobs }
      : url.endsWith("-targets") ? { targets: [{ targetId: "war-a", settingsRevision: 2 }] } : { versions: [] }),
    { headers: { "Content-Type": "application/json" } });
  }));
  const user = userEvent.setup();
  render(<MaintenancePackagePage nodeId="node-a" csrfToken="review-csrf" packageKinds={["war"]} />);
  expect(await screen.findByRole("button", { name: "回滚历史包" })).toBeDisabled();
  reviewed = true;
  await user.click(screen.getByRole("button", { name: "刷新记录" }));
  expect(await screen.findByText(/核查确认当前包未替换/)).toBeVisible();
  expect(screen.getByRole("button", { name: "回滚历史包" })).toBeEnabled();
});

it("rolls back an old package and lists the displaced version as a new history record", async () => {
  const original = "a2345678-abcd-1234-9876-abcdef123456";
  const rollback = "b2345678-abcd-1234-9876-abcdef123456";
  let completed = false;
  let submissions = 0;
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    const json = (value: unknown) => new Response(JSON.stringify(value), { headers: { "Content-Type": "application/json" } });
    if (url.endsWith("/security/unlock")) return json({ unlocked: true, unlockToken: "rollback-proof" });
    if (url.endsWith("-previous-rollback-jobs")) {
      expect(JSON.parse(String(init?.body))).toMatchObject({
        targetId: "war-a", settingsRevision: 2, previous: { publicationTaskId: original },
      });
      expect(init?.headers).toMatchObject({ "X-Unlock-Token": "rollback-proof" });
      submissions++;
      return json({ taskId: rollback });
    }
    if (url.endsWith("/" + rollback)) {
      completed = true;
      return json({ taskId: rollback, status: "SUCCEEDED", outcome: "SUCCEEDED" });
    }
    if (url.endsWith("-targets")) return json({ targets: [{ targetId: "war-a", settingsRevision: 2 }] });
    if (url.endsWith("-history")) {
      const originalRow = { taskId: original, targetId: "war-a", status: "SUCCEEDED",
        createdAt: "2026-11-19T02:00:00Z", sha256: "a".repeat(64), previousPackage: { retained: true, sizeBytes: 42 } };
      const result = { taskId: rollback, targetId: "war-a", status: "SUCCEEDED", publicationTaskId: original,
        createdAt: "2026-11-19T02:01:00Z", previousPackage: { retained: true, sizeBytes: 55 } };
      return json({ jobs: completed ? [result, originalRow] : [originalRow] });
    }
    return json({ versions: [] });
  }));
  const user = userEvent.setup();
  render(<MaintenancePackagePage nodeId="node-a" csrfToken="rollback-csrf" packageKinds={["war"]} />);
  await user.click(await screen.findByRole("button", { name: "回滚历史包" }));
  await user.type(screen.getByLabelText("回滚二级密码"), "fixture");
  await user.click(screen.getByRole("button", { name: "确认回滚" }));
  expect(await screen.findByText("回滚时已保留替换前版本 · 55 字节")).toBeVisible();
  expect(screen.getAllByRole("button", { name: "回滚历史包" })).toHaveLength(2);
  expect(submissions).toBe(1);
});

it.each([
  { clearRedis: false, status: "SUCCEEDED" },
  { clearRedis: true, status: "SUCCEEDED" },
  { clearRedis: false, status: "UNKNOWN" },
])("submits WAR cleanup only if selected and reports $status (cleanup $clearRedis)", async ({ clearRedis, status }) => {
  const submissions: unknown[] = [];
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    const reply = (value: unknown) => new Response(JSON.stringify(value), { headers: { "Content-Type": "application/json" } });
    if (url.endsWith("war-publish-targets")) return reply({ targets: [{ targetId: "hr2", settingsRevision: 2 }] });
    if (url.endsWith("war-publish-history")) return reply({ jobs: [{
      taskId: "previous-war", targetId: "hr2", status: "UNKNOWN",
      createdAt: "2026-11-16T02:08:00Z", sha256: "b".repeat(64),
    }] });
    if (url.endsWith("war-publish-jobs")) {
      submissions.push(JSON.parse(String(init?.body)));
      return reply({ taskId: "war-1" });
    }
    if (url.endsWith("/war-1")) return reply({ taskId: "war-1", status, outcome: status });
    return reply({ unlocked: true, unlockToken: "proof" });
  }));
  class UploadRequest extends EventTarget {
    upload = new EventTarget();
    status = 201;
    response = { sha256: "a".repeat(64) };
    open() {}
    setRequestHeader() {}
    send() { this.dispatchEvent(new Event("load")); }
  }
  vi.stubGlobal("XMLHttpRequest", UploadRequest);
  const user = userEvent.setup();
  render(<MaintenancePackagePage nodeId="node-a" csrfToken="war-csrf" packageKinds={["war"]} canClearRedis />);
  const choice = await screen.findByRole("checkbox", { name: "发布后清理 Redis 缓存" });
  expect(choice).not.toBeChecked();
  if (clearRedis) await user.click(choice);
  await user.upload(screen.getByLabelText("WAR 包", { exact: true }), new File(["war"], "longshine.war"));
  fireEvent.change(screen.getByLabelText("二级密码"), { target: { value: "fixture" } });
  const upload = screen.getByRole("button", { name: "解锁并上传" }) as HTMLButtonElement;
  expect(upload).toBeEnabled();
  fireEvent.submit(upload.form!);
  expect(await screen.findByText(clearRedis ? "Redis 缓存：发布后清理" : "Redis 缓存：保留")).toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "确认发布" }));
  const history = await screen.findByRole("region", { name: "发布记录" });
  expect(history).toHaveTextContent("WAR 发布结果未确认");
  expect(history).toHaveTextContent("catalina.out");
  const statusLabel = status === "SUCCEEDED" ? "WAR 包已发布，服务已就绪" : "WAR 发布结果未确认";
  const live = (await screen.findAllByText(statusLabel, { exact: true }))
    .find(element => element.closest('[role="status"]'))!.closest('[role="status"]')!;
  if (status === "UNKNOWN") {
    expect(live).toHaveTextContent("catalina.out");
    expect(live).toHaveTextContent("localhost.*.log");
    expect(live).toHaveTextContent("核查完成后再决定是否重试");
  } else {
    expect(live).not.toHaveTextContent("catalina.out");
  }
  expect(submissions).toEqual([expect.objectContaining({
    source: { sha256: "a".repeat(64), sizeBytes: 3, ...(clearRedis ? { clearRedis: true } : {}) },
  })]);
});

it("switches between authorized backend package types and uses their own targets and history", async () => {
  const fetcher = vi.fn(async (url: string) => {
    const id = url.includes("interface-publish") ? "interface-hr2" : "war-hr2";
    const value = url.endsWith("-history") ? { jobs: [] } : { targets: [{ targetId: id, settingsRevision: 2 }] };
    return new Response(JSON.stringify(value), { headers: { "Content-Type": "application/json" } });
  });
  vi.stubGlobal("fetch", fetcher);
  render(<MaintenancePackagePage nodeId="node-a" csrfToken="package-csrf" packageKinds={["war", "interface"]} />);
  expect(await screen.findByRole("option", { name: "war-hr2" })).toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "前端包" })).not.toBeInTheDocument();
  expect(screen.getByRole("button", { name: "WAR 包" })).toHaveAttribute("aria-pressed", "true");
  await userEvent.setup().click(screen.getByRole("button", { name: "接口包" }));
  expect(await screen.findByRole("option", { name: "interface-hr2" })).toBeInTheDocument();
  expect(screen.queryByRole("option", { name: "war-hr2" })).not.toBeInTheDocument();
  expect(fetcher.mock.calls.map(([url]) => url)).toEqual(expect.arrayContaining([
    expect.stringMatching(/\/war-publish-targets$/),
    expect.stringMatching(/\/war-publish-history$/),
    expect.stringMatching(/\/interface-publish-targets$/),
    expect.stringMatching(/\/interface-publish-history$/),
  ]));
});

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

it("uses a shared WAR version on the selected target without uploading it again", async () => {
  const upload = vi.fn();
  const submissions: unknown[] = [];
  const digest = "c".repeat(64);
  vi.stubGlobal("XMLHttpRequest", upload);
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    const reply = (value: unknown) => new Response(JSON.stringify(value), { headers: { "Content-Type": "application/json" } });
    if (url.endsWith("war-publish-targets")) return reply({
      targets: [{ targetId: "hr2", settingsRevision: 2 }, { targetId: "hr3", settingsRevision: 3 }],
    });
    if (url.endsWith("war-source-versions")) return reply({ versions: [{
      sha256: digest, name: "longshine-20261118.war", sizeBytes: 24, uploadedAt: "2026-11-18T02:00:00Z",
    }] });
    if (url.endsWith("war-publish-history")) return reply({ jobs: [] });
    if (url.endsWith("war-publish-jobs")) {
      submissions.push(JSON.parse(String(init?.body)));
      return reply({ taskId: "shared-war" });
    }
    if (url.endsWith("/shared-war")) return reply({ taskId: "shared-war", status: "SUCCEEDED", outcome: "SUCCEEDED" });
    return reply({ unlocked: true, unlockToken: "shared-proof" });
  }));
  const user = userEvent.setup();
  render(<MaintenancePackagePage nodeId="node-a" csrfToken="shared-war-csrf" packageKinds={["war"]} />);
  await user.selectOptions(await screen.findByLabelText("WAR 包发布目标"), "hr3");
  await user.selectOptions(await screen.findByLabelText("主控安装包"), digest);
  await user.click(screen.getByRole("button", { name: "使用此包" }));
  expect(screen.getByText("发布目标 hr3")).toBeInTheDocument();
  expect(screen.queryByLabelText("二级密码", { exact: true })).not.toBeInTheDocument();
  fireEvent.change(screen.getByLabelText("发布二级密码"), { target: { value: "fixture" } });
  await user.click(screen.getByRole("button", { name: "解锁并发布" }));
  expect(await screen.findByText("WAR 包已发布，服务已就绪")).toBeInTheDocument();
  expect(submissions).toEqual([expect.objectContaining({
    targetId: "hr3", settingsRevision: 3, source: { sha256: digest, sizeBytes: 24 },
  })]);
  expect(upload).not.toHaveBeenCalled();
});
