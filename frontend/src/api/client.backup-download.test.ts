import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { api } from "./client";

beforeEach(() => {
  const base = document.createElement("base");
  base.href = "/";
  document.head.append(base);
  history.replaceState(null, "", "/nodes/11111111-1111-4111-8111-111111111111/database/backup");
  vi.useFakeTimers();
});

afterEach(() => {
  document.querySelector("base")?.remove();
  history.replaceState(null, "", "/");
  vi.useRealTimers();
  vi.restoreAllMocks();
});

test("keeps the selected node's download alive until the browser receives the file", async () => {
  let complete!: (response: Response) => void;
  const fetch = vi.spyOn(window, "fetch")
    .mockImplementationOnce(() => new Promise(resolve => { complete = resolve; }))
    .mockResolvedValue(new Response(null, { status: 204 }));
  const pending = api.downloadScheduledBackupFile("backup-id", false, "csrf", "window", "unlock");
  await vi.advanceTimersByTimeAsync(2_000);
  expect(fetch).toHaveBeenCalledTimes(2);
  const [download, pulse] = fetch.mock.calls;
  const url = new URL(String(pulse[0]));
  expect(url.search).toBe("?presence=1");
  expect(url.origin + url.pathname).toBe(download[0]);
  expect(pulse[1]?.method).toBe("HEAD");
  const initial = new Headers(download[1]?.headers);
  const headers = new Headers(pulse[1]?.headers);
  expect(initial.get("X-Backup-Download")).toMatch(/^[0-9a-f]{32}$/);
  expect(headers.get("X-Backup-Download")).toBe(initial.get("X-Backup-Download"));
  expect(headers.get("X-Unlock-Token")).toBe("unlock");
  complete(new Response("backup"));
  await expect(pending).resolves.toMatchObject({ size: 6 });
  await vi.advanceTimersByTimeAsync(9_000);
  expect(fetch).toHaveBeenCalledTimes(2);
});

test("retries presence after a stalled check without issuing another file request", async () => {
  let complete!: (response: Response) => void;
  const fetch = vi.spyOn(window, "fetch")
    .mockImplementationOnce(() => new Promise(resolve => { complete = resolve; }))
    .mockImplementationOnce((_url, init) => new Promise((_resolve, reject) => {
      init?.signal?.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")), { once: true });
    }))
    .mockResolvedValue(new Response(null, { status: 204 }));
  const pending = api.downloadScheduledBackupFile("backup-id", true, "csrf", "window", "unlock");
  await vi.advanceTimersByTimeAsync(5_500);
  expect(fetch.mock.calls.map(([, init]) => init?.method ?? "GET")).toEqual(["GET", "HEAD", "HEAD"]);
  expect(fetch.mock.calls[1][1]?.signal?.aborted).toBe(true);
  complete(new Response("log"));
  await expect(pending).resolves.toMatchObject({ size: 3 });
});
