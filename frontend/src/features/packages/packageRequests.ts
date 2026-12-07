import { fetchService } from "../../api/transport";
import { serviceUrl } from "../center/scope";

export function requestId() {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join(
    "",
  );
  return [
    hex.slice(0, 8),
    hex.slice(8, 12),
    hex.slice(12, 16),
    hex.slice(16, 20),
    hex.slice(20),
  ].join("-");
}
export async function packageRequest<T>(
  path: string,
  options: RequestInit = {},
): Promise<T> {
  const response = await fetchService(serviceUrl(path), {
    credentials: "same-origin",
    ...options,
  });
  const data = await response.json(path.endsWith("/action") ? ["BATCH_UNLOCK_REQUIRED"] : []);
  if (!response.ok) throw new Error(data?.error?.message || "程序包请求失败");
  return data as T;
}
export const jsonHeaders = (csrf: string) => ({
  "Content-Type": "application/json",
  "X-CSRF-Token": csrf,
});
