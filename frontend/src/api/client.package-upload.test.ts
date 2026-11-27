import { afterEach, expect, test, vi } from "vitest";
import { api } from "./client";

afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });

test("bounds a stalled chunk and sends a separate keepalive cancellation", async () => {
  vi.useFakeTimers();
  const fetch = vi.spyOn(window, "fetch");
  fetch.mockImplementationOnce((_url, init) => new Promise((_resolve, reject) =>
    init?.signal?.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")))));
  const request = api.appendPackageUpload("FRONTEND", "timed-out", 0, new Blob(["package"]), "csrf", "window", "unlock");
  const failure = expect(request).rejects.toThrow("上传请求超时");
  await vi.advanceTimersByTimeAsync(60_000);
  await failure;
  fetch.mockResolvedValueOnce(new Response(JSON.stringify({ state: "CANCELED" }), { status: 200 }));
  await api.cancelPackageUpload("FRONTEND", "timed-out", "csrf", "window", "unlock");
  expect(fetch).toHaveBeenCalledTimes(2);
  expect(fetch.mock.calls[1][1]).toEqual(expect.objectContaining({ keepalive: true, method: "POST" }));
});

test("propagates explicit cancellation to a pending upload initialization", async () => {
  const controller = new AbortController();
  const fetch = vi.spyOn(window, "fetch").mockImplementationOnce((_url, init) => new Promise((_resolve, reject) =>
    init?.signal?.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")))));
  const request = api.beginPackageUpload("WAR", "longshine.war", 100, "csrf", "window", "unlock",
    { signal: controller.signal, uploadId: "47b29cc5-6cc9-400a-a089-1b6053897c05" });
  const failure = expect(request).rejects.toHaveProperty("name", "AbortError");
  controller.abort();
  await failure;
  expect(fetch).toHaveBeenCalledTimes(1);
});
