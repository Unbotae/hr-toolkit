import { fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import { MaintenancePackagePage } from "./MaintenancePackagePage";

afterEach(() => vi.unstubAllGlobals());

it.each(["received", "canceled"])("sends the original file and reports the %s state", async outcome => {
  const fetcher = vi.fn(async (url: string) => new Response(JSON.stringify(
    url.endsWith("frontend-source-targets") ? { targets: [{ targetId: "web", settingsRevision: 2 }] }
      : { unlocked: true, unlockToken: "proof" },
  ), { headers: { "Content-Type": "application/json" } }));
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
  await userEvent.setup().upload(await screen.findByLabelText("前端包"), file);
  fireEvent.change(screen.getByLabelText("二级密码"), { target: { value: "fixture" } });
  const submit = screen.getByRole("button", { name: "解锁并上传" }) as HTMLButtonElement;
  expect(submit).toBeEnabled();
  fireEvent.submit(submit.form!);
  if (outcome === "received") {
    await screen.findByText(digest);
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
